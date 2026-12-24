/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.conductoross.conductor.sdk.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntPredicate;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Finds the steps a piece of workflow code would take by reading its compiled bytecode. Nothing is
 * run, so no value is needed: every arm of an {@code if} or {@code switch} and the body of a loop
 * are all seen, and no plain Java executes. An {@code if} or {@code switch} whose arms call the
 * server is a {@link Branch}: drawn as a SWITCH with every arm, as {@code switchOn} is. Calls are followed into lambdas and into methods of the workflow's own
 * package. What cannot be known statically stays unknown: inputs are not read, a task name computed
 * at run time shows as {@code task}, and a call through an interface or into another package is not
 * followed.
 */
public final class CodeReader {

    private static final String SDK = "org/conductoross/conductor/sdk/";
    private static final String CONDUCTOR = SDK + "Conductor";
    private static final String FUTURE = "java/util/concurrent/Future";
    private static final String AGENT_CALL = SDK + "AgentCall";
    private static final Set<String> BUILDERS = Set.of(SDK + "TaskCall", SDK + "HttpCall", SDK + "HumanCall", SDK + "ExternalWait",
            SDK + "EventCall", SDK + "LlmCall", SDK + "McpCall", SDK + "IndexCall", SDK + "SearchCall", AGENT_CALL,
            CONDUCTOR + "$SwitchStart", CONDUCTOR + "$Switch");
    private static final Set<Integer> THROWING = Set.of(Opcodes.ATHROW, Opcodes.IDIV, Opcodes.LDIV, Opcodes.IREM, Opcodes.LREM,
            Opcodes.ARRAYLENGTH, Opcodes.NEWARRAY, Opcodes.MONITORENTER, Opcodes.MONITOREXIT);
    private static final String LAMBDA_FACTORY = "java/lang/invoke/LambdaMetafactory";

    /** What the code would do at one point. */
    public sealed interface Step {
        String site();
    }

    /** One task. */
    public record Call(Command command, String site) implements Step {}

    /** A decision with every case; {@code otherwise} is empty when there is none. */
    public record Decision(String name, Map<String, List<Step>> cases, List<Step> otherwise, String site) implements Step {}

    /** {@code async} bodies, one branch each; {@code joined} when the code waits for them at once. */
    public record Fork(List<List<Step>> branches, boolean joined, String site) implements Step {}

    /** A {@code join} or {@code get} on lanes forked earlier, with other calls in between. */
    public record Wait(String site) implements Step {}

    /** A {@code fanOut}: its items, and so its branches, exist only at run time. */
    public record FanOut(String name, String site) implements Step {}

    /**
     * Steps inside loops of the code ({@code doWhile}, a {@code forEach} whose body is code), named
     * by the code, outermost first. Code repeats them; the definition shows them grouped, as the
     * execution does.
     */
    public record InLoops(List<String> loops, List<Step> steps, String site) implements Step {}

    /** A {@code forEach} or {@code repeatUntil}: the server repeats these steps. */
    public record Loop(String name, boolean perItem, List<Step> body, String site) implements Step {}

    private static final Map<String, List<Step>> CACHE = new ConcurrentHashMap<>();
    private static final Map<String, ClassNode> CLASSES = new ConcurrentHashMap<>();
    /** Where each method, or code it calls, calls Thread.sleep. */
    private static final Map<String, List<String>> SLEEPS = new ConcurrentHashMap<>();
    /** Where each method, or code it calls, reads a random source or the clock directly. */
    private static final Map<String, List<RawSource>> RAW_SOURCES = new ConcurrentHashMap<>();

    /**
     * A place where workflow code asks the JVM itself for a random value or the time: the call,
     * where it is ({@code Class.method:line}) and what records the value instead.
     */
    public record RawSource(String site, String call, String replacement) {}

    /**
     * Where a workflow method, or a lambda or helper it calls, calls {@code Thread.sleep}, as
     * {@code Class.method:line}. Plain Java runs again on every replay, so such a sleep is repeated
     * each time the code continues and holds a worker thread meanwhile.
     */
    public static List<String> threadSleeps(Method method) {
        try {
            read(method);
        } catch (RuntimeException e) {
            return List.of();
        }
        return SLEEPS.getOrDefault(key(method), List.of());
    }

    /**
     * Where a workflow method, or a lambda or helper it calls, reads a random source or the clock
     * directly ({@code Math.random()}, {@code Instant.now()}, {@code UUID.randomUUID()} and the
     * like). Plain Java runs again on every replay, so such a call can give another value there
     * and take the code down another path than the execution recorded. Lambdas the code runs again
     * are read, also a {@code fanOut} body and an {@code awaitCondition} condition; the lambda given
     * to {@code once(..)} is not (its value is recorded), nor are task methods and handlers, which
     * are not replayed; helpers outside the workflow class's package and its subpackages are not
     * followed.
     *
     * @throws IllegalStateException when the compiled code cannot be read
     */
    public static List<RawSource> rawSources(Method method) {
        try {
            read(method);
        } catch (IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalStateException("cannot read " + method.getDeclaringClass().getName() + "." + method.getName(), e);
        }
        return RAW_SOURCES.getOrDefault(key(method), List.of());
    }

    private static final String RANDOM = "Conductor.random()";
    private static final String CLOCK = "Conductor.now()";
    private static final Set<String> NOW_TYPES = Set.of("Instant", "LocalDate", "LocalTime", "LocalDateTime",
            "ZonedDateTime", "OffsetDateTime", "OffsetTime", "Year", "YearMonth", "MonthDay");

