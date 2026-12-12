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
package org.conductoross.conductor.sdk.internal.compiled;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.RecordComponent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;

import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.TaskStubs;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.NeedsJava;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.Refused;
import org.conductoross.conductor.sdk.internal.compiled.Value.Closure;
import org.conductoross.conductor.sdk.internal.compiled.Value.Concrete;
import org.conductoross.conductor.sdk.internal.compiled.Value.Fresh;
import org.conductoross.conductor.sdk.internal.compiled.Value.Sym;
import org.conductoross.conductor.sdk.internal.compiled.Value.Uninit;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

/**
 * Reads a workflow method's bytecode and writes the definition the server runs instead of the code.
 *
 * <p>Every path through the method is read; nothing the workflow's author wrote is run. Values
 * are {@link Value}s: constants, which are computed now (only operations known to be pure, and the
 * SDK's own builders); values the server reads at run time ({@link Sym}); and values only Java can
 * compute ({@link Expr.Tainted}). A call becomes a task; a decision on run-time values becomes a
 * SWITCH; values that differ where paths meet are read through a workflow variable that names
 * where to read them. Where only Java can compute what comes next, a glue task runs the method on
 * a host up to that point, with every call it already made answered from the execution.
 */
final class Evaluator {

    static final String SDK_PACKAGE = "org.conductoross.conductor.sdk.";
    private static final String CONDUCTOR = "org/conductoross/conductor/sdk/Conductor";
    private static final int STEP_BUDGET = 500_000;
    private static final int PATH_BUDGET = 256;

    final WorkflowSpec spec;
    final Object instance;
    final String glueType;
    final Graph graph = new Graph();
    final Markers markers = new Markers();
    final List<String> notes = new ArrayList<>();
    final Map<String, GluePoint> gluePoints = new LinkedHashMap<>();
    final Map<String, List<String>> siteRefs = new LinkedHashMap<>();
    /**
     * Check tasks: a value decoded into its Java type and encoded again, as a native run decodes it
     * at the call (failing where the native run fails). By check: the call whose result it decodes;
     * null for the workflow's input.
     */
    final Map<String, Command> checks = new LinkedHashMap<>();
    private final List<String> callRefs = new ArrayList<>();
    /** Each call's ref and the ref the native engine would give it before numbering: its own name. */
    final Map<String, String> nativeBases = new LinkedHashMap<>();
    private final Deque<List<Map<String, Object>>> outs = new ArrayDeque<>();
    private final Map<String, ClassNode> classes = new HashMap<>();
    private final Map<MethodNode, Flow> flows = new IdentityHashMap<>();
    private final Map<Flow, BitSet[]> liveness = new IdentityHashMap<>();
    private final Map<Class<?>, Boolean> plainRecords = new HashMap<>();
    private int armDepth;
    private int phis;
    private int steps;
    private Frame frame; // the frame whose instruction is being read: for sites of SDK callbacks
    private int framePc;
    private State frameState;
    Map<String, Object> outputParameters;
    /** While set, a call is handed here instead of emitted: a glue run's frontier is being found. */
    private java.util.function.Consumer<Command> capture;
    /** The frame a captured call was made in. */
    private Frame capturedIn;

    /** Thrown when a call is captured instead of emitted. */
    static final class CaptureStop extends RuntimeException {
        CaptureStop() {
            super(null, null, false, false);
        }
    }

    /** Where the instruction being read is, for the SDK's callbacks. */
    String siteNow() {
        return frame == null ? null : frame.site(framePc);
    }

    Evaluator(WorkflowSpec spec, Object instance, String glueType) {
        this.spec = spec;
        this.instance = instance;
        this.glueType = glueType;
    }

    // ------------------------------------------------------------------ results

    /** What reading a method's code ended with. */
    sealed interface Result {}

    /** Reached the stop instruction in this state. */
    record Reached(State state) implements Result {}

    /** Ended the workflow on every path: returned or threw. */
    record Ended() implements Result {}

    /** A glue task's possible outcomes. */
    static final class GluePoint {
        final String ref;
        /** Site key of a call the glue run can stop at, to the case of the SWITCH that follows. */
        final Map<String, String> frontiers = new LinkedHashMap<>();
        boolean mayReturn;
        boolean mayThrow;

        GluePoint(String ref) {
            this.ref = ref;
        }
    }

    /** One method being read. */
    final class Frame {
        final Class<?> owner;
        final MethodNode node;
        final Flow flow;
        final InsnList code;
        final boolean top;
        final String simple;

        Frame(Class<?> owner, MethodNode node, boolean top) {
            this.owner = owner;
            this.node = node;
            this.flow = flows.computeIfAbsent(node, Flow::new);
            this.code = node.instructions;
            this.top = top;
            String name = owner.getName();
            this.simple = name.substring(name.lastIndexOf('.') + 1);
        }

        String site(int pc) {
            return simple + "." + node.name + ":" + flow.line(pc);
        }

        /**
         * The call made at {@code pc}, as a running frame names it ({@code Entries.callSite}): its
         * line and the method it invokes, so calls of different methods on one line are apart.
         */
        String callSite(int pc) {
            return site(pc) + "/" + (code.get(pc) instanceof MethodInsnNode mi ? mi.name : "?");
        }
    }

    /** The operand stack, the locals, and what this path has done so far. */
    static final class State {
        final Value[] locals;
        final ArrayList<Value> stack = new ArrayList<>();
        final Map<String, Value> fields = new LinkedHashMap<>();
        final Map<String, Integer> sites = new LinkedHashMap<>();
        final LinkedHashSet<JsNode> guards = new LinkedHashSet<>();
        /**
         * Where this path computed, with Java alone, something that may throw, still unchecked:
         * its next call, decision, return or throw is made by a glue task, which runs that Java
         * and throws where Java throws. Null when nothing is owed.
         */
        String owes;

        State(int maxLocals) {
            this.locals = new Value[Math.max(maxLocals, 1)];
        }

        State copy() {
            State s = new State(locals.length);
            IdentityHashMap<Fresh, Fresh> copies = new IdentityHashMap<>();
            for (int i = 0; i < locals.length; i++) {
                s.locals[i] = copyOf(locals[i], copies);
            }
            stack.forEach(v -> s.stack.add(copyOf(v, copies)));
            fields.forEach((k, v) -> s.fields.put(k, copyOf(v, copies)));
            s.sites.putAll(sites);
            s.guards.addAll(guards);
            s.owes = owes;
            return s;
        }

        private static Value copyOf(Value v, IdentityHashMap<Fresh, Fresh> copies) {
            if (!(v instanceof Fresh f)) {
                return v;
            }
            Fresh known = copies.get(f);
            if (known != null) {
                return known;
            }
            Fresh c = new Fresh(f.map, f.javaType);
            copies.put(f, c);
            f.items.forEach(x -> c.items.add(copyOf(x, copies)));
            f.entries.forEach((k, x) -> c.entries.put(k, copyOf(x, copies)));
            return c;
        }

        void push(Value v) {
            stack.add(v);
        }

        Value pop() {
            return stack.remove(stack.size() - 1);
        }

        Value peek() {
            return stack.get(stack.size() - 1);
        }

        /** Replaces every reference to {@code from}: an object constructed, a value Java changed. */
        void replace(Value from, Value to) {
            for (int i = 0; i < locals.length; i++) {
                if (Objects.equals(locals[i], from)) {
                    locals[i] = to;
                }
            }
            stack.replaceAll(v -> Objects.equals(v, from) ? to : v);
            fields.replaceAll((k, v) -> Objects.equals(v, from) ? to : v);
        }
    }

    // ------------------------------------------------------------------ entry

    /** Reads the workflow method: the definition's tasks; {@link #outputParameters} is set when known. */
    List<Map<String, Object>> compile() {
        Method method = spec.method;
        MethodNode node = methodNode(method.getDeclaringClass(), method.getName(), Type.getMethodDescriptor(method));
        Frame f = new Frame(method.getDeclaringClass(), node, true);
        State s = new State(node.maxLocals);
        int slot = 0;
        if (!Modifier.isStatic(method.getModifiers())) {
            s.locals[slot++] = new Concrete(instance);
        }
        java.lang.reflect.Type[] types = method.getGenericParameterTypes();
        Class<?>[] raw = method.getParameterTypes();
        boolean whole = raw.length == 1 && !Json.isWrapped(types[0]);
        String[] names = raw.length == 0 || whole ? new String[raw.length] : parameterNames(method);
        Expr.Path inputRoot = new Expr.Path("workflow.input");
        List<Map<String, Object>> out = new ArrayList<>();
        if (needsInputCheck(method)) {
            // the input as the code receives it: decoded into the parameters and encoded again
            String ref = graph.alloc("check_input");
            checks.put(ref, null);
            Map<String, Object> in = new LinkedHashMap<>();
            in.put("check", ref);
            in.put("value", "${workflow.input}");
            out.add(graph.glue(ref, glueType, in, f.site(0)));
            inputRoot = new Expr.Path(ref).field("output").field("value");
        }
        for (int i = 0; i < raw.length; i++) {
            Expr.Path path = whole ? inputRoot : inputRoot.field(names[i]);
            s.locals[slot] = new Sym(path, types[i], !whole && !raw[i].isPrimitive());
            slot += raw[i] == long.class || raw[i] == double.class ? 2 : 1;
        }
        outs.push(out);
        try {
            run(f, s, 0, Flow.EXIT);
        } finally {
            outs.pop();
        }
        finishOutput(out);
        return out;
    }