    /** The call and its replacement when a method is a random source or a clock read; else null. */
    private static String[] rawSource(String owner, String name, String desc) {
        boolean noArgs = desc.startsWith("()");
        switch (owner) {
            case "java/lang/Math", "java/lang/StrictMath" -> {
                return name.equals("random") ? new String[] {"Math.random()", RANDOM} : null;
            }
            case "java/util/Random", "java/util/SplittableRandom" -> {
                // with a seed it gives the same numbers on every replay
                return name.equals("<init>") && noArgs
                        ? new String[] {"new " + owner.substring(owner.lastIndexOf('/') + 1) + "()", RANDOM} : null;
            }
            case "java/security/SecureRandom" -> {
                return name.equals("<init>") || name.startsWith("getInstance") ? new String[] {"SecureRandom", RANDOM} : null;
            }
            case "java/util/concurrent/ThreadLocalRandom" -> {
                return name.equals("current") ? new String[] {"ThreadLocalRandom.current()", RANDOM} : null;
            }
            case "java/util/random/RandomGenerator" -> {
                return name.equals("getDefault") || name.equals("of") ? new String[] {"RandomGenerator." + name + "(..)", RANDOM} : null;
            }
            case "java/util/UUID" -> {
                return name.equals("randomUUID")
                        ? new String[] {"UUID.randomUUID()", "Conductor.once(name, () -> UUID.randomUUID())"} : null;
            }
            case "java/lang/System" -> {
                return name.equals("currentTimeMillis") || name.equals("nanoTime") ? new String[] {"System." + name + "()", CLOCK} : null;
            }
            case "java/time/Clock" -> {
                return name.startsWith("system") || name.equals("tickSeconds") || name.equals("tickMinutes") || name.equals("tickMillis")
                        ? new String[] {"Clock." + name + "(..)", CLOCK} : null;
            }
            case "java/util/Date", "java/util/GregorianCalendar" -> {
                return name.equals("<init>") && noArgs
                        ? new String[] {"new " + owner.substring(owner.lastIndexOf('/') + 1) + "()", CLOCK} : null;
            }
            case "java/util/Calendar" -> {
                return name.equals("getInstance") ? new String[] {"Calendar.getInstance(..)", CLOCK} : null;
            }
            default -> {
                // Instant.now() and now(zone) read the system clock; now(clock) reads the one it is given
                if (owner.startsWith("java/time/") && name.equals("now") && !desc.startsWith("(Ljava/time/Clock;")
                        && NOW_TYPES.contains(owner.substring("java/time/".length()))) {
                    return new String[] {owner.substring("java/time/".length()) + ".now()", CLOCK};
                }
                return null;
            }
        }
    }

    private final ClassLoader loader;
    private final String scope;

    private CodeReader(ClassLoader loader, String rootClass) {
        this.loader = loader;
        int slash = rootClass.lastIndexOf('/');
        this.scope = slash < 0 ? "" : rootClass.substring(0, slash);
    }

    /** The steps of a method, such as a {@code @Workflow} method. */
    public static List<Step> read(Method method) {
        String owner = Type.getInternalName(method.getDeclaringClass());
        return new CodeReader(method.getDeclaringClass().getClassLoader(), owner)
                .walk(owner, method.getName(), Type.getMethodDescriptor(method), new HashSet<>());
    }

    /** The steps of a lambda or method reference, which must be serializable. */
    public static List<Step> read(Serializable body) {
        MethodRefs.Implementation impl = MethodRefs.implementation(body);
        Method task = MethodRefs.method(body.getClass().getClassLoader(),
                new Handle(Opcodes.H_INVOKEVIRTUAL, impl.owner(), impl.name(), impl.descriptor(), false));
        if (task != null && task.isAnnotationPresent(WorkerTask.class)) {
            return List.of(new Call(taskCall(task), null));
        }
        return new CodeReader(body.getClass().getClassLoader(), impl.owner())
                .walk(impl.owner(), impl.name(), impl.descriptor(), new HashSet<>());
    }

    private static Command taskCall(Method task) {
        return new Command(Command.Kind.SIMPLE, task.getAnnotation(WorkerTask.class).value());
    }

    private String key(String owner, String name, String descriptor) {
        return System.identityHashCode(loader) + ":" + owner + "." + name + descriptor;
    }

    private static String key(Method method) {
        return System.identityHashCode(method.getDeclaringClass().getClassLoader()) + ":"
                + Type.getInternalName(method.getDeclaringClass()) + "." + method.getName() + Type.getMethodDescriptor(method);
    }

    private List<Step> walk(String owner, String name, String descriptor, Set<String> active) {
        String key = key(owner, name, descriptor);
        if (!active.add(key)) {
            return List.of(); // recursion: its steps are already being read
        }
        try {
            List<Step> known = CACHE.get(key);
            if (known != null) {
                return known;
            }
            String declaring = owner;
            MethodNode method = null;
            while (declaring != null && inScope(declaring) && method == null) {
                ClassNode node = classNode(declaring);
                method = node == null ? null : find(node, name, descriptor);
                if (method == null) {
                    declaring = node == null ? null : node.superName;
                }
            }
            if (method == null || method.instructions.size() == 0) {
                return List.of();
            }
            Reading reading = new Reading(declaring, method, active);
            List<Step> steps = Collections.unmodifiableList(reading.steps());
            SLEEPS.put(key, List.copyOf(new LinkedHashSet<>(reading.sleeps)));
            RAW_SOURCES.put(key, List.copyOf(new LinkedHashSet<>(reading.rawSources)));
            CACHE.put(key, steps);
            return steps;
        } finally {
            active.remove(key);
        }
    }

    private boolean inScope(String owner) {
        int slash = owner.lastIndexOf('/');
        String pkg = slash < 0 ? "" : owner.substring(0, slash);
        return scope.isEmpty() ? pkg.isEmpty() : pkg.equals(scope) || pkg.startsWith(scope + "/");
    }