    /** Whether the input could reach the code changed by decoding: anything but maps and objects. */
    private static boolean needsInputCheck(Method method) {
        for (java.lang.reflect.Type g : method.getGenericParameterTypes()) {
            Class<?> p = rawOf(g);
            if (p == Object.class) {
                continue;
            }
            if (!Map.class.isAssignableFrom(p)) {
                return true;
            }
            // a map of values decoded into a type (Map<String, Integer>: 1.5 is 1) is Java's
            if (g instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 2
                    && pt.getActualTypeArguments()[1] != Object.class && !(pt.getActualTypeArguments()[1] instanceof java.lang.reflect.WildcardType)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a call's result reaches the code changed by decoding: a result from outside this code. */
    private static boolean needsCheck(Command cmd) {
        if (!cmd.blocking() || cmd.method != null || cmd.kind == Command.Kind.SUB_WORKFLOW || cmd.kind == Command.Kind.WAIT) {
            return false; // a stub's or a child's result is this code's own type, encoded by it
        }
        Class<?> raw = rawOf(cmd.resultType);
        return raw != void.class && raw != Void.class && raw != Object.class && !Map.class.isAssignableFrom(raw);
    }

    private static String[] parameterNames(Method method) {
        return org.conductoross.conductor.sdk.internal.MethodRefs.parameterNames(method);
    }

    /** A final top-level TERMINATE that completes becomes the definition's output, when it can be. */
    @SuppressWarnings("unchecked")
    private void finishOutput(List<Map<String, Object>> out) {
        if (outputParameters != null || out.isEmpty()) {
            return;
        }
        Map<String, Object> last = out.get(out.size() - 1);
        if ("TERMINATE".equals(last.get("type"))) {
            Map<String, Object> in = (Map<String, Object>) last.get("inputParameters");
            if ("COMPLETED".equals(in.get("terminationStatus")) && in.get("workflowOutput") instanceof Map<?, ?> m) {
                outputParameters = (Map<String, Object>) m;
                out.remove(out.size() - 1);
            }
        }
    }

    // ------------------------------------------------------------------ reading a method

    private List<Map<String, Object>> out() {
        return outs.peek();
    }

    /** Reads from {@code pc} until {@code stop}: what it emits goes to the current sequence. */
    Result run(Frame f, State s, int pc, int stop) {
        // where reading is, for what is written away from an instruction (a return, a decision, a
        // value computed for the output): restored when this run ends, for the run that called it
        Frame outerFrame = frame;
        int outerPc = framePc;
        State outerState = frameState;
        try {
            return runFrom(f, s, pc, stop);
        } finally {
            frame = outerFrame;
            framePc = outerPc;
            frameState = outerState;
        }
    }

    private Result runFrom(Frame f, State s, int pc, int stop) {
        while (true) {
            frame = f;
            framePc = pc;
            frameState = s;
            if (pc == stop) {
                return new Reached(s);
            }
            if (pc == Flow.EXIT) {
                throw new IllegalStateException("ran past the end of " + f.site(0));
            }
            if (++steps > STEP_BUDGET) {
                throw refuse(f, pc, "the code runs too long to be read (a loop that does not end?)", null);
            }
            AbstractInsnNode insn = f.code.get(pc);
            int op = insn.getOpcode();
            if (op < 0) {
                pc++;
                continue;
            }
            if (f.flow.guarded(pc)) {
                pc = javaOnlyTry(f, s, pc);
                continue;
            }
            if (isDecision(insn)) {
                Cond c = condition(f, s.copy(), insn);
                if (c.taken >= 0) {
                    popOperands(s, insn);
                    pc = c.taken;
                    continue;
                }
                if (f.flow.inLoop(pc)) {
                    pc = javaOnlyLoop(f, s, pc);
                    continue;
                }
                Decided d = decide(f, s, pc);
                if (d == null) {
                    return new Ended();
                }
                s = d.state;
                pc = d.pc;
                continue;
            }
            if (op == Opcodes.GOTO) {
                pc = f.code.indexOf(((JumpInsnNode) insn).label);
                continue;
            }
            if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN) {
                return doReturn(f, s, pc, op);
            }
            if (op == Opcodes.ATHROW) {
                doThrow(f, s, pc);
                return new Ended();
            }
            try {
                step(f, s, pc, insn, false);
            } catch (EndedHere e) {
                return new Ended();
            } catch (NeedsJava nj) {
                throw refuse(f, pc, nj.why + " where the compiler needs it", "compute it in a task");
            }
            pc++;
        }
    }

    // ------------------------------------------------------------------ returns and throws

    private Result doReturn(Frame f, State s, int pc, int op) {
        Value v = op == Opcodes.RETURN ? null : s.pop();
        if (!f.top) {
            State r = s.copy();
            r.stack.clear();
            if (v != null) {
                r.push(v);
            }
            return new Reached(r);
        }
        String site = f.site(pc);
        try {
            if (s.owes != null) {
                throw new NeedsJava("Java may throw before it: " + s.owes, site);
            }
            Object output = workflowOutput(v, s, site);
            flushGuards(f, s, pc);
            if (armDepth == 0 && output instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> params = (Map<String, Object>) m;
                outputParameters = params;
            } else {
                out().add(graph.completed(graph.alloc("return"), output, site));
            }
        } catch (NeedsJava nj) {
            glueToEnd(f, s, pc, nj);
        }
        return new Ended();
    }

    /** The workflow's output for a returned value, as {@code Json.encodeOutput} shapes it. */
    private Object workflowOutput(Value v, State s, String site) {
        java.lang.reflect.Type type = spec.method.getGenericReturnType();
        Class<?> raw = spec.method.getReturnType();
        if (v == null || raw == void.class || raw == Void.class) {
            return new LinkedHashMap<String, Object>();
        }
        if (raw == boolean.class) { // the JVM returns a boolean as an int
            v = v instanceof Concrete c && c.value() instanceof Integer i ? new Concrete(i != 0) : asJava(v, Type.BOOLEAN_TYPE);
        } else {
            v = charOutIfChar(v, raw); // a char or Character, which the JVM holds as its code
        }
        if (v instanceof Concrete c) {
            return Entries.escape(Json.encodeOutput(c.value()));
        }
        Object placed = place(v, site);
        if (Json.isWrapped(type)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("result", placed);
            return m;
        }
        if (v instanceof Sym sym && sym.expr() instanceof Expr.Path p && !Map.class.isAssignableFrom(raw) && raw != Object.class) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (String name : jsonProperties(raw)) {
                m.put(name, Expr.server(p.field(name)));
            }
            return m;
        }
        // a map or an object: the whole value, which TERMINATE spreads into the output
        return placed;
    }

    private void doThrow(Frame f, State s, int pc) {
        Value ex = s.pop();
        String site = f.site(pc);
        try {
            if (s.owes != null) {
                throw new NeedsJava("Java may throw before it: " + s.owes, site);
            }
            if (ex instanceof Concrete c && c.value() instanceof Throwable t) {
                String reason = t instanceof WorkflowFailedException || t instanceof TaskFailure
                        ? t.getMessage()
                        : t.getClass().getSimpleName() + ": " + t.getMessage();
                Object placed = substitute(reason, site);
                if (placed == reason) {
                    placed = Entries.escape(reason); // constant text: the server reads ${...} in it
                }
                flushGuards(f, s, pc);
                out().add(graph.failed(graph.alloc("throw"), placed, site));
                return;
            }
            throw new NeedsJava("throws an exception made at run time", site);
        } catch (NeedsJava nj) {
            glueToEnd(f, s, pc, nj);
        }
    }

    // ------------------------------------------------------------------ decisions

    private static boolean isDecision(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        return insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode
                || insn instanceof JumpInsnNode && op != Opcodes.GOTO && op != Opcodes.JSR;
    }

    /** A condition at a jump or switch: the target when it is known now, else its JavaScript. */
    record Cond(int taken, JsNode js, Expr.Tainted tainted, int[] keys, int[] targets, int dflt) {}

    private static void popOperands(State s, AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (op >= Opcodes.IF_ICMPEQ && op <= Opcodes.IF_ACMPNE) {
            s.pop();
            s.pop();
        } else {
            s.pop();
        }
    }

    private Cond condition(Frame f, State s, AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (insn instanceof TableSwitchInsnNode t) {
            Value key = s.pop();
            int[] keys = new int[t.labels.size()];
            int[] targets = new int[keys.length];
            for (int i = 0; i < keys.length; i++) {
                keys[i] = t.min + i;
                targets[i] = f.code.indexOf(t.labels.get(i));
            }
            return switchCond(f, key, keys, targets, f.code.indexOf(t.dflt));
        }
        if (insn instanceof LookupSwitchInsnNode l) {
            Value key = s.pop();
            int[] keys = l.keys.stream().mapToInt(Integer::intValue).toArray();
            int[] targets = l.labels.stream().mapToInt(x -> f.code.indexOf(x)).toArray();
            return switchCond(f, key, keys, targets, f.code.indexOf(l.dflt));
        }
        JumpInsnNode j = (JumpInsnNode) insn;
        int target = f.code.indexOf(j.label);
        int next = f.code.indexOf(insn) + 1;
        if (op == Opcodes.IFNULL || op == Opcodes.IFNONNULL) {
            Value v = s.pop();
            Boolean isNull = knownNull(v);
            if (isNull != null) {
                return known(isNull == (op == Opcodes.IFNULL) ? target : next);
            }
            if (taintOf(v) != null) {
                return tainted(taintOf(v));
            }
            JsNode test = new JsNode.Op("==", jsOf(v), new JsNode.Const(null));
            return new Cond(-1, op == Opcodes.IFNULL ? test : new JsNode.Not(test), null, null, null, 0);
        }
        if (op == Opcodes.IF_ACMPEQ || op == Opcodes.IF_ACMPNE) {
            Value b = s.pop();
            Value a = s.pop();
            if (a instanceof Concrete ca && b instanceof Concrete cb) {
                return known((ca.value() == cb.value()) == (op == Opcodes.IF_ACMPEQ) ? target : next);
            }
            JsNode test = referenceEquality(a, b);
            if (test == null) {
                Expr.Tainted t = taintOf(a) != null ? taintOf(a) : taintOf(b);
                return tainted(t != null ? t : new Expr.Tainted("compares objects by reference (==)", null));
            }
            return new Cond(-1, op == Opcodes.IF_ACMPEQ ? test : new JsNode.Not(test), null, null, null, 0);
        }
        if (op >= Opcodes.IF_ICMPEQ && op <= Opcodes.IF_ICMPLE) {
            Value b = s.pop();
            Value a = s.pop();
            if (a instanceof Concrete ca && b instanceof Concrete cb) {
                return known(compare(op - Opcodes.IF_ICMPEQ, intOf(ca.value()), intOf(cb.value())) ? target : next);
            }
            Expr.Tainted t = taintOf(a) != null ? taintOf(a) : taintOf(b);
            if (t != null) {
                return tainted(t);
            }
            return new Cond(-1, cmp(op - Opcodes.IF_ICMPEQ, jsInt(a), jsInt(b)), null, null, null, 0);
        }
        // IFEQ .. IFLE against zero
        Value v = s.pop();
        if (v instanceof Concrete c) {
            return known(compare(op - Opcodes.IFEQ, intOf(c.value()), 0) ? target : next);
        }
        if (taintOf(v) != null) {
            return tainted(taintOf(v));
        }
        if (isBoolean(v) && (op == Opcodes.IFEQ || op == Opcodes.IFNE)) {
            JsNode b = jsOf(v);
            return new Cond(-1, op == Opcodes.IFNE ? b : new JsNode.Not(b), null, null, null, 0);
        }
        return new Cond(-1, cmp(op - Opcodes.IFEQ, jsInt(v), new JsNode.Const(0)), null, null, null, 0);
    }

    private Cond switchCond(Frame f, Value key, int[] keys, int[] targets, int dflt) {
        if (key instanceof Concrete c) {
            int k = intOf(c.value());
            for (int i = 0; i < keys.length; i++) {
                if (keys[i] == k) {
                    return known(targets[i]);
                }
            }
            return known(dflt);
        }
        if (taintOf(key) != null) {
            return tainted(taintOf(key));
        }
        return new Cond(-1, jsInt(key), null, keys, targets, dflt);
    }

    private static Cond known(int target) {
        return new Cond(target, null, null, null, null, 0);
    }

    private static Cond tainted(Expr.Tainted t) {
        return new Cond(-1, null, t, null, null, 0);
    }

    private static boolean compare(int rel, int a, int b) {
        return switch (rel) {
            case 0 -> a == b;
            case 1 -> a != b;
            case 2 -> a < b;
            case 3 -> a >= b;
            case 4 -> a > b;
            default -> a <= b;
        };
    }

    private static JsNode cmp(int rel, JsNode a, JsNode b) {
        String op = switch (rel) {
            case 0 -> "===";
            case 1 -> "!==";
            case 2 -> "<";
            case 3 -> ">=";
            case 4 -> ">";
            default -> "<=";
        };
        return new JsNode.Op(op, a, b);
    }

    /** {@code a == b} on references: an enum against a constant, or a value against null. */
    private JsNode referenceEquality(Value a, Value b) {
        if (knownNull(a) == Boolean.TRUE || knownNull(b) == Boolean.TRUE) {
            Value other = knownNull(a) == Boolean.TRUE ? b : a;
            return taintOf(other) != null ? null : new JsNode.Op("==", jsOf(other), new JsNode.Const(null));
        }
        Value sym = a instanceof Sym ? a : b;
        Value con = a instanceof Sym ? b : a;
        if (sym instanceof Sym s && con instanceof Concrete c && c.value() instanceof Enum<?> e && plainEnum(e.getDeclaringClass())
                && taintOf(sym) == null) {
            return new JsNode.Op("===", jsOf(s), new JsNode.Const(String.valueOf(Json.plain(e))));
        }
        return null;
    }

    /** What a decision came to: where reading goes on, in what state; null when every path ended. */
    record Decided(int pc, State state) {}

    /** A node of the decision tree: the tests a decision runs before reaching an arm. */
    sealed interface DNode {}

    record Test(JsNode cond, DNode yes, DNode no) implements DNode {}

    record Multi(JsNode key, int[] keys, DNode[] targets, DNode dflt) implements DNode {}

    record Leaf(int pc, State state, int[] id) implements DNode {}

    record NeedsGlue(Expr.Tainted why) implements DNode {}

    private Decided decide(Frame f, State s, int pc) {
        if (s.owes != null) {
            // Java may throw before it decides: Java decides
            return glueDecision(f, s, pc, new Expr.Tainted("Java may throw before it: " + s.owes, f.site(pc)));
        }
        flushGuards(f, s, pc);
        String name = decisionName(f, pc);
        int[] leafCount = {0};
        int[] paths = {0};
        DNode tree = explore(f, s.copy(), pc, leafCount, paths);
        NeedsGlue glue = firstGlue(tree);
        if (glue != null) {
            return glueDecision(f, s, pc, glue.why());
        }
        List<Leaf> leaves = new ArrayList<>();
        collect(tree, leaves);
        // What each path dereferences on its way to its arm is checked on that path alone: Java
        // throws only where it dereferences, and another path may never do it. (The state's own
        // checks were made above, before the decision.)
        Map<Integer, Set<JsNode>> checksOf = new HashMap<>();
        for (Leaf l : leaves) {
            checksOf.put(l.id()[0], new LinkedHashSet<>(l.state().guards));
            l.state().guards.clear();
        }
        // arms by where they start: tests that end at the same instruction are one arm
        Map<Integer, List<Leaf>> arms = new LinkedHashMap<>();
        for (Leaf l : leaves) {
            arms.computeIfAbsent(l.pc(), k -> new ArrayList<>()).add(l);
        }
        if (arms.size() == 1) {
            int at = arms.keySet().iterator().next();
            State merged = mergeByTree(tree, arms.get(at), f, pc);
            addPathChecks(merged, tree, checksOf);
            return new Decided(at, merged);
        }
        int join = f.flow.join(arms.keySet());
        List<String> keys = armKeys(tree, arms);
        List<Integer> armPcs = new ArrayList<>(arms.keySet());
        List<List<Map<String, Object>>> seqs = new ArrayList<>();
        List<Result> results = new ArrayList<>();
        armDepth++;
        try {
            for (int a = 0; a < armPcs.size(); a++) {
                List<Leaf> group = arms.get(armPcs.get(a));
                State armState = mergeByTree(tree, group, f, pc);
                List<Map<String, Object>> seq = new ArrayList<>();
                outs.push(seq);
                try {
                    results.add(run(f, armState, armPcs.get(a), join));
                } finally {
                    outs.pop();
                }
                seqs.add(seq);
            }
        } finally {
            armDepth--;
        }
        boolean silent = seqs.stream().allMatch(List::isEmpty) && results.stream().allMatch(r -> r instanceof Reached);
        if (silent) {
            State merged = mergeSilently(tree, arms, armPcs, results, f, pc, join);
            if (merged != null) {
                // the checks of each path, those before its arm and those in it, on that path alone
                Map<Integer, Set<JsNode>> all = new HashMap<>();
                for (int a = 0; a < armPcs.size(); a++) {
                    Set<JsNode> inArm = ((Reached) results.get(a)).state().guards;
                    for (Leaf l : arms.get(armPcs.get(a))) {
                        Set<JsNode> checks = new LinkedHashSet<>(checksOf.get(l.id()[0]));
                        checks.addAll(inArm);
                        all.put(l.id()[0], checks);
                    }
                }
                merged.guards.clear();
                addPathChecks(merged, tree, all);
                return new Decided(join, merged);
            }
        }
        // an arm that reaches the join makes the checks it still owes before it: after the join,
        // every path would make them
        for (int a = 0; a < armPcs.size(); a++) {
            if (results.get(a) instanceof Reached r && !r.state().guards.isEmpty()) {
                outs.push(seqs.get(a));
                try {
                    flushGuards(f, r.state(), join);
                } finally {
                    outs.pop();
                }
            }
        }
        String site = f.site(pc);
        // a negated read of a boolean is the source's !x (a comparison arrives negated from javac's jump)
        if (tree instanceof Test t && t.cond() instanceof JsNode.Not n && !(n.a() instanceof JsNode.Op)
                && name.startsWith("if_") && !name.startsWith("if_line")) {
            name = "if_not_" + name.substring(3); // if (!x): its true case is "not x"
        }
        String ref = graph.alloc(name);
        JsNode.Script script = new JsNode.Script();
        Map<Integer, String> keyOf = new HashMap<>();
        for (int a = 0; a < armPcs.size(); a++) {
            keyOf.put(armPcs.get(a), keys.get(a));
        }
        // what a path dereferences is checked on that path, before it takes its arm
        boolean checks = checksOf.values().stream().anyMatch(c -> !c.isEmpty());
        String body = render(tree, script, keyOf, checksOf);
        Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
        List<Integer> reached = new ArrayList<>();
        for (int a = 0; a < armPcs.size(); a++) {
            if (results.get(a) instanceof Reached) {
                reached.add(a);
            }
        }
        int flat = -1;
        if (reached.isEmpty()) {
            // every arm ends the workflow: the longest goes after the switch, the others end it first
            flat = 0;
            for (int a = 1; a < seqs.size(); a++) {
                if (seqs.get(a).size() >= seqs.get(flat).size()) {
                    flat = a;
                }
            }
        } else if (reached.size() == 1) {
            flat = reached.get(0);
        }
        State after = null;
        if (flat < 0) {
            List<State> states = new ArrayList<>();
            List<List<Map<String, Object>>> reachedSeqs = new ArrayList<>();
            for (int a : reached) {
                states.add(((Reached) results.get(a)).state());
                reachedSeqs.add(seqs.get(a));
            }
            after = phi(states, reachedSeqs, f, join, site);
        } else if (results.get(flat) instanceof Reached r) {
            after = r.state();
        }
        for (int a = 0; a < armPcs.size(); a++) {
            cases.put(keys.get(a), a == flat ? new ArrayList<>() : seqs.get(a));
        }
        if (canFail(tree) || checks) {
            cases.put("fail", failArm(f, s, pc));
        }
        out().add(graph.decision(ref, JsNode.program(body), script.bindings, cases, new ArrayList<>(), site));
        if (flat >= 0) {
            out().addAll(seqs.get(flat));
        }
        return after == null ? null : new Decided(join, after);
    }

    private DNode explore(Frame f, State s, int pc, int[] leaves, int[] paths) {
        if (++paths[0] > PATH_BUDGET) {
            throw refuse(f, pc, "the decision has too many ways through it to compile", null);
        }
        while (true) {
            if (++steps > STEP_BUDGET) {
                throw refuse(f, pc, "the code runs too long to be read", null);
            }
            AbstractInsnNode insn = f.code.get(pc);
            int op = insn.getOpcode();
            if (op < 0) {
                pc++;
                continue;
            }
            if (isDecision(insn)) {
                Cond c = condition(f, s, insn);
                if (c.taken >= 0) {
                    pc = c.taken;
                    continue;
                }
                if (c.tainted != null) {
                    return new NeedsGlue(c.tainted);
                }
                if (c.keys == null) {
                    // javac jumps on the negation of the source's condition: the fall-through is "true"
                    int target = f.code.indexOf(((JumpInsnNode) insn).label);
                    DNode yes = explore(f, s.copy(), pc + 1, leaves, paths);
                    DNode no = explore(f, s.copy(), target, leaves, paths);
                    return new Test(negate(c.js), yes, no);
                }
                DNode[] targets = new DNode[c.targets.length];
                for (int i = 0; i < targets.length; i++) {
                    targets[i] = explore(f, s.copy(), c.targets[i], leaves, paths);
                }
                return new Multi(c.js, c.keys, targets, explore(f, s.copy(), c.dflt, leaves, paths));
            }
            if (op == Opcodes.GOTO) {
                pc = f.code.indexOf(((JumpInsnNode) insn).label);
                continue;
            }
            if (f.flow.guarded(pc) || !pureStep(f, s, insn)) {
                return new Leaf(pc, s, new int[] {leaves[0]++});
            }
            try {
                step(f, s, pc, insn, true);
            } catch (Refused | NeedsJava e) {
                return new Leaf(pc, s, new int[] {leaves[0]++});
            }
            pc++;
        }
    }

    private static JsNode negate(JsNode js) {
        return js instanceof JsNode.Not n ? n.a() : new JsNode.Not(js);
    }

    private static NeedsGlue firstGlue(DNode n) {
        return switch (n) {
            case NeedsGlue g -> g;
            case Test t -> firstGlue(t.yes()) != null ? firstGlue(t.yes()) : firstGlue(t.no());
            case Multi m -> {
                for (DNode d : m.targets()) {
                    if (firstGlue(d) != null) {
                        yield firstGlue(d);
                    }
                }
                yield firstGlue(m.dflt());
            }
            case Leaf l -> null;
        };
    }

    private static void collect(DNode n, List<Leaf> out) {
        switch (n) {
            case Leaf l -> out.add(l);
            case Test t -> {
                collect(t.yes(), out);
                collect(t.no(), out);
            }
            case Multi m -> {
                for (DNode d : m.targets()) {
                    collect(d, out);
                }
                collect(m.dflt(), out);
            }
            case NeedsGlue g -> {}
        }
    }

    /** The case names: {@code true}/{@code false} for an if, the labels or positions otherwise. */
    private List<String> armKeys(DNode tree, Map<Integer, List<Leaf>> arms) {
        List<String> keys = new ArrayList<>();
        if (tree instanceof Test t && arms.size() == 2 && t.yes() instanceof Leaf y && t.no() instanceof Leaf) {
            for (int pc : arms.keySet()) {
                keys.add(pc == y.pc() ? "true" : "false");
            }
            return keys;
        }
        if (tree instanceof Multi m && m.targets().length + 1 >= arms.size()) {
            for (int pc : arms.keySet()) {
                StringBuilder label = new StringBuilder();
                for (int i = 0; i < m.targets().length; i++) {
                    if (m.targets()[i] instanceof Leaf l && l.pc() == pc) {
                        Object[] constants = ordinals.get(m.key());
                        Object name = constants != null && m.keys()[i] >= 0 && m.keys()[i] < constants.length
                                ? Json.plain(constants[m.keys()[i]]) : m.keys()[i];
                        label.append(label.length() == 0 ? "" : ",").append(name);
                    }
                }
                if (m.dflt() instanceof Leaf d && d.pc() == pc) {
                    label.append(label.length() == 0 ? "default" : ",default");
                }
                keys.add(label.length() == 0 ? "case_" + (keys.size() + 1) : label.toString());
            }
            return dedupe(keys);
        }
        for (int i = 0; i < arms.size(); i++) {
            keys.add("case_" + (i + 1));
        }
        return keys;
    }

    private static List<String> dedupe(List<String> keys) {
        Set<String> seen = new java.util.HashSet<>(Set.of("fail")); // the decision's own case
        List<String> out = new ArrayList<>();
        for (String k : keys) {
            String key = k;
            for (int n = 2; !seen.add(key); n++) {
                key = k + "_" + n;
            }
            out.add(key);
        }
        return out;
    }

    /** The decision as JavaScript statements that return the case to take, each path making its own checks first. */
    private String render(DNode n, JsNode.Script script, Map<Integer, String> keyOf, Map<Integer, Set<JsNode>> checksOf) {
        return switch (n) {
            case Leaf l -> {
                StringBuilder sb = new StringBuilder();
                for (JsNode g : checksOf.getOrDefault(l.id()[0], Set.of())) {
                    sb.append(script.js(g)).append("; ");
                }
                yield sb.append("return '").append(keyOf.get(l.pc())).append("';").toString();
            }
            case Test t -> "if (" + script.js(t.cond()) + ") { " + render(t.yes(), script, keyOf, checksOf) + " } else { "
                    + render(t.no(), script, keyOf, checksOf) + " }";
            case Multi m -> {
                StringBuilder sb = new StringBuilder("switch (" + script.js(m.key()) + ") {");
                for (int i = 0; i < m.keys().length; i++) {
                    sb.append(" case ").append(m.keys()[i]).append(": { ")
                            .append(render(m.targets()[i], script, keyOf, checksOf)).append(" }");
                }
                sb.append(" default: { ").append(render(m.dflt(), script, keyOf, checksOf)).append(" } }");
                yield sb.toString();
            }
            case NeedsGlue g -> throw new IllegalStateException("glue in a decision being rendered");
        };
    }

    /** Whether evaluating the decision can fail where Java throws (a null, an index out of range). */
    private static boolean canFail(DNode n) {
        return switch (n) {
            case Leaf l -> false;
            case Test t -> canFail(t.cond()) || canFail(t.yes()) || canFail(t.no());
            case Multi m -> canFail(m.key()) || Arrays.stream(m.targets()).anyMatch(Evaluator::canFail) || canFail(m.dflt());
            case NeedsGlue g -> false;
        };
    }

    static boolean canFail(JsNode n) {
        return switch (n) {
            case JsNode.Call c -> !Set.of("eq", "oeq", "dcmpl", "dcmpg", "key", "str", "z", "zstr", "cstr", "bothnull", "num").contains(c.fn())
                    || c.args().stream().anyMatch(Evaluator::canFail);
            case JsNode.Op o -> canFail(o.a()) || canFail(o.b());
            case JsNode.Not x -> canFail(x.a());
            case JsNode.Cond c -> canFail(c.test()) || canFail(c.a()) || canFail(c.b());
            default -> false;
        };
    }

    /**
     * The state an arm starts in: its paths agree on the locals (a test stores nothing), and a
     * value they leave on the stack differently (a ternary) is chosen by the same tests.
     */
    private State mergeByTree(DNode tree, List<Leaf> group, Frame f, int pc) {
        State first = group.get(0).state();
        if (group.size() == 1) {
            return first.copy();
        }
        State merged = first.copy();
        for (int i = 0; i < merged.stack.size(); i++) {
            int slot = i;
            boolean same = group.stream().allMatch(l -> Value.same(l.state().stack.get(slot), first.stack.get(slot)));
            if (!same) {
                Map<Integer, Value> byLeaf = new HashMap<>();
                group.forEach(l -> byLeaf.put(l.id()[0], l.state().stack.get(slot)));
                merged.stack.set(i, select(tree, byLeaf, f, pc));
            }
        }
        for (Leaf l : group) {
            merged.guards.addAll(l.state().guards);
            merged.owes = merged.owes != null ? merged.owes : l.state().owes;
        }
        return merged;
    }

    /**
     * The checks paths that merge without a SWITCH owe, as one check that makes each path's own,
     * chosen by the decision's tests: a path that never dereferences a value never fails on it.
     */
    private void addPathChecks(State merged, DNode tree, Map<Integer, Set<JsNode>> checksOf) {
        if (checksOf.values().stream().anyMatch(c -> !c.isEmpty())) {
            merged.guards.add(pathChecks(tree, checksOf));
        }
    }

    private JsNode pathChecks(DNode n, Map<Integer, Set<JsNode>> checksOf) {
        return switch (n) {
            case Leaf l -> {
                Set<JsNode> checks = checksOf.getOrDefault(l.id()[0], Set.of());
                yield checks.isEmpty() ? new JsNode.Const(true) : new JsNode.Call("all", List.copyOf(checks));
            }
            case Test t -> new JsNode.Cond(t.cond(), pathChecks(t.yes(), checksOf), pathChecks(t.no(), checksOf));
            case Multi m -> {
                JsNode out = pathChecks(m.dflt(), checksOf);
                for (int i = m.keys().length - 1; i >= 0; i--) {
                    out = new JsNode.Cond(new JsNode.Op("===", m.key(), new JsNode.Const(m.keys()[i])),
                            pathChecks(m.targets()[i], checksOf), out);
                }
                yield out;
            }
            case NeedsGlue g -> new JsNode.Const(true);
        };
    }

    /** A value chosen by the decision's tests, as JavaScript; values not JavaScript-able are Java's. */
    private Value select(DNode tree, Map<Integer, Value> byLeaf, Frame f, int pc) {
        java.lang.reflect.Type type = null;
        boolean nullable = false;
        for (Value v : byLeaf.values()) {
            if (taintOf(v) != null || !scalar(v)) {
                return new Sym(new Expr.Tainted("a value chosen by a condition the server cannot compute", f.site(pc)),
                        typeOf(v), true);
            }
            type = type == null ? typeOf(v) : common(type, typeOf(v));
            nullable |= v instanceof Sym s ? s.nullable() : ((Concrete) v).value() == null;
        }
        return new Sym(new Expr.Js(selectJs(tree, byLeaf)), type, nullable);
    }

    private JsNode selectJs(DNode n, Map<Integer, Value> byLeaf) {
        return switch (n) {
            case Leaf l -> byLeaf.containsKey(l.id()[0]) ? jsOf(byLeaf.get(l.id()[0])) : new JsNode.Const(null);
            case Test t -> new JsNode.Cond(t.cond(), selectJs(t.yes(), byLeaf), selectJs(t.no(), byLeaf));
            case Multi m -> {
                JsNode out = selectJs(m.dflt(), byLeaf);
                for (int i = m.keys().length - 1; i >= 0; i--) {
                    out = new JsNode.Cond(new JsNode.Op("===", m.key(), new JsNode.Const(m.keys()[i])),
                            selectJs(m.targets()[i], byLeaf), out);
                }
                yield out;
            }
            case NeedsGlue g -> new JsNode.Const(null);
        };
    }

    /**
     * Arms that emitted nothing and all reached the join: the values they differ in are chosen by
     * the decision's tests, with no SWITCH. Null when a value cannot be chosen that way.
     */
    private State mergeSilently(DNode tree, Map<Integer, List<Leaf>> arms, List<Integer> armPcs, List<Result> results,
            Frame f, int pc, int join) {
        State first = ((Reached) results.get(0)).state();
        State merged = first.copy();
        BitSet live = live(f, join);
        for (int i = 0; i < merged.locals.length; i++) {
            if (!live.get(i)) {
                continue;
            }
            int slot = i;
            boolean same = results.stream().allMatch(r -> Value.same(((Reached) r).state().locals[slot], first.locals[slot]));
            if (!same) {
                Map<Integer, Value> byLeaf = new HashMap<>();
                for (int a = 0; a < armPcs.size(); a++) {
                    Value v = ((Reached) results.get(a)).state().locals[slot];
                    for (Leaf l : arms.get(armPcs.get(a))) {
                        byLeaf.put(l.id()[0], v);
                    }
                }
                Value chosen = select(tree, byLeaf, f, pc);
                if (taintOf(chosen) != null && byLeaf.values().stream().allMatch(v -> taintOf(v) == null)) {
                    return null;
                }
                merged.locals[i] = chosen;
            }
        }
        for (int i = 0; i < merged.stack.size(); i++) {
            int slot = i;
            boolean same = results.stream().allMatch(r -> Value.same(((Reached) r).state().stack.get(slot), first.stack.get(slot)));
            if (!same) {
                return null;
            }
        }
        for (Result r : results) {
            merged.guards.addAll(((Reached) r).state().guards);
            merged.owes = merged.owes != null ? merged.owes : ((Reached) r).state().owes;
        }
        return merged;
    }

    /**
     * Where arms that did something meet: each value they differ in is read through a workflow
     * variable the arm sets to where its own value is (no value passes through JavaScript, and the
     * variable holds only a path).
     */
    private State phi(List<State> states, List<List<Map<String, Object>>> seqs, Frame f, int join, String site) {
        State merged = states.get(0).copy();
        BitSet live = live(f, join);
        List<Map<String, Object>> sets = new ArrayList<>();
        states.forEach(x -> sets.add(new LinkedHashMap<>()));
        for (int i = 0; i < merged.locals.length; i++) {
            if (!live.get(i)) {
                merged.locals[i] = null;
                continue;
            }
            int slot = i;
            if (states.stream().allMatch(x -> Value.same(x.locals[slot], states.get(0).locals[slot]))) {
                continue;
            }
            merged.locals[i] = phiValue(states.stream().map(x -> x.locals[slot]).toList(), seqs, sets, f, site);
        }
        for (int i = 0; i < merged.stack.size(); i++) {
            int slot = i;
            if (states.stream().allMatch(x -> Value.same(x.stack.get(slot), states.get(0).stack.get(slot)))) {
                continue;
            }
            merged.stack.set(i, phiValue(states.stream().map(x -> x.stack.get(slot)).toList(), seqs, sets, f, site));
        }
        for (String field : merged.fields.keySet()) {
            if (!states.stream().allMatch(x -> Value.same(x.fields.get(field), states.get(0).fields.get(field)))) {
                merged.fields.put(field, new Sym(new Expr.Tainted("a field the arms set differently", site), Object.class, true));
            }
        }
        for (int k = 0; k < states.size(); k++) {
            if (!sets.get(k).isEmpty()) {
                seqs.get(k).add(graph.setVariable(graph.alloc("set_paths"), sets.get(k), site));
            }
            merged.guards.addAll(states.get(k).guards);
            merged.owes = merged.owes != null ? merged.owes : states.get(k).owes;
            // a site the paths reached a different number of times: which call comes next there
            // depends on the path, which a glue task (counting calls by site) could not tell
            mergeSites(merged.sites, states.get(k).sites);
        }
        return merged;
    }

    private Value phiValue(List<Value> values, List<List<Map<String, Object>>> seqs, List<Map<String, Object>> sets,
            Frame f, String site) {
        java.lang.reflect.Type type = null;
        boolean nullable = false;
        for (Value v : values) {
            if (v == null || taintOf(v) != null) {
                return new Sym(new Expr.Tainted("a value the arms compute differently in Java", site), Object.class, true);
            }
            if (v instanceof Closure || v instanceof Uninit) {
                throw new Refused(site, "a lambda or an object under construction differs between the arms", null);
            }
            type = type == null ? typeOf(v) : common(type, typeOf(v));
            nullable |= !(v instanceof Concrete c && c.value() != null) && !(v instanceof Sym s && !s.nullable());
        }
        String var = "phi_" + (++phis);
        for (int k = 0; k < values.size(); k++) {
            sets.get(k).put(var, pathOf(values.get(k), seqs.get(k), site));
        }
        return new Sym(new Expr.Path("${workflow.variables." + var + "}"), type, nullable);
    }

    /** Where a value can be read: its path, or a task that holds it. */
    private String pathOf(Value v, List<Map<String, Object>> seq, String site) {
        if (v instanceof Sym s && s.expr() instanceof Expr.Path p) {
            return p.path();
        }
        outs.push(seq);
        try {
            Object placed = place(v, site, true); // carried as it is, still typed: placed later by its type
            String ref = graph.alloc("value");
            seq.add(graph.carry(ref, placed, site));
            return ref + ".output.result";
        } finally {
            outs.pop();
        }
    }

    // ------------------------------------------------------------------ loops and try blocks

    /**
     * A loop whose condition is known only at run time: Java runs it (in a glue task, where a value
     * it computes is needed); every local it sets is Java's from here on.
     */
    private int javaOnlyLoop(Frame f, State s, int pc) {
        int head = pc;
        for (int i = pc; i >= 0; i--) {
            if (f.flow.inLoop(i)) {
                head = i;
            } else if (f.code.get(i).getOpcode() >= 0) {
                break;
            }
        }
        int exit = f.flow.ipdom(pc);
        while (exit != Flow.EXIT && f.flow.inLoop(exit)) {
            exit = f.flow.ipdom(exit);
        }
        refuseCallsBetween(f, head, exit == Flow.EXIT ? f.code.size() : exit, "a loop");
        taintStores(f, s, head, exit == Flow.EXIT ? f.code.size() : exit, "computed in a loop");
        s.stack.clear();
        if (exit == Flow.EXIT) {
            throw refuse(f, pc, "a loop that the method never leaves", null);
        }
        return exit;
    }

    private int javaOnlyTry(Frame f, State s, int pc) {
        int end = pc;
        for (var tc : f.node.tryCatchBlocks) {
            int from = f.code.indexOf(tc.start);
            if (from <= pc && pc < f.code.indexOf(tc.end)) {
                end = Math.max(end, f.code.indexOf(tc.handler));
            }
        }
        int exit = f.flow.ipdom(pc);
        int stop = exit == Flow.EXIT ? f.code.size() : Math.max(exit, end);
        refuseCallsBetween(f, pc, stop, "a try block");
        taintStores(f, s, pc, stop, "computed in a try block");
        if (exit == Flow.EXIT) {
            throw refuse(f, pc, "a try block that ends the method", "compute its value in a helper method");
        }
        return exit;
    }

    private void taintStores(Frame f, State s, int from, int to, String why) {
        for (int i = from; i < to; i++) {
            AbstractInsnNode insn = f.code.get(i);
            int slot = insn instanceof VarInsnNode v && v.getOpcode() >= Opcodes.ISTORE && v.getOpcode() <= Opcodes.ASTORE ? v.var
                    : insn instanceof IincInsnNode inc ? inc.var : -1;
            if (slot >= 0) {
                s.locals[slot] = new Sym(new Expr.Tainted(why, f.site(i)), Object.class, true);
            }
            if (insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.PUTFIELD) {
                s.fields.put(fi.name, new Sym(new Expr.Tainted(why, f.site(i)), Object.class, true));
            }
        }
        taintChangedCollections(f, s, from, to, why);
    }

    /**
     * A list or map built here that Java alone may change between {@code from} and {@code to}: a
     * call there (add, put, a helper, a lambda) may change it with no store the region shows. Each
     * one the region may change is Java's from here on, as a local the region stores is; one it only
     * reads keeps the contents it has. One that a record or another collection holds, and the region
     * may change, is refused: the holder took its contents as they were, so it would differ from Java.
     */
    private void taintChangedCollections(Frame f, State s, int from, int to, String why) {
        Set<Fresh> reached = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Fresh> captured = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        String site = null;
        for (int i = from; i < to && i < f.code.size(); i++) {
            Value loaded = loaded(f.code.get(i), s);
            if (loaded != null && reachValue(loaded, reached) && site == null) {
                site = f.site(i);
            }
            if (loaded instanceof Closure cl) {
                cl.captured().forEach(v -> reachValue(v, captured)); // Java may call it here
            }
        }
        if (reached.isEmpty()) {
            return;
        }
        Changes changes = new Changes(f, s, from, to, reached);
        Set<Fresh> changed = changes.changed;
        changed.addAll(captured);
        int at = changes.firstChangeOf(fr -> fr.held);
        if (at < 0 && captured.stream().anyMatch(fr -> fr.held)) {
            at = from;
        }
        if (at >= 0) {
            throw refuse(f, at, "changes a list or map after putting it in a record or another collection",
                    "finish the list before you make the record");
        }
        Value java = new Sym(new Expr.Tainted(why, site), Object.class, true);
        for (int i = 0; i < s.locals.length; i++) {
            if (s.locals[i] instanceof Fresh fr && changed.contains(fr)) {
                s.locals[i] = java;
            }
        }
        s.fields.replaceAll((name, v) -> v instanceof Fresh fr && changed.contains(fr) ? java : v);
        s.stack.replaceAll(v -> v instanceof Fresh fr && changed.contains(fr) ? java : v);
    }

    /** The value an instruction loads from a local or a field of the workflow, as the region starts. */
    private static Value loaded(AbstractInsnNode insn, State s) {
        return insn instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD ? s.locals[v.var]
                : insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD ? s.fields.get(fi.name)
                : null;
    }

    /**
     * Calls on a java.util collection, iterator or map entry that leave it as it is. A view one returns
     * (an iterator, keySet, entrySet, subList) is a value the region does not show where it comes
     * from: a change made through it changes any collection.
     */
    private static final Set<String> READS_A_COLLECTION = Set.of("size", "isEmpty", "get", "getOrDefault", "contains",
            "containsKey", "containsValue", "containsAll", "indexOf", "lastIndexOf", "equals", "hashCode", "toString",
            "getFirst", "getLast", "peek", "peekFirst", "peekLast", "element", "firstKey", "lastKey", "stream", "toArray",
            "forEach", "iterator", "listIterator", "spliterator", "keySet", "values", "entrySet", "subList", "hasNext",
            "next", "hasPrevious", "previous", "nextIndex", "previousIndex", "getKey", "getValue");

    /** Methods of java.util.Collections that change the collection given first. */
    private static final Set<String> COLLECTIONS_CHANGE_FIRST = Set.of("sort", "shuffle", "reverse", "swap", "fill", "rotate",
            "addAll", "copy", "replaceAll");

    private final Map<MethodNode, org.objectweb.asm.tree.analysis.Frame<SourceValue>[]> sources = new IdentityHashMap<>();

    /**
     * Which collections a region of Java may change, from where each value it calls with comes from.
     * A call changes a collection when it is the receiver of a java.util call that is not a read,
     * the first argument of a java.util.Collections method that changes it, or any argument of
     * other code: a helper method, a constructor, or a lambda that captures it. A value whose source
     * the region does not show (the result of a call, an element of an array) may be any collection.
     */
    private final class Changes {
        private final Frame f;
        private final State s;
        private final int from;
        private final int to;
        private final org.objectweb.asm.tree.analysis.Frame<SourceValue>[] frames;
        /** The collections the region reaches that it may change. */
        final Set<Fresh> changed = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        /** Each call that may change one: where, and which (all that are reached, when it cannot tell). */
        private final List<Map.Entry<Integer, Set<Fresh>>> calls = new ArrayList<>();

        Changes(Frame f, State s, int from, int to, Set<Fresh> reached) {
            this.f = f;
            this.s = s;
            this.from = from;
            this.to = Math.min(to, f.code.size());
            this.frames = sources.computeIfAbsent(f.node, node -> {
                try {
                    return new Analyzer<>(new SourceInterpreter()).analyze(Type.getInternalName(f.owner), node);
                } catch (AnalyzerException e) {
                    return null;
                }
            });
            for (int i = from; i < this.to; i++) {
                AbstractInsnNode insn = f.code.get(i);
                if (!(insn instanceof MethodInsnNode || insn instanceof InvokeDynamicInsnNode)) {
                    continue;
                }
                Set<Fresh> here = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                if (frames == null) {
                    here.addAll(reached); // the code could not be followed: any call may change any of them
                } else if (frames[i] != null) {
                    for (SourceValue v : changedBy(insn, frames[i])) {
                        Origin o = origin(v, new java.util.HashSet<>());
                        if (o.unknown) {
                            here.addAll(reached);
                        } else {
                            o.collections.stream().filter(reached::contains).forEach(here::add);
                        }
                    }
                }
                if (!here.isEmpty()) {
                    calls.add(Map.entry(i, here));
                    changed.addAll(here);
                }
            }
        }

        /** The first call that may change a collection that {@code which} picks; -1 when none does. */
        int firstChangeOf(java.util.function.Predicate<Fresh> which) {
            for (var call : calls) {
                if (call.getValue().stream().anyMatch(which)) {
                    return call.getKey();
                }
            }
            return -1;
        }

        /** The values a call may change: its receiver, its arguments, or none. */
        private List<SourceValue> changedBy(AbstractInsnNode insn, org.objectweb.asm.tree.analysis.Frame<SourceValue> frame) {
            int top = frame.getStackSize();
            if (insn instanceof InvokeDynamicInsnNode indy) {
                if (indy.bsm.getOwner().equals("java/lang/invoke/StringConcatFactory")) {
                    return List.of(); // "text " + list reads it
                }
                int n = Type.getArgumentTypes(indy.desc).length;
                return deep(stack(frame, top - n, top)); // a lambda may change what it captures
            }
            MethodInsnNode mi = (MethodInsnNode) insn;
            int n = Type.getArgumentTypes(mi.desc).length;
            boolean isStatic = mi.getOpcode() == Opcodes.INVOKESTATIC;
            List<SourceValue> args = stack(frame, top - n, top);
            SourceValue receiver = isStatic ? null : frame.getStack(top - n - 1);
            Class<?> owner = loadOrNull(mi.owner);
            if (owner != null && !isStatic && !mi.name.equals("<init>")
                    && (java.util.Collection.class.isAssignableFrom(owner) || Map.class.isAssignableFrom(owner)
                            || java.util.Iterator.class.isAssignableFrom(owner) || Map.Entry.class.isAssignableFrom(owner))) {
                // the receiver alone: list.add(x) changes the list, not x
                return READS_A_COLLECTION.contains(mi.name) ? List.of() : List.of(receiver);
            }
            if (mi.owner.equals("java/util/Collections")) {
                return COLLECTIONS_CHANGE_FIRST.contains(mi.name) && n > 0 ? List.of(args.get(0)) : List.of();
            }
            if (mi.owner.startsWith("java/") && !mi.owner.startsWith("java/util/function/") || logs(mi.owner)
                    || owner != null && owner.isRecord()) {
                return List.of(); // the JDK reads what it is given (new ArrayList<>(list) copies it); a record holds it
            }
            List<SourceValue> all = new ArrayList<>(args);
            if (receiver != null) {
                all.add(receiver);
            }
            return deep(all); // other code may change anything it is given, and what that holds
        }

        private List<SourceValue> stack(org.objectweb.asm.tree.analysis.Frame<SourceValue> frame, int start, int end) {
            List<SourceValue> out = new ArrayList<>();
            for (int k = Math.max(0, start); k < end; k++) {
                out.add(frame.getStack(k));
            }
            return out;
        }

        /** Marks values as changed together with the collections they hold. */
        private List<SourceValue> deep(List<SourceValue> values) {
            List<SourceValue> out = new ArrayList<>(values.size());
            for (SourceValue v : values) {
                out.add(new DeepSource(v));
            }
            return out;
        }

        /** Where a value may come from: collections built here, or something the region does not show. */
        private Origin origin(SourceValue v, Set<AbstractInsnNode> seen) {
            Origin o = new Origin();
            boolean deep = v instanceof DeepSource;
            SourceValue value = deep ? ((DeepSource) v).value : v;
            for (AbstractInsnNode src : value.insns) {
                o.add(originOf(src, seen));
            }
            if (deep) {
                Set<Fresh> all = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                o.collections.forEach(fr -> reach(fr, all));
                o.collections.clear();
                o.collections.addAll(all);
            }
            return o;
        }

        private Origin originOf(AbstractInsnNode src, Set<AbstractInsnNode> seen) {
            Origin o = new Origin();
            if (!seen.add(src)) {
                return o; // a value carried around the loop: its other sources tell
            }
            int i = f.code.indexOf(src);
            var frame = frames[i];
            switch (src) {
                case VarInsnNode v when v.getOpcode() == Opcodes.ALOAD -> {
                    SourceValue local = frame.getLocal(v.var);
                    boolean before = local.insns.isEmpty();
                    for (AbstractInsnNode store : local.insns) {
                        int at = f.code.indexOf(store);
                        if (at >= from && at < to && store.getOpcode() == Opcodes.ASTORE) {
                            o.add(origin(frames[at].getStack(frames[at].getStackSize() - 1), seen));
                        } else {
                            before = true;
                        }
                    }
                    if (before) {
                        o.add(entry(s.locals[v.var]));
                    }
                }
                case VarInsnNode v -> {} // a primitive
                case FieldInsnNode fi when fi.getOpcode() == Opcodes.GETFIELD -> {
                    Value field = s.fields.get(fi.name);
                    o.add(field != null ? entry(field) : mayHold(typeOf(fi.desc)));
                }
                case FieldInsnNode fi -> o.add(mayHold(typeOf(fi.desc)));
                case TypeInsnNode t when t.getOpcode() == Opcodes.CHECKCAST ->
                    o.add(origin(frame.getStack(frame.getStackSize() - 1), seen));
                case TypeInsnNode t when t.getOpcode() == Opcodes.NEW -> {} // made here, by Java
                case MethodInsnNode mi -> o.add(mayHold(loadType(Type.getReturnType(mi.desc))));
                case InvokeDynamicInsnNode indy -> o.add(mayHold(loadType(Type.getReturnType(indy.desc))));
                default -> o.unknown = src.getOpcode() == Opcodes.AALOAD; // else a constant, arithmetic or null
            }
            return o;
        }

        /** What a local or field holds as the region starts. */
        private Origin entry(Value v) {
            Origin o = new Origin();
            if (v instanceof Fresh || v instanceof Closure) {
                reachValue(v, o.collections);
            } else if (v instanceof Concrete c && c.value() == instance && instance != null) {
                s.fields.values().forEach(field -> reachValue(field, o.collections)); // the workflow: what its fields hold
            } else if (v instanceof Sym sym && (sym.expr() instanceof Expr.Obj || sym.expr() instanceof Expr.Arr)) {
                reachValue(v, o.collections); // a record or list of values made here: what it holds
            } else if (v instanceof Sym sym && Expr.taint(sym.expr()) != null) {
                // Java's object: it may be one built here, by another name
                java.lang.reflect.Type t = typeOf(v);
                o.unknown = !(t instanceof Class<?> c) || mayHold(c).unknown;
            }
            // a value the server reads, a constant, or a value Java made: no collection built here
            return o;
        }

        /** A value of this type may be, or hold, a collection built here. */
        private Origin mayHold(Class<?> type) {
            Origin o = new Origin();
            o.unknown = !(type.isPrimitive() || type == String.class || Number.class.isAssignableFrom(type)
                    || type == Boolean.class || type == Character.class || type.isEnum() || type == void.class);
            return o;
        }
    }

    /** A value given to code that may change it and anything it holds. */
    private static final class DeepSource extends SourceValue {
        final SourceValue value;

        DeepSource(SourceValue value) {
            super(value.size, value.insns);
            this.value = value;
        }
    }

    private static final class Origin {
        final Set<Fresh> collections = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        boolean unknown;

        void add(Origin other) {
            collections.addAll(other.collections);
            unknown |= other.unknown;
        }
    }

    /** Adds the collections built here that a value is or holds; true when it added one. */
    private boolean reachValue(Value v, Set<Fresh> reached) {
        return switch (v) {
            case Fresh fr -> reach(fr, reached);
            case Sym sym -> reachExpr(sym.expr(), reached);
            case Closure cl -> {
                boolean added = false;
                for (Value c : cl.captured()) {
                    added |= reachValue(c, reached);
                }
                yield added;
            }
            case null, default -> false;
        };
    }

    /** Adds a collection and the collections it holds; true when it was not reached before. */
    private boolean reach(Fresh fr, Set<Fresh> reached) {
        if (!reached.add(fr)) {
            return false;
        }
        fr.items.forEach(v -> reachValue(v, reached));
        fr.entries.values().forEach(v -> reachValue(v, reached));
        return true;
    }

    /** The collections a record or list of values made here holds: those it was given. */
    private boolean reachExpr(Expr e, Set<Fresh> reached) {
        boolean added = false;
        for (Fresh fr : holders.getOrDefault(e, Set.of())) {
            added |= reach(fr, reached);
        }
        if (e instanceof Expr.Obj o) {
            for (Expr part : o.fields().values()) {
                added |= reachExpr(part, reached);
            }
        } else if (e instanceof Expr.Arr arr) {
            for (Expr part : arr.items()) {
                added |= reachExpr(part, reached);
            }
        }
        return added;
    }

    /** For each record made here (its expression), the lists and maps it holds. */
    private final Map<Expr, Set<Fresh>> holders = new IdentityHashMap<>();

    /** Calls the server makes cannot sit in code only Java runs. */
    private void refuseCallsBetween(Frame f, int from, int to, String what) {
        for (int i = from; i < to && i < f.code.size(); i++) {
            if (f.code.get(i) instanceof MethodInsnNode mi && durableOwner(mi.owner)) {
                throw refuse(f, i, what + " that calls a task or the server is not compiled yet",
                        "keep this workflow native");
            }
        }
    }

    private boolean durableOwner(String owner) {
        if (owner.equals(CONDUCTOR)) {
            return true;
        }
        if (owner.startsWith("java/") || owner.startsWith("javax/") || owner.startsWith("jdk/")) {
            return false;
        }
        try {
            Class<?> c = Class.forName(owner.replace('/', '.'), false, spec.type.getClassLoader());
            return TaskStubs.isTaskType(c) || c.getName().startsWith(SDK_PACKAGE) && !c.getName().contains(".internal.");
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ liveness

    /** The locals some path from {@code pc} reads before writing. */
    private BitSet live(Frame f, int pc) {
        if (pc == Flow.EXIT) {
            return new BitSet();
        }
        BitSet[] in = liveness.computeIfAbsent(f.flow, fl -> computeLiveness(f));
        return in[pc];
    }

    private static BitSet[] computeLiveness(Frame f) {
        int n = f.code.size();
        BitSet[] in = new BitSet[n];
        for (int i = 0; i < n; i++) {
            in[i] = new BitSet();
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int i = n - 1; i >= 0; i--) {
                BitSet live = new BitSet();
                for (int s : f.flow.succ(i)) {
                    if (s != Flow.EXIT) {
                        live.or(in[s]);
                    }
                }
                // a handler reads what its try block's locals hold
                AbstractInsnNode insn = f.code.get(i);
                if (insn instanceof VarInsnNode v) {
                    if (v.getOpcode() >= Opcodes.ISTORE && v.getOpcode() <= Opcodes.ASTORE) {
                        live.clear(v.var);
                    } else if (v.getOpcode() >= Opcodes.ILOAD && v.getOpcode() <= Opcodes.ALOAD) {
                        live.set(v.var);
                    }
                } else if (insn instanceof IincInsnNode inc) {
                    live.set(inc.var);
                }
                if (!live.equals(in[i])) {
                    in[i] = live;
                    changed = true;
                }
            }
        }
        return in;
    }

    // ------------------------------------------------------------------ guards

    /**
     * Emits the null checks this path owes before its next step: Java would have thrown already,
     * so a value that is null sends the run to a glue task that throws Java's own exception.
     */
    private void flushGuards(Frame f, State s, int pc) {
        if (s.guards.isEmpty()) {
            return;
        }
        String site = f.site(pc);
        JsNode.Script script = new JsNode.Script();
        StringBuilder body = new StringBuilder();
        for (JsNode g : s.guards) {
            body.append(script.js(g)).append("; ");
        }
        body.append("return 'ok';");
        s.guards.clear();
        Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
        cases.put("fail", failArm(f, s, pc));
        out().add(graph.decision(graph.alloc("check_null"), JsNode.program(body.toString()), script.bindings, cases,
                new ArrayList<>(), site));
    }

    /** A check the path owed, made by a step already emitted on it. */
    private static void discharge(State s, JsNode check) {
        if (s != null) {
            s.guards.remove(check);
        }
    }

    /** What runs where Java would throw: a glue task reproduces the exception, and the workflow fails with it. */
    private List<Map<String, Object>> failArm(Frame f, State s, int pc) {
        List<Map<String, Object>> arm = new ArrayList<>();
        String site = f.site(pc);
        GluePoint g = newGlue("glue_throw");
        g.mayThrow = true;
        arm.add(glueEntry(g, site));
        arm.add(graph.failed(graph.alloc("throw"), "${" + g.ref + ".output.error}", site));
        return arm;
    }

    /** Java that may throw, computed here: owed by the path until a glue task runs it. */
    private void owe(State s, String what) {
        State t = s != null ? s : current;
        if (t != null && t.owes == null) {
            t.owes = what;
        }
    }

    private Value owed(State s, Value v, String site) {
        owe(s, (v instanceof Sym sym && sym.expr() instanceof Expr.Tainted t ? t.why() : "Java") + " at " + site);
        return v;
    }

    /** A value that cannot change after the host starts: read once, when compiling. */
    private static boolean unchanging(Object v, int depth) {
        if (v == null || v instanceof String || v instanceof Boolean || v instanceof Character || v instanceof Enum<?>
                || v instanceof Class<?> || v instanceof java.util.regex.Pattern || v instanceof java.math.BigInteger
                || v instanceof java.math.BigDecimal || v instanceof Number && v.getClass().getName().startsWith("java.lang.")) {
            return true;
        }
        String name = v.getClass().getName();
        if (name.startsWith("java.time.") || TaskStubs.isStubClass(name) || name.startsWith(SDK_PACKAGE) || name.contains("$$Lambda")) {
            return true; // immutable values, task stubs, the SDK's own objects, functions
        }
        if (depth > 3) {
            return false;
        }
        if (name.startsWith("java.util.ImmutableCollections$")) {
            Iterable<?> items = v instanceof Map<?, ?> m ? m.entrySet().stream().flatMap(e -> java.util.stream.Stream.of(e.getKey(),
                    e.getValue())).toList() : (Iterable<?>) v;
            for (Object x : items) {
                if (!unchanging(x, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        if (v.getClass().isRecord()) {
            for (RecordComponent rc : v.getClass().getRecordComponents()) {
                try {
                    rc.getAccessor().setAccessible(true);
                    if (!unchanging(rc.getAccessor().invoke(v), depth + 1)) {
                        return false;
                    }
                } catch (ReflectiveOperationException | RuntimeException e) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /** Logging, which never throws: it runs whenever a glue task runs the code, and owes nothing. */
    private static boolean logs(String owner) {
        return owner.equals("java/io/PrintStream") || owner.startsWith("org/slf4j/") || owner.equals("java/util/logging/Logger")
                || owner.equals("java/lang/System$Logger") || owner.startsWith("org/apache/logging/log4j/");
    }

    private void guardNotNull(State s, Value v) {
        if (v instanceof Sym sym && sym.nullable() && taintOf(v) == null) {
            s.guards.add(new JsNode.Call("nn", List.of(jsOf(v))));
        }
    }

    // ------------------------------------------------------------------ glue

    private GluePoint newGlue(String base) {
        GluePoint g = new GluePoint(graph.alloc(base));
        gluePoints.put(g.ref, g);
        return g;
    }

    private Map<String, Object> glueEntry(GluePoint g, String site) {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("at", g.ref);
        in.put("workflowId", "${workflow.workflowId}");
        in.put("input", "${workflow.input}");
        Map<String, Object> outputs = new LinkedHashMap<>();
        for (String ref : callRefs) {
            outputs.put(ref, "${" + ref + ".output}");
        }
        in.put("outputs", outputs);
        return graph.glue(g.ref, glueType, in, site);
    }

    /**
     * A task whose name the code computes: a DYNAMIC task, which runs the task the name says. It
     * retries as a task with no definition of its own would.
     */
    @SuppressWarnings("unchecked")
    private static void dynamicTask(Map<String, Object> entry, Object name) {
        entry.put("name", "dynamic_task");
        entry.put("type", "DYNAMIC");
        entry.put("dynamicTaskNameParam", "taskToRun");
        entry.put("retryCount", 3);
        ((Map<String, Object>) entry.get("inputParameters")).put("taskToRun", name);
    }

    /** A call whose input only Java computes: a glue task runs the code up to it and hands it the input. */
    private Value glueCall(Frame f, State s, int pc, Command cmd) {
        String site = f.site(pc);
        GluePoint g = newGlue("glue_" + f.flow.line(pc));
        String key = siteKey(s, f.callSite(pc), false);
        flushGuards(f, s, pc);
        s.owes = null; // the glue ran it
        out().add(glueEntry(g, site));
        boolean dynamic = Markers.PATTERN.matcher(cmd.name).find();
        String ref = graph.alloc(dynamic ? "dynamic_task" : cmd.ref());
        g.frontiers.put(key, ref);
        Map<String, Object> entry = graph.task(cmd, ref, site);
        Map<String, Object> input = new LinkedHashMap<>();
        for (String k : cmd.input.keySet()) {
            input.put(k, "${" + g.ref + ".output.input" + new Expr.Path("").field(k).path() + "}");
        }
        entry.put("inputParameters", input);
        if (dynamic) {
            dynamicTask(entry, "${" + g.ref + ".output.name}");
        }
        Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
        cases.put(ref, new ArrayList<>());
        cases.put("throw", List.of(graph.failed(graph.alloc("throw"), "${" + g.ref + ".output.error}", site)));
        g.mayThrow = true;
        out().add(graph.byValue(graph.alloc("glue_path"), "${" + g.ref + ".output.path}", cases, site));
        return recordCall(s, cmd, ref, key, entry);
    }

    /** A return or throw whose value only Java computes: a glue task runs the code to the end. */
    private void glueToEnd(Frame f, State s, int pc, NeedsJava why) {
        String site = f.site(pc);
        GluePoint g = newGlue("glue_" + f.flow.line(pc));
        g.mayReturn = true;
        g.mayThrow = true;
        flushGuards(f, s, pc);
        s.owes = null;
        out().add(glueEntry(g, site));
        Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
        cases.put("return", List.of(graph.completed(graph.alloc("return"), "${" + g.ref + ".output.output}", site)));
        cases.put("throw", List.of(graph.failed(graph.alloc("throw"), "${" + g.ref + ".output.error}", site)));
        out().add(graph.byValue(graph.alloc("glue_path"), "${" + g.ref + ".output.path}", cases, site));
        notes.add(site + ": " + why.why + "; a glue task computes it");
    }

    /**
     * A decision only Java can make: a glue task runs the code until its next call, return or
     * throw, and a SWITCH on where it stopped takes the matching arm. Each arm starts with that
     * call, its input as Java computed it.
     */
    private Decided glueDecision(Frame f, State s, int pc, Expr.Tainted why) {
        String site = f.site(pc);
        GluePoint g = newGlue("glue_" + f.flow.line(pc));
        flushGuards(f, s, pc);
        s.owes = null;
        g.mayThrow = true;
        out().add(glueEntry(g, site));
        List<Frontier> frontiers = new ArrayList<>();
        int[] paths = {0};
        frontiers(f, s.copy(), pc, frontiers, paths);
        // one arm per call site: paths that reach the same call share it
        Map<String, List<Frontier>> byKey = new LinkedHashMap<>();
        for (Frontier fr : frontiers) {
            byKey.computeIfAbsent(fr.key, k -> new ArrayList<>()).add(fr);
        }
        for (List<Frontier> same : byKey.values()) {
            // a running frame tells a call by its line and the method it invokes: two calls of one
            // method on one line, which Java chooses between, are one to it
            if (same.get(0).cmd != null && same.stream().anyMatch(x -> x.pc != same.get(0).pc)) {
                throw refuse(f, same.get(0).pc, "two calls of " + same.get(0).cmd.name + " on one line, which Java chooses between",
                        "put each call on a line of its own");
            }
        }
        Set<Integer> stops = new LinkedHashSet<>();
        for (Frontier fr : frontiers) {
            if (fr.cmd != null) {
                stops.add(fr.pc);
            }
        }
        int join = f.flow.join(stops.isEmpty() ? List.of(Flow.EXIT) : stops);
        Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
        List<State> reachedStates = new ArrayList<>();
        List<List<Map<String, Object>>> reachedSeqs = new ArrayList<>();
        armDepth++;
        try {
            for (Map.Entry<String, List<Frontier>> e : byKey.entrySet()) {
                Frontier fr = e.getValue().get(0);
                if (fr.cmd == null) {
                    if (fr.key.equals("return")) {
                        g.mayReturn = true;
                        cases.put("return", List.of(graph.completed(graph.alloc("return"), "${" + g.ref + ".output.output}", site)));
                    } else {
                        g.mayThrow = true;
                        cases.put("throw", List.of(graph.failed(graph.alloc("throw"), "${" + g.ref + ".output.error}", site)));
                    }
                    continue;
                }
                State st = fr.state;
                for (Frontier other : e.getValue()) {
                    st = mergeTainted(st, other.state, site);
                }
                // the glue ran the Java of the way here: what it dereferenced or may have thrown
                // on, it checked on the path Java took
                st.guards.clear();
                st.owes = null;
                String ref = graph.alloc(fr.cmd.ref());
                g.frontiers.put(fr.key, ref);
                List<Map<String, Object>> seq = new ArrayList<>();
                outs.push(seq);
                Result r;
                try {
                    Map<String, Object> entry = graph.task(fr.cmd, ref, f.site(fr.pc));
                    Map<String, Object> input = new LinkedHashMap<>();
                    for (String k : fr.cmd.input.keySet()) {
                        input.put(k, "${" + g.ref + ".output.input" + new Expr.Path("").field(k).path() + "}");
                    }
                    entry.put("inputParameters", input);
                    if (Markers.PATTERN.matcher(fr.cmd.name).find()) {
                        dynamicTask(entry, "${" + g.ref + ".output.name}");
                    }
                    Value result = recordCall(st, fr.cmd, ref, fr.key, entry);
                    if (fr.pushesResult) {
                        st.push(result);
                    }
                    r = run(f, st, fr.next, join);
                } finally {
                    outs.pop();
                }
                cases.put(ref, seq);
                if (r instanceof Reached reached) {
                    reachedStates.add(reached.state());
                    reachedSeqs.add(seq);
                }
            }
        } finally {
            armDepth--;
        }
        if (!cases.containsKey("throw")) {
            g.mayThrow = true;
            cases.put("throw", List.of(graph.failed(graph.alloc("throw"), "${" + g.ref + ".output.error}", site)));
        }
        State after = reachedStates.isEmpty() ? null : reachedStates.size() == 1
                ? reachedStates.get(0)
                : phi(reachedStates, reachedSeqs, f, join, site);
        out().add(graph.byValue(graph.alloc("glue_path"), "${" + g.ref + ".output.path}", cases, site));
        notes.add(site + ": " + why.why() + "; a glue task decides it");
        return after == null ? null : new Decided(join, after);
    }

    /** Where a glue run can stop: a call (with the state just before it), a return, or a throw. */
    private static final class Frontier {
        String key;
        int pc;
        int next;
        Command cmd;
        boolean pushesResult;
        State state;
    }

    /** Follows every path from {@code pc}, as Java would run it, to the first call, return or throw. */
    private void frontiers(Frame f, State s, int pc, List<Frontier> out, int[] paths) {
        if (++paths[0] > PATH_BUDGET) {
            throw refuse(f, pc, "the code Java decides here has too many ways through it", null);
        }
        while (true) {
            if (++steps > STEP_BUDGET) {
                throw refuse(f, pc, "the code runs too long to be read", null);
            }
            AbstractInsnNode insn = f.code.get(pc);
            int op = insn.getOpcode();
            if (op < 0) {
                pc++;
                continue;
            }
            if (f.flow.guarded(pc)) {
                pc = javaOnlyTry(f, s, pc);
                continue;
            }
            if (isDecision(insn)) {
                Cond c = condition(f, s.copy(), insn);
                if (c.taken >= 0) {
                    popOperands(s, insn);
                    pc = c.taken;
                    continue;
                }
                if (f.flow.inLoop(pc)) {
                    pc = javaOnlyLoop(f, s, pc);
                    continue;
                }
                popOperands(s, insn);
                for (int t : f.flow.succ(pc)) {
                    frontiers(f, s.copy(), t, out, paths);
                }
                return;
            }
            if (op == Opcodes.GOTO) {
                pc = f.code.indexOf(((JumpInsnNode) insn).label);
                continue;
            }
            if (op >= Opcodes.IRETURN && op <= Opcodes.RETURN || op == Opcodes.ATHROW) {
                Frontier fr = new Frontier();
                fr.key = op == Opcodes.ATHROW ? "throw" : "return";
                out.add(fr);
                return;
            }
            // a call stops the run: the glue run hands over its input
            Command cmd = callAt(f, s, pc, insn);
            if (cmd == null) {
                pc++;
                continue;
            }
            {
                Frontier fr = new Frontier();
                fr.cmd = cmd;
                fr.pc = pc;
                fr.next = pc + 1;
                fr.pushesResult = insn instanceof MethodInsnNode mi && Type.getReturnType(mi.desc) != Type.VOID_TYPE;
                fr.key = siteKey(s, f.callSite(pc), true);
                fr.state = s;
                out.add(fr);
                return;
            }
        }
    }

    /**
     * The call an instruction makes, or null when it makes none: what a glue run would stop at.
     * When it makes a call, the call's arguments are popped; when it makes none, the instruction
     * has been read into {@code s}.
     */
    private Command callAt(Frame f, State s, int pc, AbstractInsnNode insn) {
        Command[] captured = {null};
        capturedIn = null;
        State probe = s.copy();
        java.util.function.Consumer<Command> before = capture;
        capture = cmd -> captured[0] = cmd;
        frame = f;
        framePc = pc;
        frameState = probe;
        try {
            step(f, probe, pc, insn, false);
        } catch (CaptureStop stop) {
            // the call it makes
        } catch (NeedsJava nj) {
            if (insn instanceof MethodInsnNode mi && Type.getReturnType(mi.desc) != Type.VOID_TYPE) {
                popArgs(probe, insn);
                probe.push(new Sym(new Expr.Tainted(nj.why, nj.site), Object.class, true));
            } else if (insn instanceof MethodInsnNode) {
                popArgs(probe, insn);
            }
        } finally {
            capture = before;
        }
        if (captured[0] != null && capturedIn != f) {
            // the call is inside a lambda this instruction runs: a glue task's arm starts at the
            // call, and the rest of the lambda's code would not run after it
            throw new Refused(f.site(pc), "a call inside a lambda, right after a decision only Java makes",
                    "call the task in the workflow's own code, or decide with a task's result");
        }
        if (captured[0] == null) {
            s.stack.clear();
            s.stack.addAll(probe.stack);
            System.arraycopy(probe.locals, 0, s.locals, 0, s.locals.length);
            s.fields.clear();
            s.fields.putAll(probe.fields);
            s.guards.addAll(probe.guards);
            s.owes = s.owes != null ? s.owes : probe.owes;
            return null;
        }
        popArgs(s, insn);
        return captured[0];
    }

    private static void popArgs(State s, AbstractInsnNode insn) {
        if (insn instanceof MethodInsnNode mi) {
            int n = Type.getArgumentTypes(mi.desc).length + (mi.getOpcode() == Opcodes.INVOKESTATIC ? 0 : 1);
            for (int i = 0; i < n && !s.stack.isEmpty(); i++) {
                s.pop();
            }
        }
    }

    private State mergeTainted(State a, State b, String site) {
        if (a == b) {
            return a;
        }
        State m = a.copy();
        for (int i = 0; i < m.locals.length; i++) {
            if (!Value.same(a.locals[i], b.locals[i])) {
                m.locals[i] = new Sym(new Expr.Tainted("computed by Java on more than one path", site), Object.class, true);
            }
        }
        mergeSites(m.sites, b.sites);
        return m;
    }

    // ------------------------------------------------------------------ calls

    /** The site key of the next call made at {@code site} on this path: {@code site#n}. */
    /**
     * Where paths meet, how often each site was called: a site the paths reached a different
     * number of times (one of them not at all) is marked -1, for which call comes next there
     * depends on the path, which a glue task (counting calls by site) could not tell.
     */
    private static void mergeSites(Map<String, Integer> into, Map<String, Integer> other) {
        Set<String> keys = new LinkedHashSet<>(into.keySet());
        keys.addAll(other.keySet());
        for (String k : keys) {
            int a = into.getOrDefault(k, 0);
            int b = other.getOrDefault(k, 0);
            into.put(k, a == b ? a : -1);
        }
    }

    private static String siteKey(State s, String site, boolean peek) {
        if (s.sites.getOrDefault(site, 0) < 0) {
            throw new Refused(site.replaceAll("/[^/]*$", ""), "a call made a different number of times on the paths that lead here",
                    "call it the same number of times on each path, or from a line of its own");
        }
        int n = s.sites.getOrDefault(site, 0) + 1;
        if (!peek) {
            s.sites.put(site, n);
        }
        return site + "#" + n;
    }

    /** A call: its task, emitted now, and its result, read at run time. */
    Value emitCall(Command cmd) {
        if (capture != null) {
            capturedIn = frame;
            capture.accept(cmd);
            throw new CaptureStop();
        }
        Frame f = frame;
        State s = frameState;
        int pc = framePc;
        String site = f.site(pc);
        if (cmd.until != null) {
            throw refuse(f, pc, "awaitUnless is not compiled yet", null);
        }
        if (cmd.optional || cmd.timeoutIsEmpty || cmd.emptyIsEmpty) {
            throw refuse(f, pc, "a " + cmd.kind + " call whose result is Optional is not compiled yet", null);
        }
        boolean dynamic = Markers.PATTERN.matcher(cmd.name).find();
        String ref = graph.alloc(dynamic ? (cmd.explicitRef != null && !Markers.PATTERN.matcher(cmd.explicitRef).find()
                ? cmd.explicitRef : "dynamic_task") : cmd.ref());
        Map<String, Object> entry = graph.task(cmd, ref, site);
        Object input;
        try {
            if (s.owes != null) {
                throw new NeedsJava("Java may throw before it: " + s.owes, site);
            }
            if (dynamic) {
                dynamicTask(entry, substitute(cmd.name, site));
            }
            input = substitute(entry.get("inputParameters"), site);
        } catch (NeedsJava nj) {
            graph.release(ref);
            notes.add(site + ": " + nj.why + "; a glue task computes the call's input");
            return glueCall(f, s, pc, cmd);
        }
        flushGuards(f, s, pc);
        entry.put("inputParameters", input);
        return recordCall(s, cmd, ref, siteKey(s, f.callSite(pc), false), entry);
    }

    private Value recordCall(State s, Command cmd, String ref, String key, Map<String, Object> entry) {
        out().add(entry);
        callRefs.add(ref);
        if (!Markers.PATTERN.matcher(cmd.ref()).find()) {
            nativeBases.put(ref, cmd.ref());
        }
        siteRefs.computeIfAbsent(key, k -> new ArrayList<>()).add(ref);
        if (!cmd.blocking()) {
            return new Concrete(null);
        }
        if (needsCheck(cmd)) {
            // decoded as the code would decode it: a value Java's decoder refuses fails the run here
            String check = graph.alloc("check_" + ref);
            checks.put(check, cmd);
            Map<String, Object> in = new LinkedHashMap<>();
            in.put("check", check);
            in.put("value", "${" + ref + ".output}");
            out().add(graph.glue(check, glueType, in, entry.get("metadata") instanceof Map<?, ?> m ? (String) m.get("site") : null));
            return new Sym(new Expr.Path(check).field("output").field("value"), cmd.resultType, true);
        }
        return resultOf(cmd, ref);
    }

    /** What a call's result is, read where the server keeps it, as the SDK decodes it. */
    private Value resultOf(Command cmd, String ref) {
        java.lang.reflect.Type type = cmd.resultType;
        Class<?> raw = rawOf(type);
        if (raw == void.class || raw == Void.class) {
            return new Concrete(null);
        }
        Expr.Path base = new Expr.Path(ref).field("output");
        if (cmd.httpBody) {
            return new Sym(base.field("response").field("body"), type, true);
        }
        if (cmd.outputKey != null) {
            return new Sym(base.field(cmd.outputKey), type, !raw.isPrimitive());
        }
        if (Json.isWrapped(type)) {
            return new Sym(base.field("result"), type, !raw.isPrimitive());
        }
        if (raw == Object.class) {
            return new Sym(new Expr.Tainted("a result of type Object, which Java reads as the output or its result", null),
                    type, true);
        }
        return new Sym(base, type, false);
    }

    // ------------------------------------------------------------------ placing values

    /** A value as a task's input holds it. */
    Object place(Value v, String site) {
        return place(v, site, false);
    }

    /**
     * A value as a task's input holds it. A double the server holds may have lost its form (3.0
     * comes back from JavaScript as 3, an int widened to a double is still 5): only where its
     * type is declared a double ({@code numberSlot}) is it read as Java's, elsewhere Java places it.
     */
    Object place(Value v, String site, boolean numberSlot) {
        return switch (v) {
            case Concrete c -> Entries.escape(Json.plain(c.value()));
            case Sym s -> {
                Expr.Tainted t = Expr.taint(s.expr());
                if (t != null) {
                    throw new NeedsJava(t.why(), t.site() != null ? t.site() : site);
                }
                if (!numberSlot && floating(rawOf(s.type()))) {
                    throw new NeedsJava("passes a " + rawOf(s.type()).getSimpleName() + " where its type is not declared, which"
                            + " only Java writes in its own form (3.0, not 3)", site);
                }
                yield Expr.server(materialize(s.expr(), s.type(), site));
            }
            case Fresh fr -> {
                if (fr.map) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    fr.entries.forEach((k, x) -> m.put(String.valueOf(k), place(x, site)));
                    yield m;
                }
                List<Object> l = new ArrayList<>();
                fr.items.forEach(x -> l.add(place(x, site)));
                yield l;
            }
            default -> throw new Refused(site, "a lambda or an unfinished object cannot be passed to the server", null);
        };
    }

    /** JavaScript parts of a value become INLINE tasks; what is left is placeable. */
    private Expr materialize(Expr e, java.lang.reflect.Type type, String site) {
        return switch (e) {
            case Expr.Js js -> inline(js.node(), site);
            case Expr.Tmpl t -> {
                List<Object> parts = new ArrayList<>();
                for (Object p : t.parts()) {
                    parts.add(p instanceof Expr x ? materialize(x, String.class, site) : p);
                }
                yield new Expr.Tmpl(parts);
            }
            case Expr.Obj o -> {
                LinkedHashMap<String, Expr> fields = new LinkedHashMap<>();
                o.fields().forEach((k, x) -> fields.put(k, materialize(x, Object.class, site)));
                yield new Expr.Obj(fields);
            }
            case Expr.Arr a -> new Expr.Arr(a.items().stream().map(x -> materialize(x, Object.class, site)).toList());
            default -> e;
        };
    }

    /** An INLINE task that computes a JavaScript value: guarded first where Java could throw. */
    private Expr inline(JsNode node, String site) {
        JsNode.Script script = new JsNode.Script();
        String js = script.js(node);
        if (canFail(node)) {
            Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
            cases.put("fail", failArm(frame, frameState, framePc));
            out().add(graph.decision(graph.alloc("check_value"), JsNode.program("var v = " + js + "; return 'ok';"),
                    script.bindings, cases, new ArrayList<>(), site));
            // the path owed this check since Java computed the value: it is made here, not again later
            discharge(frameState, node);
            discharge(current, node);
        }
        String ref = graph.alloc("compute");
        out().add(graph.inline(ref, JsNode.prelude(js) + "\n(" + js + ");", script.bindings, site));
        return new Expr.Path(ref + ".output.result");
    }

    /**
     * Replaces the markers the SDK's builders carried for run-time values: a whole marker by the
     * value, a marker inside text by the value rendered into it (only for types whose text the
     * server writes as Java does).
     */
    Object substitute(Object v, String site) {
        if (v instanceof String s) {
            Matcher m = Markers.PATTERN.matcher(s);
            if (!m.find()) {
                return s;
            }
            if (m.start() == 0 && m.end() == s.length()) {
                return place(markers.value(m.group()), site, numberSlots.contains(m.group()));
            }
            List<Object> parts = new ArrayList<>();
            int at = 0;
            m.reset();
            while (m.find()) {
                if (m.start() > at) {
                    parts.add(unescape(s.substring(at, m.start())));
                }
                Value x = markers.value(m.group());
                parts.add(textOf(x, site));
                at = m.end();
            }
            if (at < s.length()) {
                parts.add(unescape(s.substring(at)));
            }
            return Expr.server(materialize(new Expr.Tmpl(parts), String.class, site));
        }
        if (v instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (Markers.PATTERN.matcher(key).find()) {
                    throw new Refused(site, "a map key known only at run time", "use a constant key");
                }
                out.put(key, substitute(e.getValue(), site));
            }
            return out;
        }
        if (v instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            list.forEach(x -> out.add(substitute(x, site)));
            return out;
        }
        return v;
    }

    /** Text the SDK already escaped ($${): back to plain, since the template escapes it again. */
    private static String unescape(String s) {
        return s.replace("$${", "${");
    }

    /** A value inside text: the server writes it with toString, so only where that is Java's text. */
    private Object textOf(Value v, String site) {
        if (v instanceof Concrete c) {
            return String.valueOf(c.value());
        }
        if (v instanceof Sym s) {
            Expr.Tainted t = Expr.taint(s.expr());
            if (t != null) {
                throw new NeedsJava(t.why(), site);
            }
            if (!templateSafe(s)) {
                throw new NeedsJava("writes a " + rawOf(s.type()).getSimpleName() + " into text, which only Java writes"
                        + " as Java does", site);
            }
            return s.expr() instanceof Expr.Js ? materialize(s.expr(), s.type(), site) : s.expr();
        }
        throw new NeedsJava("writes an object into text", site);
    }

    /** Markers of values passed where the worker declares a double: its decoder gives the value its form. */
    private final Set<String> numberSlots = new java.util.HashSet<>();

    private String numberMarker(Sym sym, Class<?> param) {
        String marker = markers.of(sym);
        if (floating(param)) {
            numberSlots.add(marker);
        }
        return marker;
    }

    static boolean floating(Class<?> c) {
        return c == double.class || c == Double.class || c == float.class || c == Float.class || c == Number.class;
    }

    /** Whether the server's toString of the value's JSON is Java's text for it. */
    boolean templateSafe(Sym s) {
        Class<?> raw = rawOf(s.type());
        if (s.expr() instanceof Expr.Js) {
            // an INLINE's number comes back as an integer when it is whole: only ints, strings and booleans
            return raw == int.class || raw == Integer.class || raw == String.class || raw == boolean.class
                    || raw == Boolean.class || raw == short.class || raw == byte.class;
        }
        if (raw == String.class || raw == boolean.class || raw == Boolean.class || raw == int.class || raw == Integer.class
                || raw == long.class || raw == Long.class || raw == short.class || raw == Short.class
                || raw == byte.class || raw == Byte.class || raw == char.class || raw == Character.class) {
            return true;
        }
        if (raw.isEnum()) {
            return plainEnum(raw);
        }
        if ((List.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw)) && s.type() instanceof ParameterizedType pt) {
            for (java.lang.reflect.Type arg : pt.getActualTypeArguments()) {
                if (!templateSafe(new Sym(s.expr(), arg, true))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ the SDK's callbacks

    /**
     * A switchOn whose value is known at run time: a SWITCH with every case, its arms compiled from
     * their lambdas; returns the value the case produced (a marker for the SDK to hand back).
     */
    Object switchOn(String name, Object value, Map<String, Supplier<?>> cases, Supplier<?> otherwise) {
        Frame f = frame;
        State s = frameState;
        int pc = framePc;
        String site = f.site(pc);
        Value v = markers.valueOf(value);
        if (v instanceof Concrete c) {
            String key = String.valueOf(Json.plain(c.value()));
            Supplier<?> body = cases.containsKey(key) ? cases.get(key) : otherwise;
            if (body == null) {
                out().add(graph.failed(graph.alloc("throw"), Entries.escape("switch " + name + " has no case for " + key), site));
                throw new EndedHere();
            }
            return body.get();
        }
        if (v instanceof Sym sym) {
            Class<?> raw = rawOf(sym.type());
            if (raw == double.class || raw == Double.class || raw == float.class || raw == Float.class || taintOf(v) != null
                    || !scalar(v) && !raw.isEnum()) {
                throw new NeedsJava("switches on a value whose key only Java writes", site);
            }
        }
        flushGuards(f, s, pc);
        String ref = graph.alloc(name);
        JsNode.Script script = new JsNode.Script();
        Class<?> keyType = v instanceof Sym ks ? rawOf(ks.type()) : Object.class;
        JsNode keyNode = keyType == char.class || keyType == Character.class ? new JsNode.Call("cstr", List.of(jsOf(v))) : jsOf(v);
        String body = "return J.key(" + script.js(keyNode) + ");";
        Map<String, List<Map<String, Object>>> arms = new LinkedHashMap<>();
        List<Object> results = new ArrayList<>();
        List<List<Map<String, Object>>> seqs = new ArrayList<>();
        // only one case runs: each starts from the calls made before the switch, as a glue task
        // rerunning the code counts them, and where the cases meet they are merged as paths are
        Map<String, Integer> before = new LinkedHashMap<>(s.sites);
        Map<String, Integer> met = null;
        armDepth++;
        try {
            for (Map.Entry<String, Supplier<?>> e : cases.entrySet()) {
                List<Map<String, Object>> seq = new ArrayList<>();
                s.sites.clear();
                s.sites.putAll(before);
                Object result = compileArm(seq, e.getValue());
                results.add(result);
                met = result == ENDED ? met : meet(met, s.sites);
                arms.put(e.getKey(), seq);
                seqs.add(seq);
            }
            List<Map<String, Object>> dflt = new ArrayList<>();
            if (otherwise != null) {
                s.sites.clear();
                s.sites.putAll(before);
                Object result = compileArm(dflt, otherwise);
                results.add(result);
                met = result == ENDED ? met : meet(met, s.sites);
                seqs.add(dflt);
            } else {

                // native fails an unmatched value with this text
                Map<String, Object> bindings = new LinkedHashMap<>(script.bindings);
                Object keyText = "switch " + name + " has no case for ${" + ref + ".output.evaluationResult[0]}";
                dflt.add(graph.failed(graph.alloc("throw"), keyText, site));
            }
            out().add(graph.decision(ref, JsNode.program(body), script.bindings, arms, dflt, site));
        } finally {
            armDepth--;
            s.sites.clear();
            s.sites.putAll(met != null ? met : before);
        }
        // the value the taken case returned
        List<Value> values = new ArrayList<>();
        List<List<Map<String, Object>>> reachedSeqs = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            if (results.get(i) != ENDED) {
                values.add(markers.valueOf(results.get(i)));
                reachedSeqs.add(seqs.get(i));
            }
        }
        if (values.isEmpty()) {
            throw new EndedHere();
        }
        if (values.stream().allMatch(x -> Value.same(x, values.get(0)))) {
            return markers.objectOf(values.get(0));
        }
        List<Map<String, Object>> sets = new ArrayList<>();
        values.forEach(x -> sets.add(new LinkedHashMap<>()));
        Value merged = phiValue(values, reachedSeqs, sets, f, site);
        for (int k = 0; k < values.size(); k++) {
            if (!sets.get(k).isEmpty()) {
                reachedSeqs.get(k).add(graph.setVariable(graph.alloc("set_paths"), sets.get(k), site));
            }
        }
        return markers.objectOf(merged);
    }

    private static final Object ENDED = new Object();

    /** Thrown through the SDK when every case ended the workflow: the code after it never runs. */
    static final class EndedHere extends RuntimeException {
        EndedHere() {
            super(null, null, false, false);
        }
    }

    /** The call counts of cases met so far, merged with those of one more case. */
    private static Map<String, Integer> meet(Map<String, Integer> met, Map<String, Integer> arm) {
        if (met == null) {
            return new LinkedHashMap<>(arm);
        }
        mergeSites(met, arm);
        return met;
    }

    private Object compileArm(List<Map<String, Object>> seq, Supplier<?> body) {
        outs.push(seq);
        try {
            return body.get();
        } catch (Command.Capture cap) {
            // a case that is a method reference to a task ({@code .when("a", tasks::billing)}): its
            // call, made in this case, at the line of the switch, where a running frame makes it too
            return markers.objectOf(emitCall(cap.command));
        } catch (EndedHere e) {
            return ENDED;
        } finally {
            outs.pop();
        }
    }

    /** Runs a lambda's body as code to compile: called when the SDK or the code calls the lambda. */
    Object callClosure(Closure c, Object[] args) {
        Frame outer = frame;
        State outerState = frameState;
        int outerPc = framePc;
        Handle impl = c.impl();
        Class<?> owner = load(impl.getOwner());
        MethodNode node = methodNode(owner, impl.getName(), impl.getDesc());
        Frame f = new Frame(owner, node, false);
        State s = new State(node.maxLocals);
        int slot = 0;
        List<Value> all = new ArrayList<>(c.captured());
        Type[] argTypes = Type.getArgumentTypes(c.iface() == null ? impl.getDesc() : impl.getDesc());
        int implArgs = argTypes.length + (impl.getTag() == Opcodes.H_INVOKESTATIC ? 0 : 1);
        for (Object a : args == null ? new Object[0] : args) {
            all.add(markers.valueOf(a));
        }
        for (int i = 0; i < Math.min(all.size(), implArgs); i++) {
            Value v = all.get(i);
            s.locals[slot] = v;
            boolean wide = i - (impl.getTag() == Opcodes.H_INVOKESTATIC ? 0 : 1) >= 0
                    && i - (impl.getTag() == Opcodes.H_INVOKESTATIC ? 0 : 1) < argTypes.length
                    && argTypes[i - (impl.getTag() == Opcodes.H_INVOKESTATIC ? 0 : 1)].getSize() == 2;
            slot += wide ? 2 : 1;
        }
        s.sites.putAll(outerState == null ? Map.of() : outerState.sites);
        Result r;
        try {
            r = run(f, s, 0, Flow.EXIT);
        } finally {
            frame = outer;
            frameState = outerState;
            framePc = outerPc;
        }
        if (r instanceof Ended) {
            throw new EndedHere();
        }
        State end = ((Reached) r).state();
        if (outerState != null) {
            end.sites.forEach((k, n) -> outerState.sites.merge(k, n, Math::max));
            outerState.guards.addAll(end.guards);
            outerState.owes = outerState.owes != null ? outerState.owes : end.owes;
        }
        return end.stack.isEmpty() ? null : markers.objectOf(end.peek());
    }

    // ------------------------------------------------------------------ instructions

    /**
     * Whether an instruction can run while a decision is still testing: it computes values and has
     * no effect the graph would show.
     */
    private boolean pureStep(Frame f, State s, AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (insn instanceof VarInsnNode v) {
            return v.getOpcode() >= Opcodes.ILOAD && v.getOpcode() <= Opcodes.ALOAD;
        }
        if (insn instanceof IincInsnNode || op == Opcodes.NEW || op == Opcodes.PUTFIELD || op == Opcodes.PUTSTATIC
                || op == Opcodes.MONITORENTER || op == Opcodes.MONITOREXIT || op == Opcodes.ATHROW
                || op >= Opcodes.IASTORE && op <= Opcodes.SASTORE || op >= Opcodes.IRETURN && op <= Opcodes.RETURN
                || op == Opcodes.NEWARRAY || op == Opcodes.ANEWARRAY || op == Opcodes.MULTIANEWARRAY) {
            return false;
        }
        if (insn instanceof MethodInsnNode mi) {
            return pureCall(s, mi);
        }
        if (insn instanceof InvokeDynamicInsnNode indy) {
            return indy.bsm.getOwner().equals("java/lang/invoke/StringConcatFactory");
        }
        return true;
    }

    /** A call that only computes a value: no task, no effect. */
    private boolean pureCall(State s, MethodInsnNode mi) {
        if (mi.name.equals("<init>")) {
            return false;
        }
        Type[] args = Type.getArgumentTypes(mi.desc);
        boolean isStatic = mi.getOpcode() == Opcodes.INVOKESTATIC;
        Value recv = isStatic ? null : s.stack.get(s.stack.size() - args.length - 1);
        if (isStatic && mi.owner.equals(CONDUCTOR)) {
            return false;
        }
        if (recv instanceof Closure || recv instanceof Fresh f && !Set.of("size", "isEmpty", "get").contains(mi.name)) {
            return false;
        }
        if (recv instanceof Concrete c && c.value() != null
                && (TaskStubs.isStubClass(c.value().getClass().getName()) || c.value().getClass().getName().startsWith(SDK_PACKAGE))) {
            return false;
        }
        return !Type.getReturnType(mi.desc).equals(Type.VOID_TYPE);
    }

    /** The state the instruction being read works on: where a value that can fail owes its check. */
    private State current;

    void step(Frame f, State s, int pc, AbstractInsnNode insn, boolean testing) {
        State prev = current;
        current = s;
        try {
            stepIn(f, s, pc, insn, testing);
        } finally {
            current = prev;
        }
    }

    private void stepIn(Frame f, State s, int pc, AbstractInsnNode insn, boolean testing) {
        int op = insn.getOpcode();
        String site = f.site(pc);
        switch (insn) {
            case VarInsnNode v -> {
                if (op >= Opcodes.ILOAD && op <= Opcodes.ALOAD) {
                    Value x = s.locals[v.var];
                    s.push(x == null ? new Sym(new Expr.Tainted("a local Java computes", site), Object.class, true) : x);
                } else {
                    s.locals[v.var] = s.pop();
                }
            }
            case IincInsnNode inc -> {
                Value x = s.locals[inc.var];
                s.locals[inc.var] = x instanceof Concrete c
                        ? new Concrete(intOf(c.value()) + inc.incr)
                        : intArith(Opcodes.IADD, x, new Concrete(inc.incr), site);
            }
            case IntInsnNode i -> {
                if (op == Opcodes.NEWARRAY) {
                    s.pop();
                    s.push(new Sym(new Expr.Tainted("an array", site), Object.class, false));
                } else {
                    s.push(new Concrete(i.operand));
                }
            }
            case LdcInsnNode ldc -> {
                Object c = ldc.cst;
                if (c instanceof Type t) {
                    c = t.getSort() == Type.OBJECT || t.getSort() == Type.ARRAY ? load(t.getInternalName()) : null;
                }
                if (c instanceof Handle || c instanceof org.objectweb.asm.ConstantDynamic) {
                    throw new Refused(site, "a dynamic constant", null);
                }
                s.push(new Concrete(c));
            }
            case TypeInsnNode t -> typeInsn(f, s, t, site);
            case FieldInsnNode fi -> fieldInsn(f, s, fi, site);
            case MethodInsnNode mi -> invoke(f, s, pc, mi, testing);
            case InvokeDynamicInsnNode indy -> indy(f, s, indy, site);
            default -> simple(s, op, site);
        }
    }

    private void simple(State s, int op, String site) {
        switch (op) {
            case Opcodes.NOP -> {}
            case Opcodes.ACONST_NULL -> s.push(new Concrete(null));
            case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2, Opcodes.ICONST_3,
                    Opcodes.ICONST_4, Opcodes.ICONST_5 -> s.push(new Concrete(op - Opcodes.ICONST_0));
            case Opcodes.LCONST_0, Opcodes.LCONST_1 -> s.push(new Concrete((long) (op - Opcodes.LCONST_0)));
            case Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 -> s.push(new Concrete((float) (op - Opcodes.FCONST_0)));
            case Opcodes.DCONST_0, Opcodes.DCONST_1 -> s.push(new Concrete((double) (op - Opcodes.DCONST_0)));
            case Opcodes.POP -> s.pop();
            case Opcodes.POP2 -> {
                if (category(s.pop()) == 1) {
                    s.pop();
                }
            }
            case Opcodes.DUP -> s.push(s.peek());
            case Opcodes.DUP_X1 -> {
                Value a = s.pop();
                Value b = s.pop();
                s.push(a);
                s.push(b);
                s.push(a);
            }
            case Opcodes.DUP_X2 -> {
                Value a = s.pop();
                Value b = s.pop();
                if (category(b) == 2) {
                    s.push(a);
                    s.push(b);
                    s.push(a);
                } else {
                    Value c = s.pop();
                    s.push(a);
                    s.push(c);
                    s.push(b);
                    s.push(a);
                }
            }
            case Opcodes.DUP2 -> {
                Value a = s.peek();
                if (category(a) == 2) {
                    s.push(a);
                } else {
                    Value b = s.stack.get(s.stack.size() - 2);
                    s.push(b);
                    s.push(a);
                }
            }
            case Opcodes.SWAP -> {
                Value a = s.pop();
                Value b = s.pop();
                s.push(a);
                s.push(b);
            }
            case Opcodes.DUP2_X1 -> {
                Value a = s.pop();
                if (category(a) == 2) {
                    Value b = s.pop();
                    s.push(a);
                    s.push(b);
                    s.push(a);
                } else {
                    Value b = s.pop();
                    Value c = s.pop();
                    s.push(b);
                    s.push(a);
                    s.push(c);
                    s.push(b);
                    s.push(a);
                }
            }
            case Opcodes.DUP2_X2 -> {
                Value a = s.pop();
                if (category(a) == 2) {
                    Value b = s.pop();
                    if (category(b) == 2) {
                        s.push(a);
                        s.push(b);
                        s.push(a);
                    } else {
                        Value c = s.pop();
                        s.push(a);
                        s.push(c);
                        s.push(b);
                        s.push(a);
                    }
                } else {
                    Value b = s.pop();
                    Value c = s.pop();
                    if (category(c) == 2) {
                        s.push(b);
                        s.push(a);
                        s.push(c);
                        s.push(b);
                        s.push(a);
                    } else {
                        Value d = s.pop();
                        s.push(b);
                        s.push(a);
                        s.push(d);
                        s.push(c);
                        s.push(b);
                        s.push(a);
                    }
                }
            }
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM, Opcodes.IAND, Opcodes.IOR,
                    Opcodes.IXOR, Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR -> {
                Value b = s.pop();
                Value a = s.pop();
                s.push(intArith(op, a, b, site));
            }
            case Opcodes.INEG -> {
                Value a = s.pop();
                s.push(intArith(Opcodes.ISUB, new Concrete(0), a, site));
            }
            case Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM -> {
                Value b = s.pop();
                Value a = s.pop();
                s.push(doubleArith(op, a, b, site));
            }
            case Opcodes.DNEG -> {
                Value a = s.pop();
                s.push(a instanceof Concrete c ? new Concrete(-((Number) c.value()).doubleValue())
                        : js(new JsNode.Op("-", new JsNode.Const(0), jsOf(a)), double.class, a));
            }
            case Opcodes.DCMPL, Opcodes.DCMPG -> {
                Value b = s.pop();
                Value a = s.pop();
                if (a instanceof Concrete ca && b instanceof Concrete cb) {
                    double x = ((Number) ca.value()).doubleValue();
                    double y = ((Number) cb.value()).doubleValue();
                    s.push(new Concrete(x > y ? 1 : x == y ? 0 : x < y ? -1 : op == Opcodes.DCMPG ? 1 : -1));
                } else {
                    s.push(js(new JsNode.Call(op == Opcodes.DCMPG ? "dcmpg" : "dcmpl", List.of(jsOf(a), jsOf(b))), int.class, a, b));
                }
            }
            case Opcodes.I2D -> {
                Value a = s.pop();
                s.push(a instanceof Concrete c ? new Concrete((double) intOf(c.value())) : retype(a, double.class));
            }
            case Opcodes.ARRAYLENGTH -> {
                Value a = s.pop();
                s.push(a instanceof Concrete c && c.value() != null && c.value().getClass().isArray()
                        ? new Concrete(java.lang.reflect.Array.getLength(c.value()))
                        : owed(s, new Sym(new Expr.Tainted("an array's length", site), int.class, false), site));
            }
            case Opcodes.IALOAD, Opcodes.AALOAD, Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD -> {
                Value i = s.pop();
                Value arr = s.pop();
                s.push(arrayLoad(arr, i, op, site));
            }
            case Opcodes.MONITORENTER, Opcodes.MONITOREXIT ->
                    throw new Refused(site, "synchronized in a workflow", "a workflow runs one step at a time: remove it");
            default -> {
                // anything else computes a value only Java has: longs, floats, conversions, arrays
                int[] effect = stackEffect(op);
                if (effect == null) {
                    throw new Refused(site, "an instruction the compiler does not read (opcode " + op + ")", "move this code to a task");
                }
                for (int k = 0; k < effect[0]; k++) {
                    s.pop();
                }
                if (op == Opcodes.LDIV || op == Opcodes.LREM) {
                    owe(s, "divides longs at " + site); // by zero
                }
                if (op >= Opcodes.LALOAD && op <= Opcodes.DALOAD || op >= Opcodes.IASTORE && op <= Opcodes.SASTORE) {
                    owe(s, "reads or writes an array at " + site); // a null, an index out of range
                }
                for (int k = 0; k < effect[1]; k++) {
                    s.push(new Sym(new Expr.Tainted("computes with longs, floats or conversions (opcode " + op + ")", site),
                            resultType(op), true));
                }
            }
        }
    }

    /** The type of what an instruction read as Java's pushes: a long or a double takes two slots. */
    private static Class<?> resultType(int op) {
        return switch (op) {
            case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR,
                    Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LNEG, Opcodes.I2L, Opcodes.F2L, Opcodes.D2L,
                    Opcodes.LALOAD -> long.class;
            case Opcodes.L2D, Opcodes.F2D, Opcodes.DALOAD -> double.class;
            case Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM, Opcodes.FNEG, Opcodes.I2F, Opcodes.L2F,
                    Opcodes.D2F, Opcodes.FALOAD -> float.class;
            case Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.L2I, Opcodes.F2I, Opcodes.D2I, Opcodes.I2B, Opcodes.I2C,
                    Opcodes.I2S -> int.class;
            default -> Object.class;
        };
    }

    /** How many values an instruction pops and pushes, for those read as Java's. */
    private static int[] stackEffect(int op) {
        return switch (op) {
            case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM, Opcodes.LAND, Opcodes.LOR,
                    Opcodes.LXOR, Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM, Opcodes.LCMP,
                    Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LALOAD,
                    Opcodes.FALOAD, Opcodes.DALOAD -> new int[] {2, 1};
            case Opcodes.LNEG, Opcodes.FNEG, Opcodes.I2L, Opcodes.I2F, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D,
                    Opcodes.F2I, Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F, Opcodes.I2B,
                    Opcodes.I2C, Opcodes.I2S -> new int[] {1, 1};
            case Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE, Opcodes.AASTORE, Opcodes.BASTORE,
                    Opcodes.CASTORE, Opcodes.SASTORE -> new int[] {3, 0};
            default -> null;
        };
    }

    private Value arrayLoad(Value arr, Value i, int op, String site) {
        if (arr instanceof Concrete ca && ca.value() != null && ca.value().getClass().isArray()) {
            Object array = ca.value();
            if (i instanceof Concrete ci) {
                Object x = java.lang.reflect.Array.get(array, intOf(ci.value()));
                return new Concrete(x instanceof Character ch ? (int) ch : x instanceof Boolean b ? (b ? 1 : 0) : x);
            }
            if (op == Opcodes.IALOAD && taintOf(i) == null) {
                // a switch map: the array is a constant, read by the index
                int n = java.lang.reflect.Array.getLength(array);
                JsNode out = new JsNode.Call("fail", List.of());
                for (int k = n - 1; k >= 0; k--) {
                    out = new JsNode.Cond(new JsNode.Op("===", jsInt(i), new JsNode.Const(k)),
                            new JsNode.Const(java.lang.reflect.Array.getInt(array, k)), out);
                }
                return new Sym(new Expr.Js(out), int.class, false);
            }
        }
        return owed(current, new Sym(new Expr.Tainted("reads an array", site), Object.class, true), site);
    }

    private Value intArith(int op, Value a, Value b, String site) {
        if (a instanceof Concrete ca && b instanceof Concrete cb) {
            int x = intOf(ca.value());
            int y = intOf(cb.value());
            if ((op == Opcodes.IDIV || op == Opcodes.IREM) && y == 0) {
                return owed(current, new Sym(new Expr.Tainted("divides by zero", site), int.class, false), site);
            }
            return new Concrete(switch (op) {
                case Opcodes.IADD -> x + y;
                case Opcodes.ISUB -> x - y;
                case Opcodes.IMUL -> x * y;
                case Opcodes.IDIV -> x / y;
                case Opcodes.IREM -> x % y;
                case Opcodes.IAND -> x & y;
                case Opcodes.IOR -> x | y;
                case Opcodes.IXOR -> x ^ y;
                case Opcodes.ISHL -> x << y;
                case Opcodes.ISHR -> x >> y;
                default -> x >>> y;
            });
        }
        if (taintOf(a) != null || taintOf(b) != null) {
            return new Sym(taintOf(a) != null ? taintOf(a) : taintOf(b), int.class, false);
        }
        // booleans combined with & | ^ stay booleans
        if (isBoolean(a) && isBoolean(b) && (op == Opcodes.IAND || op == Opcodes.IOR || op == Opcodes.IXOR)) {
            String o = op == Opcodes.IAND ? "&&" : op == Opcodes.IOR ? "||" : "!==";
            return js(new JsNode.Op(o, jsOf(a), jsOf(b)), boolean.class, a, b);
        }
        JsNode x = jsInt(a);
        JsNode y = jsInt(b);
        JsNode r = switch (op) {
            case Opcodes.IADD -> new JsNode.Op("|", new JsNode.Op("+", x, y), new JsNode.Const(0));
            case Opcodes.ISUB -> new JsNode.Op("|", new JsNode.Op("-", x, y), new JsNode.Const(0));
            case Opcodes.IMUL -> new JsNode.Call("imul", List.of(x, y));
            case Opcodes.IDIV -> new JsNode.Call("idiv", List.of(x, y));
            case Opcodes.IREM -> new JsNode.Call("irem", List.of(x, y));
            case Opcodes.IAND -> new JsNode.Op("&", x, y);
            case Opcodes.IOR -> new JsNode.Op("|", x, y);
            case Opcodes.IXOR -> new JsNode.Op("^", x, y);
            case Opcodes.ISHL -> new JsNode.Op("<<", x, y);
            case Opcodes.ISHR -> new JsNode.Op(">>", x, y);
            default -> new JsNode.Op("|", new JsNode.Op(">>>", x, y), new JsNode.Const(0));
        };
        return js(r, int.class, a, b);
    }

    private Value doubleArith(int op, Value a, Value b, String site) {
        if (a instanceof Concrete ca && b instanceof Concrete cb) {
            double x = ((Number) ca.value()).doubleValue();
            double y = ((Number) cb.value()).doubleValue();
            return new Concrete(switch (op) {
                case Opcodes.DADD -> x + y;
                case Opcodes.DSUB -> x - y;
                case Opcodes.DMUL -> x * y;
                case Opcodes.DDIV -> x / y;
                default -> x % y;
            });
        }
        if (taintOf(a) != null || taintOf(b) != null) {
            return new Sym(taintOf(a) != null ? taintOf(a) : taintOf(b), double.class, false);
        }
        String o = switch (op) {
            case Opcodes.DADD -> "+";
            case Opcodes.DSUB -> "-";
            case Opcodes.DMUL -> "*";
            case Opcodes.DDIV -> "/";
            default -> "%";
        };
        return js(new JsNode.Op(o, jsOf(a), jsOf(b)), double.class, a, b);
    }

    private void typeInsn(Frame f, State s, TypeInsnNode t, String site) {
        switch (t.getOpcode()) {
            case Opcodes.NEW -> s.push(new Uninit(t.desc, ++uninits));
            case Opcodes.ANEWARRAY -> {
                s.pop();
                s.push(new Sym(new Expr.Tainted("an array", site), Object.class, false));
            }
            case Opcodes.CHECKCAST -> {
                Value v = s.pop();
                Class<?> to = loadOrNull(t.desc);
                if (v instanceof Sym sym && taintOf(v) == null && to != null && !to.isAssignableFrom(rawOf(sym.type()))) {
                    // a cast Java checks: a value of another class throws ClassCastException
                    if (to == String.class || to == Boolean.class) {
                        s.guards.add(new JsNode.Call("ck", List.of(jsOf(v), new JsNode.Const(to == String.class ? "string" : "boolean"))));
                        s.push(new Sym(sym.expr(), to, sym.nullable()));
                    } else {
                        s.push(owed(s, new Sym(new Expr.Tainted("casts a value to " + to.getSimpleName(), site), to, true), site));
                    }
                } else {
                    s.push(v);
                }
            }
            default -> { // INSTANCEOF
                Value v = s.pop();
                if (v instanceof Concrete c) {
                    Class<?> to = loadOrNull(t.desc);
                    s.push(new Concrete(c.value() != null && to != null && to.isInstance(c.value()) ? 1 : 0));
                } else {
                    s.push(new Sym(new Expr.Tainted("tests a value's class (instanceof)", site), boolean.class, false));
                }
            }
        }
    }

    private int uninits;

    private void fieldInsn(Frame f, State s, FieldInsnNode fi, String site) {
        switch (fi.getOpcode()) {
            case Opcodes.GETSTATIC -> {
                java.lang.reflect.Field field = field(fi);
                if (field != null && Modifier.isFinal(field.getModifiers())) {
                    try {
                        field.setAccessible(true);
                        Object v = field.get(null);
                        // read now only what cannot change: a map filled later is read when the code runs
                        if (unchanging(v, 0) || field.getDeclaringClass().isSynthetic() || fi.name.startsWith("$")) {
                            s.push(new Concrete(v instanceof Boolean b ? (b ? 1 : 0) : v instanceof Character c ? (int) c : v));
                            return;
                        }
                    } catch (ReflectiveOperationException | RuntimeException e) {
                        // read as Java's
                    }
                }
                notes.add(site + ": reads static field " + fi.name + ", which can differ between hosts");
                s.push(new Sym(new Expr.Tainted("reads static field " + fi.name, site), typeOf(fi.desc), true));
            }
            case Opcodes.PUTSTATIC -> {
                s.pop();
                notes.add(site + ": sets static field " + fi.name + ", which runs only when a glue task runs the code");
            }
            case Opcodes.GETFIELD -> {
                Value owner = s.pop();
                if (owner instanceof Concrete c && c.value() == instance) {
                    Value written = s.fields.get(fi.name);
                    if (written != null) {
                        s.push(written);
                        return;
                    }
                    java.lang.reflect.Field field = field(fi);
                    try {
                        field.setAccessible(true);
                        Object v = field.get(instance);
                        if (v != null && TaskStubs.isStubClass(v.getClass().getName())) {
                            s.push(new Concrete(v));
                            return;
                        }
                    } catch (ReflectiveOperationException | RuntimeException e) {
                        // read as Java's
                    }
                    s.push(new Sym(new Expr.Tainted("reads field " + fi.name + " of the workflow object", site), typeOf(fi.desc), true));
                    return;
                }
                if (owner instanceof Concrete c && c.value() != null) {
                    s.push(new Sym(new Expr.Tainted("reads a field of an object", site), typeOf(fi.desc), true));
                    return;
                }
                s.push(owed(s, new Sym(new Expr.Tainted("reads a field", site), typeOf(fi.desc), true), site));
            }
            default -> { // PUTFIELD
                Value v = s.pop();
                Value owner = s.pop();
                if (owner instanceof Concrete c && c.value() == instance) {
                    s.fields.put(fi.name, v);
                }
            }
        }
    }

    private java.lang.reflect.Field field(FieldInsnNode fi) {
        Class<?> owner = loadOrNull(fi.owner);
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(fi.name);
            } catch (NoSuchFieldException e) {
                // up the hierarchy
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ invocations

    private void invoke(Frame f, State s, int pc, MethodInsnNode mi, boolean testing) {
        Type[] argTypes = Type.getArgumentTypes(mi.desc);
        Type ret = Type.getReturnType(mi.desc);
        Value[] args = new Value[argTypes.length];
        for (int i = args.length - 1; i >= 0; i--) {
            args[i] = asJava(s.pop(), argTypes[i]);
        }
        boolean isStatic = mi.getOpcode() == Opcodes.INVOKESTATIC;
        Value recv = isStatic ? null : s.pop();
        String site = f.site(pc);
        if (mi.name.equals("<init>")) {
            construct(f, s, mi, recv, args, site);
            return;
        }
        Value result = dispatch(f, s, pc, mi, recv, args, argTypes, ret, site, testing);
        if (ret.getSort() != Type.VOID) {
            s.push(result == null ? new Concrete(null) : result);
        }
    }

    private Value dispatch(Frame f, State s, int pc, MethodInsnNode mi, Value recv, Value[] args, Type[] argTypes, Type ret,
            String site, boolean testing) {
        // a lambda the code made, called: its body is compiled here
        if (recv instanceof Closure c) {
            if (testing) {
                throw new NeedsJava("calls a lambda in a condition", site);
            }
            Object[] real = new Object[args.length];
            for (int i = 0; i < args.length; i++) {
                real[i] = markers.objectOf(args[i]);
            }
            return fromJava(callClosure(c, real), ret);
        }
        // a task, through its stub
        if (recv instanceof Concrete c && c.value() != null && TaskStubs.isStubClass(c.value().getClass().getName())) {
            Method m = workerMethod(c.value().getClass(), mi);
            if (m != null) {
                // the method is never run: its arguments are only encoded, so any value can be a marker
                Object[] real = new Object[args.length];
                for (int i = 0; i < args.length; i++) {
                    Class<?> param = m.getParameterTypes()[i];
                    // the JVM holds a char as its code: a worker, native or Java, is passed the character
                    Value arg = charOutIfChar(args[i], param);
                    real[i] = arg instanceof Concrete k ? toJava(k.value(), param)
                            : arg instanceof Fresh fr ? realCollection(fr, site)
                            : arg instanceof Sym sym ? numberMarker(sym, param)
                            : refuseValue(site, "a lambda or an unfinished object");
                }
                Command call;
                try {
                    call = TaskStubs.taskCommand(m, real);
                } catch (IllegalArgumentException e) {
                    throw new Refused(site, "passes a value a task's input cannot hold (" + e.getMessage() + ")",
                            "pass a plain value: a record, a list, a map, text or a number");
                }
                return emitCall(call);
            }
            throw new Refused(site, mi.name + " is not a @WorkerTask method", null);
        }
        // the SDK: its builders run for real; the call they end with becomes a task
        boolean sdkStatic = recv == null && mi.owner.replace('/', '.').startsWith(SDK_PACKAGE) && !mi.owner.contains("/internal/");
        boolean sdkObject = recv instanceof Concrete c && c.value() != null && c.value().getClass().getName().startsWith(SDK_PACKAGE)
                && !c.value().getClass().getName().contains(".internal.compiled.");
        if (sdkStatic || sdkObject) {
            if (testing) {
                throw new NeedsJava("calls the SDK in a condition", site);
            }
            return sdk(f, s, pc, mi, recv, args, ret, site);
        }
        // a list or map built here
        if (recv instanceof Fresh fr) {
            return fresh(fr, mi, args, s, site);
        }
        Class<?> owner = loadOrNull(mi.owner);
        if (owner != null && owner.isRecord() && recv instanceof Sym sym && args.length == 0) {
            Value read = recordRead(owner, mi, sym, s, site);
            if (read != null) {
                return read;
            }
        }
        if (owner != null && owner.isEnum() && recv instanceof Sym sym && taintOf(recv) == null) {
            if (mi.name.equals("ordinal") && plainEnum(owner)) {
                guardNotNull(s, recv);
                return js(ordinal(owner, sym), int.class, recv);
            }
            if (mi.name.equals("name") && plainEnum(owner)) {
                guardNotNull(s, recv);
                return new Sym(sym.expr(), String.class, false);
            }
        }
        // a lambda or method reference that calls a task, run by Java code: the compiler does not
        // follow it there, and the glue task would find a call the graph does not have
        if (recv instanceof Concrete rc && rc.value() != null && durableRefs.containsKey(rc.value())) {
            throw new Refused(site, "calls a task through a method reference (" + durableRefs.get(rc.value()) + ")",
                    "call the task's method directly");
        }
        for (Value a : args) {
            if (a instanceof Closure cl && callsTasks(cl.impl(), 0) || a instanceof Concrete ac && ac.value() != null
                    && durableRefs.containsKey(ac.value())) {
                throw new Refused(site, "passes a lambda that calls a task to " + simple(mi.owner) + "." + mi.name
                        + ", which runs it as Java", "call the task in the workflow's own code");
            }
        }
        Value pure = Pure.call(this, s, mi, owner, recv, args, ret, site);
        if (pure != null) {
            if (pure instanceof Sym ps && ps.expr() instanceof Expr.Tainted t && (t.site() == null || t.site().equals(site))) {
                owe(s, t.why() + " at " + site); // Java runs it: on null, or where it throws
            }
            return pure;
        }
        if (!logs(mi.owner)) {
            owe(s, "calls " + simple(mi.owner) + "." + mi.name + " at " + site);
        }
        if (ret.getSort() == Type.VOID) {
            notes.add(site + ": calls " + simple(mi.owner) + "." + mi.name
                    + ", which runs only when a glue task runs the code");
            for (Value a : args) {
                if (a instanceof Fresh fr) {
                    s.replace(fr, new Sym(new Expr.Tainted("a list or map passed to " + mi.name, site), fr.javaType, true));
                }
            }
            return null;
        }
        Expr.Tainted why = new Expr.Tainted("calls " + simple(mi.owner) + "." + mi.name, site);
        if (recv != null && !(recv instanceof Concrete c && c.value() == instance)) {
            // the call may change its receiver: from here the receiver is Java's
            s.replace(recv, new Sym(why, typeOf(recv), true));
        }
        return new Sym(why, typeOf(ret.getDescriptor()), true);
    }

    /** A record's component read through its accessor: a path, when the record holds what it was given. */
    private Value recordRead(Class<?> owner, MethodInsnNode mi, Sym recv, State s, String site) {
        if (!plainRecord(owner)) {
            return null;
        }
        for (RecordComponent rc : owner.getRecordComponents()) {
            if (rc.getName().equals(mi.name) && Type.getMethodDescriptor(rc.getAccessor()).equals(mi.desc)) {
                if (Expr.taint(recv.expr()) != null) {
                    return new Sym(Expr.taint(recv.expr()), rc.getGenericType(), true);
                }
                if (recv.expr() instanceof Expr.Obj o) {
                    Expr part = o.fields().get(MethodRefs.propertyName(rc.getAccessor()));
                    return part == null ? new Concrete(null) : new Sym(part, rc.getGenericType(), !rc.getType().isPrimitive());
                }
                if (!(recv.expr() instanceof Expr.Path p)) {
                    return null;
                }
                guardNotNull(s, recv);
                return new Sym(p.field(MethodRefs.propertyName(rc.getAccessor())), rc.getGenericType(), !rc.getType().isPrimitive());
            }
        }
        return null;
    }

    private Value fresh(Fresh fr, MethodInsnNode mi, Value[] args, State s, String site) {
        if (fr.held && !Set.of("size", "isEmpty", "get", "contains", "containsKey").contains(mi.name)) {
            throw new Refused(site, "changes a list or map after putting it in a record or another collection",
                    "finish the list before you make the record");
        }
        for (Value a : args) {
            if (a instanceof Fresh inner) {
                inner.held = true;
            }
        }
        switch (mi.name) {
            case "add" -> {
                if (args.length == 1 && !fr.map) {
                    fr.items.add(args[0]);
                    return new Concrete(1);
                }
            }
            case "put" -> {
                if (args.length == 2 && fr.map && args[0] instanceof Concrete k) {
                    Value prev = fr.entries.put(k.value(), args[1]);
                    return prev == null ? new Concrete(null) : prev;
                }
            }
            case "size" -> {
                return new Concrete(fr.map ? fr.entries.size() : fr.items.size());
            }
            case "isEmpty" -> {
                return new Concrete(fr.map ? (fr.entries.isEmpty() ? 1 : 0) : (fr.items.isEmpty() ? 1 : 0));
            }
            case "get" -> {
                if (args.length == 1 && args[0] instanceof Concrete k) {
                    if (fr.map) {
                        Value v = fr.entries.get(k.value());
                        return v == null ? new Concrete(null) : v;
                    }
                    int i = intOf(k.value());
                    if (i >= 0 && i < fr.items.size()) {
                        return fr.items.get(i);
                    }
                }
            }
            default -> {}
        }
        Expr.Tainted why = new Expr.Tainted("changes a list or map with " + mi.name, site);
        owe(s, why.why() + " at " + site);
        s.replace(fr, new Sym(why, fr.javaType, true));
        return Type.getReturnType(mi.desc).getSort() == Type.VOID ? null : new Sym(why, Object.class, true);
    }

    /** {@code new X(...)}: a record of values, a fresh list or map, an exception, or Java's object. */
    private void construct(Frame f, State s, MethodInsnNode mi, Value recv, Value[] args, String site) {
        if (!(recv instanceof Uninit u)) {
            return; // a constructor calling its superclass's
        }
        Class<?> type = loadOrNull(u.internalName());
        Value made;
        if (type == null) {
            made = owed(s, new Sym(new Expr.Tainted("makes a " + simple(u.internalName()), site), Object.class, false), site);
        } else if (args.length == 0 && (type == ArrayList.class || type == java.util.LinkedList.class)) {
            made = new Fresh(false, type);
        } else if (args.length == 0 && (type == HashMap.class || type == LinkedHashMap.class || type == java.util.TreeMap.class)) {
            made = new Fresh(true, type);
        } else if (Throwable.class.isAssignableFrom(type) && (type.getName().startsWith("java.") || type.getName().startsWith(SDK_PACKAGE))) {
            made = newReal(type, mi, args, site);
        } else if (type.isRecord() && plainRecord(type) && isCanonical(type, mi.desc)) {
            if (Arrays.stream(args).allMatch(a -> a instanceof Concrete)) {
                made = newReal(type, mi, args, site);
            } else {
                LinkedHashMap<String, Expr> fields = new LinkedHashMap<>();
                Set<Fresh> heldHere = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                RecordComponent[] rcs = type.getRecordComponents();
                for (int i = 0; i < rcs.length; i++) {
                    Value a = args[i];
                    if (a instanceof Concrete c && c.value() == null) {
                        continue; // native encoding leaves out nulls
                    }
                    if (a instanceof Fresh held) {
                        held.held = true; // the record holds the list itself: what is added later is in it too
                        heldHere.add(held);
                    }
                    fields.put(MethodRefs.propertyName(rcs[i].getAccessor()), exprOf(a, rcs[i].getGenericType(), site));
                }
                Expr.Obj obj = new Expr.Obj(fields);
                if (!heldHere.isEmpty()) {
                    holders.put(obj, heldHere);
                }
                made = new Sym(obj, type, false);
            }
        } else {
            made = owed(s, new Sym(new Expr.Tainted("makes a " + type.getSimpleName(), site), type, false), site);
        }
        s.replace(u, made);
    }

    private Value newReal(Class<?> type, MethodInsnNode mi, Value[] args, String site) {
        try {
            Class<?>[] params = MethodType.fromMethodDescriptorString(mi.desc, type.getClassLoader()).parameterArray();
            var ctor = type.getDeclaredConstructor(params);
            ctor.setAccessible(true);
            return new Concrete(ctor.newInstance(javaArgs(args, params, site)));
        } catch (InvocationTargetException e) {
            return owed(null, new Sym(new Expr.Tainted("makes a " + type.getSimpleName() + ", which throws", site), type, false), site);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return owed(null, new Sym(new Expr.Tainted("makes a " + type.getSimpleName(), site), type, false), site);
        }
    }

    /** A value as part of a server object or list. */
    private Expr exprOf(Value v, java.lang.reflect.Type type, String site) {
        v = charOutIfChar(v, type);
        return switch (v) {
            case Concrete c -> new Expr.Lit(Json.plain(c.value() instanceof Integer i && type == boolean.class ? i != 0 : c.value()));
            case Sym s -> s.expr();
            case Fresh fr -> {
                if (fr.map) {
                    LinkedHashMap<String, Expr> m = new LinkedHashMap<>();
                    fr.entries.forEach((k, x) -> m.put(String.valueOf(k), exprOf(x, Object.class, site)));
                    yield new Expr.Obj(m);
                }
                yield new Expr.Arr(fr.items.stream().map(x -> exprOf(x, Object.class, site)).toList());
            }
            default -> new Expr.Tainted("a lambda or an unfinished object inside a value", site);
        };
    }

    private Value sdk(Frame f, State s, int pc, MethodInsnNode mi, Value recv, Value[] args, Type ret, String site) {
        Method m = MethodRefs.method(spec.type.getClassLoader(), new Handle(
                mi.getOpcode() == Opcodes.INVOKESTATIC ? Opcodes.H_INVOKESTATIC : Opcodes.H_INVOKEVIRTUAL, mi.owner, mi.name, mi.desc,
                mi.itf));
        if (m == null) {
            throw new Refused(site, "cannot find " + simple(mi.owner) + "." + mi.name, null);
        }
        if (recv == null && mi.owner.equals(CONDUCTOR) && (mi.name.equals("child") || mi.name.equals("startWorkflow"))) {
            // a child's input is its argument's properties: a run-time record goes in as them, each
            // read where the server has it (what a native parent sends the child, too)
            args = args.clone();
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof Sym sym && taintOf(sym) == null && sym.expr() instanceof Expr.Path path && bean(sym.type())) {
                    LinkedHashMap<String, Expr> props = new LinkedHashMap<>();
                    for (String name : jsonProperties(rawOf(sym.type()))) {
                        props.put(name, path.field(name));
                    }
                    args[i] = new Sym(new Expr.Obj(props), sym.type(), false);
                }
            }
        }
        Object[] real = javaArgs(args, m.getParameterTypes(), site);
        Object target = recv == null ? null : ((Concrete) recv).value();
        try {
            m.setAccessible(true);
            Object out = CompileEngine.bound(this).call(() -> {
                try {
                    return m.invoke(target, real);
                } catch (InvocationTargetException e) {
                    throw new Wrapped(e.getCause());
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            });
            return fromJava(out, ret);
        } catch (Wrapped w) {
            Throwable cause = w.getCause();
            if (cause instanceof Command.Capture cap) {
                return emitCall(cap.command);
            }
            if (cause instanceof CaptureStop stop) {
                throw stop; // a call found inside what the SDK ran: its frontier, as any other
            }
            if (cause instanceof Refused || cause instanceof NeedsJava || cause instanceof EndedHere) {
                throw (RuntimeException) cause;
            }
            throw new Refused(site, simple(mi.owner) + "." + mi.name + " needs values known before the workflow runs here ("
                    + cause + ")", null);
        }
    }

    /** An exception from a method the compiler ran, carried out of the engine binding. */
    static final class Wrapped extends RuntimeException {
        Wrapped(Throwable cause) {
            super(cause);
        }
    }

    /** A record or bean: what Jackson writes as an object of properties. */
    private static boolean bean(java.lang.reflect.Type type) {
        Class<?> raw = rawOf(type);
        return !Json.isWrapped(type) && !Map.class.isAssignableFrom(raw) && raw != Object.class && !raw.isInterface();
    }

    /** Arguments for a real call: run-time values travel as markers in strings. */
    Object[] javaArgs(Value[] args, Class<?>[] params, String site) {
        Object[] real = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            Value v = args[i];
            Class<?> p = i < params.length ? params[i] : Object.class;
            real[i] = switch (v) {
                case Concrete c -> toJava(c.value(), p);
                case Closure c -> c.iface() != null && p.isInterface() ? proxy(c, p) : refuseValue(site, "a lambda");
                case Fresh fr -> realCollection(fr, site);
                case Uninit u -> refuseValue(site, "an unfinished object");
                case Sym sym when sym.expr() instanceof Expr.Obj o && p.isAssignableFrom(LinkedHashMap.class) -> realObject(o);
                case Sym sym when sym.expr() instanceof Expr.Arr a && p.isAssignableFrom(ArrayList.class) -> realList(a);
                case Sym sym -> {
                    if (!p.isAssignableFrom(String.class)) {
                        throw new Refused(site, "a value known only at run time is passed where a " + p.getSimpleName()
                                + " is needed", "pass a constant");
                    }
                    yield markers.of(sym);
                }
            };
        }
        return real;
    }

    private static Object refuseValue(String site, String what) {
        throw new Refused(site, what + " cannot be passed here", null);
    }

    /** A server object as a real map: its values, markers where they are known at run time. */
    private Object realObject(Expr.Obj o) {
        Map<String, Object> m = new LinkedHashMap<>();
        o.fields().forEach((k, v) -> m.put(k, realOf(v)));
        return m;
    }

    private Object realList(Expr.Arr a) {
        List<Object> l = new ArrayList<>();
        a.items().forEach(v -> l.add(realOf(v)));
        return l;
    }

    private Object realOf(Expr e) {
        return switch (e) {
            case Expr.Lit l -> l.value();
            case Expr.Obj o -> realObject(o);
            case Expr.Arr a -> realList(a);
            default -> markers.of(new Sym(e, Object.class, true));
        };
    }

    private Object realCollection(Fresh fr, String site) {
        if (fr.map) {
            Map<Object, Object> m = new LinkedHashMap<>();
            fr.entries.forEach((k, v) -> m.put(k, markers.objectOf(v)));
            return m;
        }
        List<Object> l = new ArrayList<>();
        fr.items.forEach(v -> l.add(markers.objectOf(v)));
        return l;
    }

    /** A lambda the code made, as the interface the SDK expects: calling it compiles its body. */
    private Object proxy(Closure c, Class<?> iface) {
        return Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, (p, m, a) -> {
            if (m.getDeclaringClass() == Object.class) {
                return switch (m.getName()) {
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> "lambda " + c.impl().getName();
                };
            }
            if (m.isDefault()) {
                return java.lang.reflect.InvocationHandler.invokeDefault(p, m, a);
            }
            return callClosure(c, a);
        });
    }

    private void indy(Frame f, State s, InvokeDynamicInsnNode indy, String site) {
        Type[] argTypes = Type.getArgumentTypes(indy.desc);
        Value[] args = new Value[argTypes.length];
        for (int i = args.length - 1; i >= 0; i--) {
            args[i] = s.pop();
        }
        String bsm = indy.bsm.getOwner();
        if (bsm.equals("java/lang/invoke/StringConcatFactory") && indy.bsm.getName().equals("makeConcatWithConstants")) {
            s.push(concat((String) indy.bsmArgs[0], Arrays.copyOfRange(indy.bsmArgs, 1, indy.bsmArgs.length), args, argTypes, site));
            return;
        }
        if (bsm.equals("java/lang/invoke/LambdaMetafactory")) {
            Handle impl = (Handle) indy.bsmArgs[1];
            Class<?> iface = loadOrNull(Type.getReturnType(indy.desc).getInternalName());
            if (impl.getName().startsWith("lambda$")) {
                s.push(new Closure(impl, List.of(args), iface, indy.name));
                return;
            }
            if (Arrays.stream(args).allMatch(a -> a instanceof Concrete)) {
                Object real = realLambda(f, indy, args, site);
                if (callsTasks(impl, 0)) {
                    durableRefs.put(real, impl.getName()); // the SDK may read it (child, startWorkflow); code may not run it
                }
                s.push(new Concrete(real));
                return;
            }
            s.push(new Closure(impl, List.of(args), iface, indy.name));
            return;
        }
        s.push(owed(s, new Sym(new Expr.Tainted("a dynamic call (" + simple(bsm) + ")", site),
                typeOf(Type.getReturnType(indy.desc).getDescriptor()), true), site));
    }

    /** Method references, made for real, to methods that call tasks: what each names. */
    private final Map<Object, String> durableRefs = new IdentityHashMap<>();

    /**
     * Whether a method calls a task: it is a {@code @WorkerTask} method, a workflow, the SDK's, or
     * its code calls one (a few levels deep).
     */
    private boolean callsTasks(Handle h, int depth) {
        if (depth > 4 || h.getOwner().startsWith("java/")) {
            return false;
        }
        if (h.getOwner().replace('/', '.').startsWith(SDK_PACKAGE) && !h.getOwner().contains("/internal/")) {
            return true;
        }
        Class<?> owner = loadOrNull(h.getOwner());
        if (owner == null) {
            return false;
        }
        for (Method m : owner.getMethods()) {
            if (m.getName().equals(h.getName()) && (m.isAnnotationPresent(com.netflix.conductor.sdk.workflow.task.WorkerTask.class)
                    || m.isAnnotationPresent(org.conductoross.conductor.sdk.Workflow.class))) {
                return true;
            }
        }
        try {
            MethodNode node = methodNode(owner, h.getName(), h.getDesc());
            for (AbstractInsnNode insn : node.instructions) {
                if (insn instanceof MethodInsnNode mi && callsTasks(new Handle(Opcodes.H_INVOKEVIRTUAL, mi.owner, mi.name, mi.desc,
                        mi.itf), depth + 1)) {
                    return true;
                }
                if (insn instanceof InvokeDynamicInsnNode indy && indy.bsmArgs.length > 1 && indy.bsmArgs[1] instanceof Handle inner
                        && callsTasks(inner, depth + 1)) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            return false; // no code to read (an interface's, a native method)
        }
        return false;
    }

    /** A method reference, made for real: the SDK reads which method it names. */
    private Object realLambda(Frame f, InvokeDynamicInsnNode indy, Value[] args, String site) {
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(f.owner, MethodHandles.lookup());
            ClassLoader loader = f.owner.getClassLoader();
            MethodType invokedType = MethodType.fromMethodDescriptorString(indy.desc, loader);
            Object[] bsmArgs = new Object[indy.bsmArgs.length];
            for (int i = 0; i < bsmArgs.length; i++) {
                bsmArgs[i] = bsmArg(lookup, indy.bsmArgs[i], loader);
            }
            CallSite cs;
            if (indy.bsm.getName().equals("altMetafactory")) {
                cs = LambdaMetafactory.altMetafactory(lookup, indy.name, invokedType, bsmArgs);
            } else {
                cs = LambdaMetafactory.metafactory(lookup, indy.name, invokedType, (MethodType) bsmArgs[0],
                        (MethodHandle) bsmArgs[1], (MethodType) bsmArgs[2]);
            }
            Object[] real = new Object[args.length];
            Type[] types = Type.getArgumentTypes(indy.desc);
            for (int i = 0; i < args.length; i++) {
                real[i] = toJava(((Concrete) args[i]).value(), loadType(types[i]));
            }
            return cs.getTarget().invokeWithArguments(real);
        } catch (Throwable t) {
            throw new Refused(site, "cannot make the method reference " + ((Handle) indy.bsmArgs[1]).getName() + " (" + t + ")", null);
        }
    }

    private Object bsmArg(MethodHandles.Lookup lookup, Object arg, ClassLoader loader) throws ReflectiveOperationException {
        if (arg instanceof Type t) {
            return t.getSort() == Type.METHOD ? MethodType.fromMethodDescriptorString(t.getDescriptor(), loader) : loadType(t);
        }
        if (arg instanceof Handle h) {
            Class<?> owner = load(h.getOwner());
            MethodType type = MethodType.fromMethodDescriptorString(h.getDesc(), loader);
            return switch (h.getTag()) {
                case Opcodes.H_INVOKESTATIC -> lookup.findStatic(owner, h.getName(), type);
                case Opcodes.H_INVOKEVIRTUAL, Opcodes.H_INVOKEINTERFACE -> lookup.findVirtual(owner, h.getName(), type);
                case Opcodes.H_INVOKESPECIAL -> lookup.findSpecial(owner, h.getName(), type, lookup.lookupClass());
                case Opcodes.H_NEWINVOKESPECIAL -> lookup.findConstructor(owner, type);
                default -> throw new IllegalStateException("handle kind " + h.getTag());
            };
        }
        return arg;
    }

    private Value concat(String recipe, Object[] constants, Value[] args, Type[] types, String site) {
        List<Object> parts = new ArrayList<>();
        StringBuilder lit = new StringBuilder();
        int a = 0;
        int c = 0;
        boolean allConcrete = true;
        // whether the server's template would write it as Java does: not when a value is text (a
        // template unescapes any $${ in what it substituted), nor when a $ comes just before a
        // value ($${ is the template's escape)
        boolean asTemplate = true;
        for (char ch : recipe.toCharArray()) {
            if (ch == '\u0001') {
                Value v = args[a];
                Type t = types[a++];
                if (v instanceof Concrete cv) {
                    lit.append(String.valueOf(toJava(cv.value(), loadType(t))));
                } else {
                    allConcrete = false;
                    if (lit.length() > 0) {
                        parts.add(lit.toString());
                        if (lit.charAt(lit.length() - 1) == '$') {
                            asTemplate = false;
                        }
                        lit.setLength(0);
                    }
                    Expr e = textValue(v, t, site);
                    if (!(e instanceof Expr.Tainted) && carriesText(v, t)) {
                        if (textInside(v)) {
                            e = new Expr.Tainted("writes a collection of text into text", site);
                        } else {
                            asTemplate = false;
                        }
                    }
                    parts.add(e);
                }
            } else if (ch == '\u0002') {
                lit.append(constants[c++]);
            } else {
                lit.append(ch);
            }
        }
        if (lit.length() > 0) {
            parts.add(lit.toString());
        }
        if (allConcrete) {
            return new Concrete(parts.isEmpty() ? "" : String.join("", parts.stream().map(String::valueOf).toList()));
        }
        Expr.Tmpl tmpl = new Expr.Tmpl(parts);
        Expr.Tainted t = Expr.taint(tmpl);
        if (t != null) {
            return new Sym(t, String.class, false);
        }
        if (asTemplate && parts.size() > 1) {
            return new Sym(tmpl, String.class, false);
        }
        // made in JavaScript, as Java concatenates: also "" + x alone, which as a template that is
        // one ${...} would be the value itself, raw (a null stays null, a number a number)
        JsNode node = null;
        for (Object part : parts) {
            JsNode p = part instanceof String str ? new JsNode.Const(str)
                    : part instanceof Expr.Js js ? js.node()
                    : new JsNode.Call("str", List.of(new JsNode.Bind((Expr) part)));
            node = node == null ? p : new JsNode.Op("+", node, p);
        }
        return new Sym(new Expr.Js(node), String.class, false);
    }

    /** Whether a value written into text is itself text, which may hold $${. */
    private boolean carriesText(Value v, Type t) {
        Class<?> raw = v instanceof Sym s && rawOf(s.type()) != Object.class ? rawOf(s.type()) : loadType(t);
        return !(raw.isPrimitive() || Number.class.isAssignableFrom(raw) || raw == Boolean.class || raw == Character.class
                || raw.isEnum());
    }

    /** A list or map whose elements are text: JavaScript writes it unlike Java, a template may unescape it. */
    private boolean textInside(Value v) {
        return v instanceof Sym s && (List.class.isAssignableFrom(rawOf(s.type())) || Map.class.isAssignableFrom(rawOf(s.type())));
    }

    /** A value written into text: the server's text where it is Java's, else Java's alone. */
    private Expr textValue(Value v, Type t, String site) {
        if (v instanceof Sym s) {
            Expr.Tainted taint = Expr.taint(s.expr());
            if (taint != null) {
                return taint;
            }
            Sym typed = rawOf(s.type()) == Object.class && t.getSort() != Type.OBJECT ? new Sym(s.expr(), loadType(t), s.nullable()) : s;
            if (!templateSafe(typed)) {
                return new Expr.Tainted("writes a " + rawOf(typed.type()).getSimpleName() + " into text", site);
            }
            if (s.expr() instanceof Expr.Js js) {
                // javac computes a boolean as 1 or 0 and a char as its code: the text is Java's
                String fn = t.getSort() == Type.BOOLEAN ? "zstr" : t.getSort() == Type.CHAR ? "cstr" : "str";
                return new Expr.Js(new JsNode.Call(fn, List.of(js.node())));
            }
            return s.expr();
        }
        return new Expr.Tainted("writes an object into text", site);
    }

    // ------------------------------------------------------------------ values and types

    /**
     * A value passed where Java's type is boolean: javac computes a condition's value as 1 or 0,
     * and a boolean local that arms set to true and false meets in a workflow variable holding 1
     * or 0; as JSON either would be a number where Java passes true or false.
     */
    private Value asJava(Value v, Type t) {
        if (t.getSort() != Type.BOOLEAN || !(v instanceof Sym s)) {
            return v;
        }
        if (s.expr() instanceof Expr.Js js) {
            return isBoolean(js.node()) ? v : new Sym(new Expr.Js(new JsNode.Call("z", List.of(js.node()))), boolean.class, false);
        }
        if (intLike(s)) {
            // Java passes nothing but 1 or 0 where it types a boolean: the JVM's int for it
            return new Sym(new Expr.Js(new JsNode.Call("z", List.of(new JsNode.Bind(s.expr())))), boolean.class, false);
        }
        return v;
    }

    /** A value the server holds as the JVM's int: arms that set a boolean or char to constants meet in one. */
    private static boolean intLike(Sym s) {
        Class<?> raw = rawOf(s.type());
        return !(s.expr() instanceof Expr.Js) && (raw == int.class || raw == Integer.class);
    }

    /**
     * A char as the server holds it, the character, where the JVM and the compiled JavaScript keep
     * its code, for a value Java types as char or Character. A char read from outside (a task's
     * output) is the character already.
     */
    private Value charOutIfChar(Value v, java.lang.reflect.Type type) {
        return type == char.class || type == Character.class ? charOut(v) : v;
    }

    private Value charOut(Value v) {
        if (taintOf(v) != null) { // computed by Java, which passes the character itself
            return v;
        }
        if (v instanceof Concrete c && c.value() instanceof Integer i) {
            return new Concrete((char) i.intValue());
        }
        if (v instanceof Sym s && s.expr() instanceof Expr.Js js) {
            return new Sym(new Expr.Js(new JsNode.Call("cstr", List.of(js.node()))), String.class, s.nullable());
        }
        if (v instanceof Sym s && intLike(s)) {
            return new Sym(new Expr.Js(new JsNode.Call("cstr", List.of(new JsNode.Bind(s.expr())))), String.class, s.nullable());
        }
        return v;
    }

    private static boolean isBoolean(JsNode n) {
        return switch (n) {
            case JsNode.Op o -> Set.of("===", "!==", "<", ">", "<=", ">=", "&&", "||").contains(o.op());
            case JsNode.Not x -> true;
            case JsNode.Call c -> Set.of("z", "eq", "oeq", "seq", "starts", "ends", "has").contains(c.fn());
            case JsNode.Cond c -> isBoolean(c.a()) && isBoolean(c.b());
            case JsNode.Const c -> c.value() instanceof Boolean;
            default -> false;
        };
    }

    /** The JavaScript that reads a value. */
    JsNode jsOf(Value v) {
        return switch (v) {
            case Concrete c -> new JsNode.Const(c.value() instanceof Enum<?> e ? String.valueOf(Json.plain(e)) : c.value());
            case Sym s -> {
                if (s.expr() instanceof Expr.Js js) {
                    yield js.node();
                }
                Class<?> raw = rawOf(s.type());
                JsNode bound = new JsNode.Bind(s.expr());
                if (raw == double.class || raw == Double.class || raw == float.class || raw == Float.class) {
                    // NaN and the infinities are written as text ("NaN"): a number again for JavaScript
                    yield new JsNode.Call("num", List.of(bound));
                }
                yield raw == char.class || raw == Character.class ? new JsNode.Call("chr", List.of(bound)) : bound;
            }
            default -> new JsNode.Const(null);
        };
    }

    JsNode jsInt(Value v) {
        if (v instanceof Concrete c && c.value() instanceof Number n) {
            return new JsNode.Const(n.intValue());
        }
        return jsOf(v);
    }

    /**
     * A JavaScript value of the values it reads; Java's when one of them is. A value that can fail
     * (a division by zero, a null dereferenced) is checked where Java computes it, before any later
     * step runs: Java would have thrown there.
     */
    Value js(JsNode node, Class<?> type, Value... inputs) {
        for (Value in : inputs) {
            if (taintOf(in) != null) {
                return new Sym(taintOf(in), type, false);
            }
        }
        if (current != null && canFail(node)) {
            current.guards.add(node);
        }
        return new Sym(new Expr.Js(node), type, false);
    }

    private Value retype(Value v, Class<?> type) {
        return v instanceof Sym s ? new Sym(s.expr(), type, s.nullable()) : v;
    }

    /** Switch keys that are an enum's ordinals: the constants, to label the cases with. */
    private final Map<JsNode, Object[]> ordinals = new IdentityHashMap<>();

    private JsNode ordinal(Class<?> enumType, Sym v) {
        Object[] constants = enumType.getEnumConstants();
        JsNode node = ordinalChain(constants, v);
        ordinals.put(node, constants);
        return node;
    }

    private JsNode ordinalChain(Object[] constants, Sym v) {
        JsNode out = new JsNode.Call("fail", List.of());
        JsNode read = new JsNode.Call("nn", List.of(jsOf(v)));
        for (int i = constants.length - 1; i >= 0; i--) {
            out = new JsNode.Cond(new JsNode.Op("===", read, new JsNode.Const(String.valueOf(Json.plain(constants[i])))),
                    new JsNode.Const(i), out);
        }
        return out;
    }

    static Expr.Tainted taintOf(Value v) {
        if (v instanceof Sym s) {
            return Expr.taint(s.expr());
        }
        if (v instanceof Fresh fr) {
            for (Value x : fr.map ? fr.entries.values() : fr.items) {
                if (taintOf(x) != null) {
                    return taintOf(x);
                }
            }
        }
        return null;
    }

    private static Boolean knownNull(Value v) {
        return switch (v) {
            case Concrete c -> c.value() == null;
            case Sym s -> s.expr() instanceof Expr.Lit l ? l.value() == null
                    : s.nullable() ? null : Boolean.FALSE;
            default -> Boolean.FALSE;
        };
    }

    private static boolean isBoolean(Value v) {
        if (v instanceof Sym s) {
            Class<?> raw = rawOf(s.type());
            return raw == boolean.class || raw == Boolean.class;
        }
        return false;
    }

    /** A number, string, boolean or enum: something JavaScript can hold exactly as Java does. */
    boolean scalar(Value v) {
        if (v instanceof Concrete c) {
            Object x = c.value();
            return x == null || x instanceof String || x instanceof Integer || x instanceof Boolean || x instanceof Double
                    || x instanceof Short || x instanceof Byte || x instanceof Character || x instanceof Enum<?>;
        }
        if (v instanceof Sym s) {
            Class<?> raw = rawOf(s.type());
            return raw == String.class || raw == int.class || raw == Integer.class || raw == boolean.class || raw == Boolean.class
                    || raw == double.class || raw == Double.class || raw == short.class || raw == byte.class || raw == char.class
                    || raw == Character.class || raw.isEnum() && plainEnum(raw);
        }
        return false;
    }

    static int intOf(Object v) {
        if (v instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (v instanceof Character c) {
            return c;
        }
        return ((Number) v).intValue();
    }

    private static int category(Value v) {
        if (v instanceof Concrete c) {
            return c.value() instanceof Long || c.value() instanceof Double ? 2 : 1;
        }
        if (v instanceof Sym s) {
            Class<?> raw = rawOf(s.type());
            return raw == long.class || raw == double.class ? 2 : 1;
        }
        return 1;
    }

    /** A JVM value as the Java type a method takes: the JVM keeps booleans and chars as ints. */
    static Object toJava(Object v, Class<?> type) {
        if (v instanceof Integer i) {
            if (type == boolean.class || type == Boolean.class) {
                return i != 0;
            }
            if (type == char.class || type == Character.class) {
                return (char) i.intValue();
            }
            if (type == short.class || type == Short.class) {
                return i.shortValue();
            }
            if (type == byte.class || type == Byte.class) {
                return i.byteValue();
            }
        }
        return v;
    }

    /** A Java result as the JVM holds it, or the value a marker stands for. */
    Value fromJava(Object v, Type ret) {
        if (v instanceof String s && Markers.PATTERN.matcher(s).find()) {
            Matcher m = Markers.PATTERN.matcher(s);
            if (m.matches()) {
                return markers.value(s);
            }
            throw new Refused(frame == null ? null : frame.site(framePc), "a value known at run time was changed by the SDK", null);
        }
        int sort = ret == null ? Type.OBJECT : ret.getSort();
        if (v instanceof Boolean b && sort == Type.BOOLEAN) {
            return new Concrete(b ? 1 : 0);
        }
        if (v instanceof Character c && sort == Type.CHAR) {
            return new Concrete((int) c);
        }
        if (v instanceof Number n && (sort == Type.SHORT || sort == Type.BYTE)) {
            return new Concrete(n.intValue());
        }
        return new Concrete(v);
    }

    static Class<?> rawOf(java.lang.reflect.Type t) {
        if (t instanceof Class<?> c) {
            return c;
        }
        if (t instanceof ParameterizedType p) {
            return (Class<?>) p.getRawType();
        }
        return Object.class;
    }

    private java.lang.reflect.Type typeOf(Value v) {
        return switch (v) {
            case Sym s -> s.type();
            case Concrete c -> c.value() == null ? Object.class : c.value().getClass();
            case Fresh fr -> fr.javaType;
            default -> Object.class;
        };
    }

    private static java.lang.reflect.Type common(java.lang.reflect.Type a, java.lang.reflect.Type b) {
        return a.equals(b) ? a : Object.class;
    }

    private Class<?> typeOf(String descriptor) {
        return loadType(Type.getType(descriptor));
    }

    Class<?> loadType(Type t) {
        return switch (t.getSort()) {
            case Type.BOOLEAN -> boolean.class;
            case Type.CHAR -> char.class;
            case Type.BYTE -> byte.class;
            case Type.SHORT -> short.class;
            case Type.INT -> int.class;
            case Type.FLOAT -> float.class;
            case Type.LONG -> long.class;
            case Type.DOUBLE -> double.class;
            case Type.VOID -> void.class;
            default -> {
                Class<?> c = loadOrNull(t.getSort() == Type.ARRAY ? t.getDescriptor().replace('/', '.') : t.getInternalName());
                yield c == null ? Object.class : c;
            }
        };
    }

    Class<?> loadOrNull(String internalName) {
        try {
            String name = internalName.startsWith("[") ? internalName : internalName.replace('/', '.');
            return Class.forName(name, false, spec.type.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    private Class<?> load(String internalName) {
        Class<?> c = loadOrNull(internalName);
        if (c == null) {
            throw new IllegalStateException("cannot load " + internalName);
        }
        return c;
    }

    static String simple(String internalName) {
        return internalName.substring(internalName.lastIndexOf('/') + 1);
    }

    /** A record that holds exactly what it is given: no logic, no Jackson annotation but names. */
    boolean plainRecord(Class<?> type) {
        return plainRecords.computeIfAbsent(type, t -> {
            if (jacksonAnnotated(t)) {
                return false;
            }
            for (RecordComponent rc : t.getRecordComponents()) {
                if (jacksonAnnotated(rc) || jacksonAnnotated(rc.getAccessor())) {
                    return false;
                }
            }
            try {
                ClassNode node = classNode(t);
                for (MethodNode m : node.methods) {
                    if (m.name.equals("<init>") && isCanonical(t, m.desc) && !trivialConstructor(m)) {
                        return false;
                    }
                    for (RecordComponent rc : t.getRecordComponents()) {
                        if (m.name.equals(rc.getName()) && m.desc.equals(Type.getMethodDescriptor(rc.getAccessor()))
                                && !trivialAccessor(m)) {
                            return false;
                        }
                    }
                }
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        });
    }

    private static boolean isCanonical(Class<?> record, String desc) {
        Class<?>[] types = Arrays.stream(record.getRecordComponents()).map(RecordComponent::getType).toArray(Class<?>[]::new);
        return desc.equals(MethodType.methodType(void.class, types).toMethodDescriptorString());
    }

    private static boolean jacksonAnnotated(java.lang.reflect.AnnotatedElement e) {
        for (var a : e.getAnnotations()) {
            String n = a.annotationType().getName();
            // Jackson 3 keeps its core annotations in com.fasterxml.jackson.annotation; the databind ones
            // (@JsonSerialize, @JsonDeserialize, @JsonNaming) are in tools.jackson.databind.annotation
            if ((n.startsWith("com.fasterxml.jackson.") || n.startsWith("tools.jackson."))
                    && !n.equals("com.fasterxml.jackson.annotation.JsonProperty")) {
                return true;
            }
        }
        return false;
    }

    private static boolean trivialConstructor(MethodNode m) {
        for (AbstractInsnNode i : m.instructions) {
            int op = i.getOpcode();
            if (op < 0 || op == Opcodes.ALOAD || op == Opcodes.ILOAD || op == Opcodes.LLOAD || op == Opcodes.FLOAD
                    || op == Opcodes.DLOAD || op == Opcodes.PUTFIELD || op == Opcodes.RETURN
                    || op == Opcodes.INVOKESPECIAL && ((MethodInsnNode) i).owner.equals("java/lang/Record")) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static boolean trivialAccessor(MethodNode m) {
        for (AbstractInsnNode i : m.instructions) {
            int op = i.getOpcode();
            if (op < 0 || op == Opcodes.ALOAD || op == Opcodes.GETFIELD || op >= Opcodes.IRETURN && op <= Opcodes.ARETURN) {
                continue;
            }
            return false;
        }
        return true;
    }

    /** An enum written by its name: no Jackson annotation on it or its constants. */
    static boolean plainEnum(Class<?> type) {
        if (jacksonAnnotated(type)) {
            return false;
        }
        for (var f : type.getDeclaredFields()) {
            if (f.isEnumConstant() && jacksonAnnotated(f)) {
                return false;
            }
        }
        for (var m : type.getDeclaredMethods()) {
            if (jacksonAnnotated(m)) {
                return false;
            }
        }
        return true;
    }

    /** The names the SDK's encoder writes for a type's properties. */
    static List<String> jsonProperties(Class<?> type) {
        List<String> names = new ArrayList<>();
        Json.serializedProperties(Json.MAPPER.constructType(type)).forEach(p -> {
            if (p.couldSerialize()) {
                names.add(p.getName());
            }
        });
        return names;
    }

    private Method workerMethod(Class<?> stubClass, MethodInsnNode mi) {
        for (Class<?> c = stubClass.getSuperclass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(mi.name) && Type.getMethodDescriptor(m).equals(mi.desc)
                        && m.isAnnotationPresent(com.netflix.conductor.sdk.workflow.task.WorkerTask.class)) {
                    return m;
                }
            }
        }
        Class<?> owner = loadOrNull(mi.owner);
        if (owner != null) {
            Method m = MethodRefs.method(owner.getClassLoader(), new Handle(Opcodes.H_INVOKEVIRTUAL, mi.owner, mi.name, mi.desc, mi.itf));
            if (m != null && m.isAnnotationPresent(com.netflix.conductor.sdk.workflow.task.WorkerTask.class)) {
                return m;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ bytecode

    MethodNode methodNode(Class<?> owner, String name, String desc) {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            ClassNode node = classNode(c);
            for (MethodNode m : node.methods) {
                if (m.name.equals(name) && m.desc.equals(desc)) {
                    return m;
                }
            }
        }
        throw new IllegalStateException("no method " + name + desc + " in " + owner.getName());
    }

    ClassNode classNode(Class<?> c) {
        return classes.computeIfAbsent(c.getName(), n -> {
            ClassNode node = new ClassNode();
            new ClassReader(classBytes(c)).accept(node, ClassReader.SKIP_FRAMES);
            return node;
        });
    }

    private final Map<String, byte[]> bytecode = new HashMap<>();

    byte[] classBytes(Class<?> c) {
        return bytecode.computeIfAbsent(c.getName(), n -> {
            String resource = c.getName().replace('.', '/') + ".class";
            ClassLoader loader = c.getClassLoader() == null ? ClassLoader.getSystemClassLoader() : c.getClassLoader();
            try (InputStream in = loader.getResourceAsStream(resource)) {
                if (in == null) {
                    throw new IllegalStateException("cannot read the bytecode of " + c.getName());
                }
                return in.readAllBytes();
            } catch (IOException e) {
                throw new IllegalStateException("cannot read the bytecode of " + c.getName(), e);
            }
        });
    }

    Refused refuse(Frame f, int pc, String reason, String suggestion) {
        return new Refused(f.site(pc), reason, suggestion);
    }

    /** The name a decision is drawn with: from what its condition reads. */
    private String decisionName(Frame f, int pc) {
        AbstractInsnNode insn = f.code.get(pc);
        String prefix = insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode ? "switch" : "if";
        for (int i = pc - 1; i >= 0 && i >= pc - 12; i--) {
            AbstractInsnNode x = f.code.get(i);
            if (x instanceof MethodInsnNode mi && !mi.name.equals("ordinal") && !mi.name.equals("hashCode")
                    && !mi.name.startsWith("<")) {
                return prefix + "_" + mi.name;
            }
            if (x instanceof FieldInsnNode fi && !fi.name.startsWith("$")) {
                return prefix + "_" + fi.name;
            }
            if (x instanceof VarInsnNode v && v.getOpcode() >= Opcodes.ILOAD && v.getOpcode() <= Opcodes.ALOAD
                    && f.node.localVariables != null) {
                for (LocalVariableNode lv : f.node.localVariables) {
                    if (lv.index == v.var && f.code.indexOf(lv.start) <= i && i <= f.code.indexOf(lv.end) && !lv.name.equals("this")) {
                        return prefix + "_" + lv.name;
                    }
                }
            }
            if (x instanceof org.objectweb.asm.tree.LineNumberNode) {
                break;
            }
        }
        return prefix + "_line" + f.flow.line(pc);
    }

}