    private ClassNode classNode(String owner) {
        String key = System.identityHashCode(loader) + ":" + owner;
        ClassNode cached = CLASSES.get(key);
        if (cached != null) {
            return cached;
        }
        try (InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(owner + ".class") : loader.getResourceAsStream(owner + ".class")) {
            if (in == null) {
                return null;
            }
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_FRAMES);
            CLASSES.put(key, node);
            return node;
        } catch (IOException e) {
            throw new IllegalStateException("cannot read the class " + owner, e);
        }
    }

    private static MethodNode find(ClassNode node, String name, String descriptor) {
        for (MethodNode m : node.methods) {
            if (m.name.equals(name) && m.desc.equals(descriptor)) {
                return m;
            }
        }
        return null;
    }

    /** One method's instructions, read in order. */
    private final class Reading {
        private final String owner;
        private final MethodNode method;
        private final Set<String> active;
        private final Frame<SourceValue>[] frames;
        private final AbstractInsnNode[] insns;
        /**
         * Lambdas handed to the SDK: read as that call's body, read for their sleeps and raw sources
         * only (a fanOut body, an awaited condition), or not at all (a once supplier).
         */
        private final Set<AbstractInsnNode> consumed = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<Step> steps = new ArrayList<>();
        private final List<List<Step>> branches = new ArrayList<>();
        /** Forks drawn without a join that a later join or get may still wait for. */
        private int unjoined;
        /** Where the code started the first of {@link #branches}: the fork's site, as the running code has it. */
        private String forkSite;
        /** javac copies a finally block to every exit; each copy is the same step on the same line. */
        private final boolean hasFinally;
        private final Set<String> seenInFinally = new HashSet<>();
        private int line;
        /** The source line of each instruction. */
        private final int[] lineAt;
        /** Thread.sleep calls in this method and in the code it calls. */
        private final List<String> sleeps = new ArrayList<>();
        /** Random sources and clock reads in this method and in the code it calls. */
        private final List<RawSource> rawSources = new ArrayList<>();
        private int current;
        private int madeLine;
        private Map<Integer, Integer> moves;
        private Map<Integer, Integer> sentFrom;

        Reading(String owner, MethodNode method, Set<String> active) {
            this.owner = owner;
            this.method = method;
            this.active = active;
            this.insns = method.instructions.toArray();
            this.hasFinally = method.tryCatchBlocks.stream().anyMatch(b -> b.type == null);
            try {
                this.frames = new Analyzer<>(new SourceInterpreter()).analyze(owner, method);
            } catch (AnalyzerException e) {
                throw new IllegalStateException("cannot read " + owner + "." + method.name, e);
            }
            this.lineAt = new int[insns.length];
            int at = 0;
            for (int i = 0; i < insns.length; i++) {
                if (insns[i] instanceof LineNumberNode n) {
                    at = n.line;
                }
                lineAt[i] = at;
            }
            consumeLambdas();
        }

        List<Step> steps() {
            readRange(0, insns.length);
            flushFork(false);
            return steps;
        }

        private void consumeLambdas() {
            for (int i = 0; i < insns.length; i++) {
                if (frames[i] != null && insns[i] instanceof MethodInsnNode m && m.owner.startsWith(SDK) && !inScope(m.owner)) {
                    int argc = Type.getArgumentTypes(m.desc).length;
                    for (int a = 0; a < argc; a++) {
                        AbstractInsnNode source = source(i, argc, a);
                        if (source instanceof InvokeDynamicInsnNode) {
                            consumed.add(source);
                        }
                    }
                }
            }
        }

        /** Reads the instructions from {@code from} up to {@code to}, adding their steps. */
        private void readRange(int from, int to) {
            boolean[] in = new boolean[insns.length];
            for (int i = Math.max(0, from); i < Math.min(to, insns.length); i++) {
                in[i] = true;
            }
            readIn(in);
        }

        /** Reads the instructions in the set, in order, adding their steps: an if or switch in it as a whole. */
        private void readIn(boolean[] in) {
            boolean[] done = new boolean[insns.length];
            for (int i = 0; i < insns.length; i++) {
                if (!in[i] || done[i]) {
                    continue;
                }
                AbstractInsnNode insn = insns[i];
                line = lineAt[i];
                madeLine = line;
                if (frames[i] == null) {
                    continue; // unreachable
                }
                current = i;
                // a plain if or switch is code: its calls are read where they are, with no branch of its own
                if (insn instanceof InvokeDynamicInsnNode indy && !consumed.contains(insn) && implementation(indy) != null) {
                    // a lambda given to plain code, such as list.forEach(i -> task(...))
                    Handle h = implementation(indy);
                    Method task = taskOf(h);
                    if (task != null) {
                        call(taskCall(task));
                    } else {
                        add(follow(h.getOwner(), h.getName(), h.getDesc()));
                    }
                } else if (insn instanceof MethodInsnNode m) {
                    Integer from = sentFrom().get(i);
                    if (from != null) {
                        line = lineAt[from];
                        current = from;
                        sdkCall(from, (MethodInsnNode) insns[from]);
                    } else if (CONDUCTOR.equals(m.owner) && m.getOpcode() == Opcodes.INVOKESTATIC) {
                        Integer to = moves.get(i);
                        if (to == null || !in[to]) {
                            sdkCall(i, m);
                        }
                    } else if (FUTURE.equals(m.owner) && m.name.equals("get")) {
                        joinPoint();
                    } else if (AGENT_CALL.equals(m.owner) && m.name.equals("ask")) {
                        // each ask is an AGENT task, named by the agent(..) that made the conversation
                        call(withDefinition(step(Command.Kind.AGENT, agentRef(i)), 3));
                    } else if (m.name.equals("<init>") && taskType(m.owner) != null) {
                        throw new IllegalStateException(site() + " creates a " + taskType(m.owner).getSimpleName()
                                + ", so its task methods would run in the workflow on every replay: take it as a"
                                + " constructor parameter of the workflow instead, and Conductor supplies one that"
                                + " schedules the tasks");
                    } else if (m.getOpcode() != Opcodes.INVOKESTATIC && !m.name.equals("<init>") && taskMethod(m) != null) {
                        // a call on a task stub, such as tasks.reserve(order)
                        call(taskCall(taskMethod(m)));
                    } else if ("java/lang/Thread".equals(m.owner) && m.name.equals("sleep")) {
                        sleeps.add(site());
                    } else if (rawSource(m.owner, m.name, m.desc) != null) {
                        rawSourcesOf(m.owner, m.name, m.desc);
                    } else if (!m.name.equals("<init>") && inScope(m.owner)) {
                        add(follow(m.owner, m.name, m.desc));
                    }
                }
            }
        }

        /** The steps of code this method calls, noting the sleeps and raw sources that code has. */
        private List<Step> follow(String owner, String name, String desc) {
            List<Step> steps = walk(owner, name, desc, active);
            sleeps.addAll(SLEEPS.getOrDefault(key(owner, name, desc), List.of()));
            rawSourcesOf(owner, name, desc);
            return steps;
        }

        private void add(List<Step> more) {
            if (!more.isEmpty()) {
                flushFork(false);
                // forks a body or helper left running (async in a doWhile, say), which a join here may wait for
                unjoined += unjoinedIn(more);
                steps.addAll(more);
            }
        }

        /** The forks without a join among these steps, and in the loops among them. */
        private static int unjoinedIn(List<Step> steps) {
            int n = 0;
            for (Step s : steps) {
                if (s instanceof Fork f && !f.joined()) {
                    n++;
                } else if (s instanceof InLoops in) {
                    n += unjoinedIn(in.steps());
                } else if (s instanceof Wait) {
                    n = Math.max(0, n - 1);
                }
            }
            return n;
        }

        /** The code waits here: for the lanes just started, or for a fork left running earlier. */
        private void joinPoint() {
            branches.removeIf(List::isEmpty);
            if (!branches.isEmpty()) {
                flushFork(true);
            } else if (unjoined > 0) {
                unjoined--;
                add(new Wait(site()));
            }
        }

        private void add(Step step) {
            add(List.of(step));
        }

        private void flushFork(boolean joined) {
            branches.removeIf(List::isEmpty);
            if (!branches.isEmpty()) {
                String site = forkSite != null ? forkSite : site();
                steps.add(new Fork(List.copyOf(branches), joined, site));
                if (!joined) {
                    unjoined++;
                }
            }
            branches.clear();
            forkSite = null;
        }

        private void call(Command command) {
            if (hasFinally && !seenInFinally.add(madeLine + ":" + command.name)) {
                return; // a copy of a finally block: drawn once
            }
            add(new Call(command, site()));
        }

        private String site() {
            String simple = owner.substring(owner.lastIndexOf('/') + 1);
            return simple + "." + method.name + ":" + line;
        }

        /** The last real instruction before {@code i}, or -1 (also for {@code i} -1). */
        private int prevReal(AbstractInsnNode[] code, int i) {
            for (int j = i - 1; j >= 0; j--) {
                if (code[j].getOpcode() >= 0) {
                    return j;
                }
            }
            return -1;
        }

        private int index(LabelNode label) {
            return method.instructions.indexOf(label);
        }

        private List<Integer> successors(int i) {
            List<Integer> out = jumpTargets(method.instructions, insns[i]);
            boolean jumpsAlways = insns[i].getOpcode() == Opcodes.GOTO || insns[i] instanceof TableSwitchInsnNode
                    || insns[i] instanceof LookupSwitchInsnNode;
            if (!jumpsAlways && !exits(insns[i])) {
                out.add(i + 1);
            }
            return out;
        }

        /** Where an instruction can jump to: a jump's target, a switch's default and cases. */
        private static List<Integer> jumpTargets(InsnList code, AbstractInsnNode insn) {
            List<Integer> out = new ArrayList<>();
            if (insn instanceof JumpInsnNode j) {
                out.add(code.indexOf(j.label));
            } else if (insn instanceof TableSwitchInsnNode t) {
                out.add(code.indexOf(t.dflt));
                t.labels.forEach(l -> out.add(code.indexOf(l)));
            } else if (insn instanceof LookupSwitchInsnNode l) {
                out.add(code.indexOf(l.dflt));
                l.labels.forEach(x -> out.add(code.indexOf(x)));
            }
            return out;
        }

        private boolean exits(AbstractInsnNode insn) {
            int op = insn.getOpcode();
            return (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) || op == Opcodes.ATHROW;
        }

        private void sdkCall(int i, MethodInsnNode m) {
            int argc = Type.getArgumentTypes(m.desc).length;
            // A builder chain written over several lines (human("x")\n .input(..)\n .await(..))
            // calls the server at its last link, and that line is the site the running code
            // records; the drawn step must carry the same, or the UI cannot place an execution
            // in this definition.
            List<MethodInsnNode> links = chain(i);
            line = makeLine(i, links);
            madeLine = line;
            int send = sendOf(i);
            if (send >= 0) {
                line = lineAt[send];
                current = send;
            }
            switch (m.name) {
                case "task" -> {
                    Command c = named(Command.Kind.SIMPLE, text(i, argc, 0, "task"));
                    chainArg(links, "ref").ifPresent(r -> c.explicitRef = r);
                    call(c);
                }
                case "sleep" -> call(named(Command.Kind.WAIT, "sleep"));
                case "sleepUntil" -> call(named(Command.Kind.WAIT, "sleep_until"));
                case "awaitCondition" -> {
                    bodyOf(i, argc, 0); // the condition runs again on every replay: only its sleeps and raw sources count
                    call(named(Command.Kind.WAIT, "condition"));
                }
                case "external" -> call(step(Command.Kind.WAIT, text(i, argc, 0, "external")));
                case "human" -> call(withDefinition(step(Command.Kind.HUMAN, text(i, argc, 0, "human")), 0));
                case "llm" -> call(withDefinition(step(Command.Kind.LLM, text(i, argc, 0, "llm")), 3));
                case "index" -> call(withDefinition(step(Command.Kind.INDEX_TEXT, text(i, argc, 0, "index")), 3));
                case "search" -> call(withDefinition(step(Command.Kind.SEARCH_INDEX, text(i, argc, 0, "search")), 3));
                case "agent" -> {} // a conversation: its asks are the steps
                case "mcp" -> {
                    boolean lists = links.stream().anyMatch(c -> c.name.equals("listTools"));
                    call(withDefinition(step(lists ? Command.Kind.MCP_LIST : Command.Kind.MCP_CALL, text(i, argc, 0, "mcp")), 3));
                }
                case "http" -> {
                    Command c = withDefinition(step(Command.Kind.HTTP, text(i, argc, 0, "http")), 3);
                    Map<String, Object> request = new LinkedHashMap<>();
                    request.put("method", "GET");
                    for (MethodInsnNode link : links) {
                        if (Set.of("get", "post", "put", "delete").contains(link.name)) {
                            request.put("method", link.name.toUpperCase(Locale.ROOT));
                            String uri = textOf(indexOf(link), 1, 0);
                            if (uri != null) {
                                request.put("uri", uri);
                            }
                        }
                    }
                    c.input.put("http_request", request);
                    call(c);
                }
                case "event" -> {
                    Command c = step(Command.Kind.EVENT, text(i, argc, 0, "event"));
                    c.fields.put("sink", chainArg(links, "to").orElse("conductor"));
                    call(c);
                }
                case "child" -> {
                    if (m.desc.startsWith("(Ljava/lang/String;I")) {
                        // child(name, version, input, type): any registered workflow
                        String name = text(i, argc, 0, "child");
                        String given = constant(i, argc, 1);
                        int version = given != null && given.matches("\\d+") ? Integer.parseInt(given) : 1;
                        Command c = named(Command.Kind.SUB_WORKFLOW, name);
                        c.fields.put("subWorkflowParam", Map.of("name", name, "version", version));
                        call(c);
                        return;
                    }
                    if (m.desc.startsWith("(Ljava/lang/String;")) {
                        // child(ref, definition, input, type): the definition exists only at run
                        // time, so the entry names ref, as a task name computed at run time shows
                        // as task (02-protocol §8, obligation 8)
                        Command c = step(Command.Kind.SUB_WORKFLOW, text(i, argc, 0, "child"));
                        c.fields.put("subWorkflowParam", Map.of("name", c.name, "version", 1));
                        call(c);
                        return;
                    }
                    Method target = target(i, argc, 0);
                    if (target != null) {
                        WorkflowSpec spec = WorkflowSpec.of(target);
                        Command c = named(Command.Kind.SUB_WORKFLOW, spec.name);
                        c.fields.put("subWorkflowParam", Map.of("name", spec.name, "version", spec.version));
                        call(c);
                    }
                }
                case "startWorkflow" -> {
                    String name;
                    int version = 1;
                    if (m.desc.startsWith("(Ljava/lang/String;")) {
                        name = text(i, argc, 0, "workflow");
                        String given = constant(i, argc, 1); // startWorkflow(name, version, input)
                        if (given != null && given.matches("\\d+")) {
                            version = Integer.parseInt(given);
                        }
                    } else {
                        Method target = target(i, argc, 0);
                        if (target == null) {
                            return;
                        }
                        WorkflowSpec spec = WorkflowSpec.of(target);
                        name = spec.name;
                        version = spec.version;
                    }
                    Command c = named(Command.Kind.START_WORKFLOW, "start_" + name);
                    Map<String, Object> start = new LinkedHashMap<>();
                    start.put("name", name);
                    start.put("version", version);
                    c.input.put("startWorkflow", start);
                    call(c);
                }
                case "async" -> {
                    if (branches.isEmpty()) {
                        forkSite = site();
                    }
                    branches.add(bodyOf(i, argc, 0));
                }
                case "join" -> joinPoint();
                case "fanOut", "fanOutEach" -> {
                    // the body runs again in every lane on every replay; its steps are drawn only at run time
                    bodyOf(i, argc, argc - 1);
                    add(new FanOut(m.desc.startsWith("(Ljava/lang/String;") ? text(i, argc, 0, "fanout") : "fanout", site()));
                }
                case "forEach" -> {
                    String loop = m.desc.startsWith("(Ljava/lang/String;") ? text(i, argc, 0, "for_each") : "for_each";
                    // a DO_WHILE of one task per item, run by the server
                    String task = serverTask(i, argc, argc - 1);
                    if (task != null) {
                        add(new Loop(loop, true, List.of(new Call(named(Command.Kind.SIMPLE, task), site())), site()));
                    } else {
                        // a body that is code: a loop of the code named after the forEach, as a doWhile is
                        List<Step> body = bodyOf(i, argc, argc - 1);
                        add(List.of(new InLoops(List.of(loop), List.copyOf(body), site())));
                    }
                }
                case "repeatUntil" -> add(new Loop("poll", false, bodyOf(i, argc, 0), site()));
                case "doWhile" -> {
                    List<Step> body = new ArrayList<>(bodyOf(i, argc, 1));
                    body.addAll(bodyOf(i, argc, 2));
                    if (!body.isEmpty()) {
                        add(List.of(new InLoops(List.of(text(i, argc, 0, "do_while")), List.copyOf(body), site())));
                    }
                }
                case "switchOn" -> switchOn(i, argc, links);
                default -> {
                    // once, now, random, workflowId: recorded values, not steps
                }
            }
        }

        private void switchOn(int i, int argc, List<MethodInsnNode> links) {
            Map<String, List<Step>> cases = new LinkedHashMap<>();
            List<Step> otherwise = List.of();
            int unnamed = 0;
            for (MethodInsnNode link : links) {
                int at = indexOf(link);
                int args = Type.getArgumentTypes(link.desc).length;
                if (link.name.equals("when")) {
                    String key = constant(at, args, 0);
                    cases.put(key != null ? key : "unknown_" + ++unnamed, bodyOf(at, args, 1));
                } else if (link.name.equals("otherwise")) {
                    otherwise = bodyOf(at, args, 0);
                }
            }
            add(new Decision(text(i, argc, 0, "switch"), cases, otherwise, site()));
        }

        private Command named(Command.Kind kind, String name) {
            return new Command(kind, name);
        }

        /** A server step, whose first argument is its reference name. */
        private Command step(Command.Kind kind, String ref) {
            Command c = named(kind, ref);
            c.explicitRef = ref;
            return c;
        }

        private Command withDefinition(Command c, int retries) {
            c.fields.put("taskDefinition", Entries.retryingDefinition(c.name, retries, 1));
            return c;
        }

        private List<Step> bodyOf(int i, int argc, int arg) {
            if (source(i, argc, arg) instanceof InvokeDynamicInsnNode indy && implementation(indy) != null) {
                Handle h = implementation(indy);
                Method task = taskOf(h);
                if (task != null) {
                    return List.of(new Call(taskCall(task), site()));
                }
                return follow(h.getOwner(), h.getName(), h.getDesc());
            }
            return List.of();
        }

        private Method taskOf(Handle h) {
            Method task = taskType(h.getOwner()) == null ? null : MethodRefs.method(loader, h);
            return task != null && task.isAnnotationPresent(WorkerTask.class) ? task : null;
        }

        /**
         * Notes the random sources and clock reads a call brings: the call itself when it is one
         * (also as a method reference, such as {@code Math::random}), else those of the code it
         * runs, already read.
         */
        private void rawSourcesOf(String owner, String name, String desc) {
            String[] raw = rawSource(owner, name, desc);
            if (raw != null) {
                rawSources.add(new RawSource(site(), raw[0], raw[1]));
            } else {
                rawSources.addAll(RAW_SOURCES.getOrDefault(key(owner, name, desc), List.of()));
            }
        }

        /** The {@code @WorkerTask} method an instance call names, or null. */
        private Method taskMethod(MethodInsnNode m) {
            if (taskType(m.owner) == null) {
                return null;
            }
            int tag = m.getOpcode() == Opcodes.INVOKEINTERFACE ? Opcodes.H_INVOKEINTERFACE : Opcodes.H_INVOKEVIRTUAL;
            Method method = MethodRefs.method(loader, new Handle(tag, m.owner, m.name, m.desc, m.itf));
            return method != null && method.isAnnotationPresent(WorkerTask.class) ? method : null;
        }

        /** The class an owner names when it has {@code @WorkerTask} methods, or null. */
        private Class<?> taskType(String owner) {
            if (owner.startsWith("java/") || owner.startsWith("javax/") || owner.startsWith("jdk/")
                    || owner.startsWith("sun/") || owner.startsWith("[") || (owner.startsWith(SDK) && !inScope(owner))) {
                return null;
            }
            try {
                Class<?> type = Class.forName(owner.replace('/', '.'), false, loader);
                return TaskStubs.isTaskType(type) ? type : null;
            } catch (ClassNotFoundException | LinkageError e) {
                return null;
            }
        }

        private Method target(int i, int argc, int arg) {
            if (source(i, argc, arg) instanceof InvokeDynamicInsnNode indy && implementation(indy) != null) {
                Handle h = implementation(indy);
                if (h.getName().startsWith("lambda$") && indy.bsmArgs[0] instanceof Type sam) {
                    // a lambda that does what a method reference does
                    return LambdaCalls.method(loader, h.getOwner(), h.getName(), h.getDesc(),
                            h.getTag() == Opcodes.H_INVOKESTATIC, Type.getArgumentTypes(indy.desc).length,
                            sam.getArgumentTypes().length);
                }
                return MethodRefs.method(loader, h);
            }
            return null;
        }

        /**
         * The task a {@code forEach} body runs on the server for each item, as {@code
         * LambdaCalls.item} decides at run time, or null for a body that is not one task call.
         */
        private String serverTask(int i, int argc, int arg) {
            if (!(source(i, argc, arg) instanceof InvokeDynamicInsnNode indy) || implementation(indy) == null) {
                return null;
            }
            Handle h = implementation(indy);
            Method task;
            if (h.getName().startsWith("lambda$")) {
                LambdaCalls.Plain plain = LambdaCalls.plain(loader, h.getOwner(), h.getName(), h.getDesc(),
                        h.getTag() == Opcodes.H_INVOKESTATIC, Type.getArgumentTypes(indy.desc).length);
                task = plain == null ? null : plain.task();
            } else {
                task = MethodRefs.method(loader, h);
                if (task != null && task.getParameterCount() != 1) {
                    task = null;
                }
            }
            WorkerTask annotation = task == null ? null : task.getAnnotation(WorkerTask.class);
            return annotation == null ? null : annotation.value();
        }

        private Handle implementation(InvokeDynamicInsnNode indy) {
            if (LAMBDA_FACTORY.equals(indy.bsm.getOwner()) && indy.bsmArgs.length > 1 && indy.bsmArgs[1] instanceof Handle h) {
                return h;
            }
            return null;
        }

        private int indexOf(AbstractInsnNode insn) {
            return method.instructions.indexOf(insn);
        }

        /** The instruction that produced an argument, when exactly one did. */
        private AbstractInsnNode source(int i, int argc, int arg) {
            Frame<SourceValue> frame = frames[i];
            int at = frame.getStackSize() - argc + arg;
            if (arg >= argc || at < 0) { // no such argument: llm() names no ref
                return null;
            }
            Set<AbstractInsnNode> sources = frame.getStack(at).insns;
            return sources.size() == 1 ? sources.iterator().next() : null;
        }

        private String text(int i, int argc, int arg, String otherwise) {
            String text = textOf(i, argc, arg);
            return text != null ? text : otherwise;
        }

        private String textOf(int i, int argc, int arg) {
            return source(i, argc, arg) instanceof LdcInsnNode ldc && ldc.cst instanceof String s ? s : null;
        }

        /**
         * A value known when the code is compiled, in the string form the running code keys it by
         * ({@code String.valueOf}): text, a number, a character, a boolean, or an enum constant by
         * its name. A static field that is not a constant is read from its class's initializer,
         * when it is set there to such a value. Null otherwise.
         */
        private String constant(int i, int argc, int arg) {
            AbstractInsnNode source = source(i, argc, arg);
            if (source instanceof MethodInsnNode m && isValueOf(m)) {
                return valueOf(m, constant(indexOf(m), 1, 0)); // boxed, or an enum's valueOf("NAME")
            }
            if (source instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETSTATIC) {
                return staticValue(f, 0);
            }
            return literal(source);
        }

        /** A static {@code valueOf} of one argument: boxing, or an enum constant by name. */
        private boolean isValueOf(MethodInsnNode m) {
            return m.getOpcode() == Opcodes.INVOKESTATIC && m.name.equals("valueOf") && Type.getArgumentTypes(m.desc).length == 1;
        }

        /** What {@code valueOf} makes of {@code value}, as text: a char or a boolean as itself. */
        private String valueOf(MethodInsnNode m, String value) {
            int sort = Type.getArgumentTypes(m.desc)[0].getSort();
            if (value == null || ((sort == Type.CHAR || sort == Type.BOOLEAN) && !value.matches("-?\\d+"))) {
                return null;
            }
            return switch (sort) {
                case Type.CHAR -> String.valueOf((char) Integer.parseInt(value));
                case Type.BOOLEAN -> String.valueOf(!"0".equals(value));
                default -> value;
            };
        }

        /** The value of an instruction that pushes a literal, as text; else null. */
        private String literal(AbstractInsnNode insn) {
            if (insn instanceof LdcInsnNode ldc && (ldc.cst instanceof String || ldc.cst instanceof Number)) {
                return String.valueOf(ldc.cst);
            }
            if (insn instanceof IntInsnNode n && n.getOpcode() != Opcodes.NEWARRAY) {
                return String.valueOf(n.operand);
            }
            int op = insn == null ? -1 : insn.getOpcode();
            if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) {
                return String.valueOf(op - Opcodes.ICONST_0);
            }
            if (op == Opcodes.LCONST_0 || op == Opcodes.LCONST_1) {
                return String.valueOf((long) (op - Opcodes.LCONST_0));
            }
            if (op >= Opcodes.FCONST_0 && op <= Opcodes.FCONST_2) {
                return String.valueOf((float) (op - Opcodes.FCONST_0));
            }
            if (op == Opcodes.DCONST_0 || op == Opcodes.DCONST_1) {
                return String.valueOf((double) (op - Opcodes.DCONST_0));
            }
            return null;
        }

        /**
         * A static field's value as text: an enum constant's name, or the literal its class's
         * static initializer sets it to ({@code static final Integer LIMIT = 100}); else null.
         */
        private String staticValue(FieldInsnNode f, int depth) {
            ClassNode owner = depth > 8 ? null : classNode(f.owner);
            if (owner == null) {
                return null;
            }
            for (FieldNode field : owner.fields) {
                if (field.name.equals(f.name) && (field.access & Opcodes.ACC_ENUM) != 0) {
                    return f.name;
                }
            }
            MethodNode init = find(owner, "<clinit>", "()V");
            AbstractInsnNode[] code = init == null ? new AbstractInsnNode[0] : init.instructions.toArray();
            for (int i = 0; i < code.length; i++) {
                if (code[i] instanceof FieldInsnNode put && put.getOpcode() == Opcodes.PUTSTATIC && put.owner.equals(f.owner)
                        && put.name.equals(f.name)) {
                    int v = prevReal(code, i);
                    AbstractInsnNode value = v < 0 ? null : code[v];
                    if (value instanceof MethodInsnNode m && isValueOf(m)) {
                        int a = prevReal(code, v);
                        return a < 0 ? null : valueOf(m, literal(code[a]));
                    }
                    if (value instanceof FieldInsnNode other && other.getOpcode() == Opcodes.GETSTATIC) {
                        return staticValue(other, depth + 1); // another constant, such as an enum's
                    }
                    return literal(value);
                }
            }
            return null;
        }

        /**
         * The name given to {@code agent(..)} for the conversation an {@code ask} at {@code i} is
         * on: back through the builder calls on it and the local variable holding it. A conversation
         * that reached the code from elsewhere, such as captured by a lambda, is named "agent".
         */
        private String agentRef(int i) {
            AbstractInsnNode at = receiver(i);
            for (int hops = 0; at != null && hops < 64; hops++) {
                if (at instanceof MethodInsnNode m && m.getOpcode() == Opcodes.INVOKESTATIC) {
                    return CONDUCTOR.equals(m.owner) && m.name.equals("agent") ? text(indexOf(m), 1, 0, "agent") : "agent";
                }
                if (at instanceof MethodInsnNode m) {
                    at = receiver(indexOf(m)); // a builder call such as remote(..): its receiver
                } else if (at instanceof VarInsnNode load && load.getOpcode() == Opcodes.ALOAD && frames[indexOf(load)] != null) {
                    Set<AbstractInsnNode> stores = frames[indexOf(load)].getLocal(load.var).insns;
                    if (stores.size() != 1 || !(stores.iterator().next() instanceof VarInsnNode store)
                            || store.getOpcode() != Opcodes.ASTORE || frames[indexOf(store)] == null) {
                        return "agent";
                    }
                    at = source(indexOf(store), 1, 0); // the value stored
                } else {
                    return "agent";
                }
            }
            return "agent";
        }

        /** The instruction that produced the receiver of the instance call at {@code i}, when one did. */
        private AbstractInsnNode receiver(int i) {
            if (!(insns[i] instanceof MethodInsnNode m) || frames[i] == null) {
                return null;
            }
            int argc = Type.getArgumentTypes(m.desc).length;
            return source(i, argc + 1, 0);
        }

        private int makeLine(int i, List<MethodInsnNode> links) {
            if (!links.isEmpty()) {
                int last = indexOf(links.get(links.size() - 1));
                if (last >= 0 && lineAt[last] > 0) {
                    return lineAt[last];
                }
            }
            return lineAt[i];
        }

        private int sendOf(int i) {
            int send = sending(i);
            return send >= 0 && lineAt[send] > 0 ? send : -1;
        }

        private Map<Integer, Integer> sentFrom() {
            if (sentFrom == null) {
                moves = new HashMap<>();
                sentFrom = new HashMap<>();
                for (int k = 0; k < insns.length; k++) {
                    if (frames[k] != null && insns[k] instanceof MethodInsnNode m && CONDUCTOR.equals(m.owner)
                            && m.getOpcode() == Opcodes.INVOKESTATIC) {
                        int from = makeLine(k, chain(k));
                        int send = sendOf(k);
                        if (send >= 0 && lineAt[send] != from) {
                            moves.put(k, send);
                            sentFrom.put(send, k);
                        }
                    }
                }
            }
            return sentFrom;
        }

        private int sending(int i) {
            AbstractInsnNode at = insns[i];
            boolean stored = false;
            for (int hops = 0; hops < 64; hops++) {
                int use = use(at, stored);
                if (use < 0) {
                    return -1;
                }
                stored |= receiver(use) != at;
                MethodInsnNode m = (MethodInsnNode) insns[use];
                if (!BUILDERS.contains(Type.getReturnType(m.desc).getInternalName())) {
                    return use;
                }
                at = m;
            }
            return -1;
        }

        private int use(AbstractInsnNode value, boolean stored) {
            for (int j = indexOf(value) + 1; j < insns.length; j++) {
                if (frames[j] != null && insns[j] instanceof MethodInsnNode m && m.getOpcode() != Opcodes.INVOKESTATIC
                        && m.owner.startsWith(SDK) && receiver(j) == value) {
                    return j;
                }
                if (!stored && frames[j] != null && insns[j] instanceof VarInsnNode s && s.getOpcode() == Opcodes.ASTORE
                        && source(j, 1, 0) == value) {
                    int load = onlyLoad(j);
                    return load < 0 ? -1 : use(insns[load], true);
                }
            }
            return -1;
        }

        private int onlyLoad(int store) {
            int slot = ((VarInsnNode) insns[store]).var;
            int found = -1;
            for (int k = 0; k < insns.length; k++) {
                if (frames[k] != null && insns[k] instanceof VarInsnNode l && l.getOpcode() == Opcodes.ALOAD && l.var == slot
                        && frames[k].getLocal(slot).insns.contains(insns[store])) {
                    if (found >= 0 || frames[k].getLocal(slot).insns.size() != 1) {
                        return -1;
                    }
                    found = k;
                }
            }
            return found >= 0 && alwaysOnce(store, found) ? found : -1;
        }

        private boolean alwaysOnce(int store, int load) {
            return !reachesFrom(store, load, k -> exits(insns[k])) && !reachesFrom(load, store, k -> k == load);
        }

        private boolean reachesFrom(int from, int stop, IntPredicate hit) {
            boolean[] seen = new boolean[insns.length];
            ArrayDeque<Integer> todo = new ArrayDeque<>(ways(from));
            while (!todo.isEmpty()) {
                int k = todo.poll();
                if (k < insns.length && k != stop && !seen[k] && frames[k] != null) {
                    if (hit.test(k)) {
                        return true;
                    }
                    seen[k] = true;
                    todo.addAll(ways(k));
                }
            }
            return false;
        }

        private List<Integer> ways(int k) {
            List<Integer> out = successors(k);
            for (TryCatchBlockNode tc : method.tryCatchBlocks) {
                if (index(tc.start) <= k && k < index(tc.end) && canThrow(insns[k])) {
                    out.add(index(tc.handler));
                }
            }
            return out;
        }

        private boolean canThrow(AbstractInsnNode insn) {
            int op = insn.getOpcode();
            return insn instanceof MethodInsnNode || insn instanceof InvokeDynamicInsnNode || insn instanceof FieldInsnNode
                    || insn instanceof TypeInsnNode || insn instanceof MultiANewArrayInsnNode || THROWING.contains(op)
                    || (op >= Opcodes.IALOAD && op <= Opcodes.SALOAD) || (op >= Opcodes.IASTORE && op <= Opcodes.SASTORE);
        }

        /** The builder calls made on the result of the call at {@code i}, in order. */
        private List<MethodInsnNode> chain(int i) {
            List<MethodInsnNode> links = new ArrayList<>();
            AbstractInsnNode current = insns[i];
            for (int j = i + 1; j < insns.length; j++) {
                if (insns[j] instanceof MethodInsnNode m && m.getOpcode() != Opcodes.INVOKESTATIC && receiver(j) == current) {
                    links.add(m);
                    current = m;
                }
            }
            return links;
        }

        private Optional<String> chainArg(List<MethodInsnNode> links, String name) {
            for (MethodInsnNode link : links) {
                if (link.name.equals(name)) {
                    return Optional.ofNullable(textOf(indexOf(link), Type.getArgumentTypes(link.desc).length, 0));
                }
            }
            return Optional.empty();
        }
    }
}
