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
import java.util.concurrent.Future;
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
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Reads a workflow method's bytecode and writes the definition the server runs instead of the code.
 *
 * <p>Every path through the method is read; nothing the workflow's author wrote is run. Values
 * are {@link Value}s: constants, which are computed now (only operations known to be pure, and the
 * SDK's own builders); values the server reads at run time ({@link Sym}); and values only Java can
 * compute ({@link Expr.Tainted}). A call becomes a task; a decision on run-time values becomes a
 * SWITCH; branches started with async become a fork, a fanOut a dynamic fork and a forEach a loop;
 * values that differ where paths meet are read through a workflow variable that names where to
 * read them.
 *
 * <p>The language is closed: the definition holds no task that runs the workflow's Java, so what
 * only Java could compute (a call outside the short list the server has a form for, state that
 * changes, a loop or a try the running code decides) is refused, at the line that has it. A
 * method that compiles runs on the server alone.
 */
final class Evaluator {

    static final String SDK_PACKAGE = "org.conductoross.conductor.sdk.";
    private static final String CONDUCTOR = "org/conductoross/conductor/sdk/Conductor";
    private static final int STEP_BUDGET = 500_000;
    private static final int PATH_BUDGET = 256;

    final WorkflowSpec spec;
    final Object instance;
    final Graph graph = new Graph();
    final Markers markers = new Markers();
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
    /** Where the instruction being read is, for the SDK's callbacks. */
    String siteNow() {
        return frame == null ? null : frame.site(framePc);
    }

    Evaluator(WorkflowSpec spec, Object instance, Language language) {
        this.spec = spec;
        this.instance = instance;
        this.language = language;
    }

    // ------------------------------------------------------------------ the specification

    /** The specification of the language: what this compiler may accept. */
    final Language language;

    /** The entries of the specification this workflow's code was admitted by. */
    final Set<String> used = new java.util.TreeSet<>();

    /** Of those, the JDK calls written for the server: made on run-time values, not computed here on constants. */
    final Set<String> translated = new java.util.TreeSet<>();

    static final String NOT_IN_LANGUAGE = "docs/compiled-workflows-java.md lists what a compiled workflow may contain: "
            + "move it into a task, or keep this workflow native";

    /**
     * Records the entry of the specification that admits what the compiler is about to accept, or
     * refuses it: what no rule admits is not in the language. Every accepting path goes through here.
     */
    Language.Entry admit(Language.Entry entry, String site, String what) {
        if (entry == null) {
            throw new Refused(site, what + ", which is not in the compiled workflow language", NOT_IN_LANGUAGE);
        }
        used.add(entry.key());
        return entry;
    }

    /**
     * The refusal of an instruction no rule admits. Where the compiler knows why such code has no
     * place in a workflow (an array, a field that is set), that is the reason given.
     */
    private Refused notAdmitted(Frame f, State s, int pc, AbstractInsnNode insn) {
        int op = insn.getOpcode();
        String site = f.site(pc);
        boolean stepped = !isDecision(insn) && op != Opcodes.GOTO && op != Opcodes.ATHROW && op != Opcodes.JSR && op != Opcodes.RET
                && !(op >= Opcodes.IRETURN && op <= Opcodes.RETURN);
        if (stepped) {
            try {
                stepIn(f, s.copy(), pc, insn, false);
            } catch (Refused r) {
                return r;
            } catch (NeedsJava nj) {
                return outside(nj, site);
            } catch (RuntimeException e) {
                // no reason of its own: the one below
            }
        }
        String name = Language.name(op);
        String what = name.equals("INSTANCEOF") ? "tests a value's class (instanceof)"
                : name.equals("RETURN") ? "returns nothing (a void method)"
                : name.startsWith("F") || name.endsWith("2F") ? "computes with a float (the JVM instruction " + name + ")"
                : "uses the JVM instruction " + name;
        return new Refused(site, what + ", which is not in the compiled workflow language", NOT_IN_LANGUAGE);
    }

    // ------------------------------------------------------------------ results

    /** What reading a method's code ended with. */
    sealed interface Result {}

    /** Reached the stop instruction in this state. */
    record Reached(State state) implements Result {}

    /** Ended the workflow on every path: returned or threw. */
    record Ended() implements Result {}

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

        /** The method's first line: where what happens before its first instruction is told to be. */
        String entry() {
            for (AbstractInsnNode insn : code) {
                if (insn instanceof org.objectweb.asm.tree.LineNumberNode line) {
                    return simple + "." + node.name + ":" + line.line;
                }
            }
            return site(0);
        }

    }

    /** The operand stack, the locals, and what this path has done so far. */
    static final class State {
        final Value[] locals;
        final ArrayList<Value> stack = new ArrayList<>();
        /**
         * The checks this path owes before its next step: where Java would have thrown already
         * (a null dereferenced, a division by zero), each with the line it is made for.
         */
        final LinkedHashSet<JsNode> guards = new LinkedHashSet<>();

        State(int maxLocals) {
            this.locals = new Value[Math.max(maxLocals, 1)];
        }

        State copy() {
            State s = new State(locals.length);
            System.arraycopy(locals, 0, s.locals, 0, locals.length);
            s.stack.addAll(stack);
            s.guards.addAll(guards);
            return s;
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
        // the input has the shape of the parameters' types, or the workflow fails before its first step
        Inbound check = new Inbound(this, f.entry());
        for (int i = 0; i < raw.length; i++) {
            Expr.Path path = whole ? inputRoot : inputRoot.field(names[i]);
            if (Inbound.typed(types[i])) {
                check.add(path, types[i]);
            }
            s.locals[slot] = new Sym(path, types[i], !whole && !raw[i].isPrimitive());
            slot += raw[i] == long.class || raw[i] == double.class ? 2 : 1;
        }
        if (!check.isEmpty()) {
            out.add(checked(graph.alloc("check_input"), check, f.entry()));
        }
        outs.push(out);
        try {
            run(f, s, 0, Flow.EXIT);
        } finally {
            outs.pop();
        }
        for (Branch<?> branch : started) {
            if (!branch.joined) {
                throw new Refused(branch.site, "starts a branch with async that join never waits for", ASYNC_THEN_JOIN);
            }
        }
        finishOutput(out);
        return out;
    }

    /**
     * A SWITCH that lets the workflow go on when the values it checks have the shapes of their
     * types, and fails it with what is wrong otherwise.
     */
    private Map<String, Object> checked(String ref, Inbound check, String site) {
        Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
        cases.put(JsNode.OK, new ArrayList<>());
        return graph.decision(ref, check.program(), check.script.bindings, cases, failWith(ref, site), site);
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
                throw refuse(f, pc, "a try block (try, catch, finally, try-with-resources), which has no form on the server yet",
                        "let a task that fails fail the workflow, or keep this workflow native");
            }
            Language.Entry admitted = language.instruction(op);
            if (admitted == null) {
                throw notAdmitted(f, s, pc, insn);
            }
            used.add(admitted.key());
            if (isDecision(insn)) {
                Cond c = condition(f, s.copy(), insn);
                if (c.taken >= 0) {
                    popOperands(s, insn);
                    pc = c.taken;
                    continue;
                }
                if (f.flow.inLoop(pc)) {
                    throw refuse(f, pc, "a loop that ends on a value known only when the workflow runs",
                            "loop a fixed number of times, loop inside a task, or keep this workflow native");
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
                throw outside(nj, f.site(pc));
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
            throw outside(nj, site);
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
            throw new Refused(site, "throws an exception the compiler did not see made (a caught one, or one from other code)",
                    "throw a new JDK or SDK exception here: throw new IllegalStateException(\"why\")");
        } catch (NeedsJava nj) {
            throw outside(nj, site);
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
                if (t != null) {
                    return tainted(t);
                }
                throw refuse(f, f.code.indexOf(insn), "compares two objects with == or !=, which Java answers by identity",
                        "use equals for text; == compares numbers, booleans, enum constants and null");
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

    record Test(JsNode cond, DNode yes, DNode no, String site) implements DNode {}

    record Multi(JsNode key, int[] keys, DNode[] targets, DNode dflt, String site) implements DNode {}

    record Leaf(int pc, State state, int[] id) implements DNode {}

    /** A test on a value the server cannot read: the decision is refused. */
    record Unreadable(Expr.Tainted why) implements DNode {}

    private Decided decide(Frame f, State s, int pc) {
        String name = decisionName(f, pc);
        int[] leafCount = {0};
        int[] paths = {0};
        DNode tree = explore(f, s.copy(), pc, leafCount, paths);
        // the checks this path owes are made before the decision. The last ones it owes are often
        // the decision's own first test (if (name.isEmpty()): the test runs first and fails as the
        // check would, so they are not made twice
        JsNode first = tree instanceof Test t ? t.cond() : tree instanceof Multi m ? m.key() : null;
        List<JsNode> owed = new ArrayList<>(s.guards);
        for (int i = owed.size() - 1; i >= 0 && first != null && evaluates(first, owed.get(i)); i--) {
            s.guards.remove(owed.get(i));
        }
        flushGuards(f, s, pc);
        Unreadable unreadable = firstUnreadable(tree);
        if (unreadable != null) {
            throw new Refused(unreadable.why().site() != null ? unreadable.why().site() : f.site(pc), "decides on " + unreadable.why().why(),
                    SUGGEST_TASK);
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
        // a test that fails where Java throws answers the reason instead of a case: the default takes it
        List<Map<String, Object>> failed = canFail(tree) || checks ? failWith(ref, site) : new ArrayList<>();
        out().add(graph.decision(ref, JsNode.program(body), script.bindings, cases, failed, site));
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
            if (language.instruction(op) == null) {
                // not in the language: the path ends before it, and the arm that runs it refuses it
                return new Leaf(pc, s, new int[] {leaves[0]++});
            }
            used.add(language.instruction(op).key());
            if (isDecision(insn)) {
                Cond c = condition(f, s, insn);
                if (c.taken >= 0) {
                    pc = c.taken;
                    continue;
                }
                if (c.tainted != null) {
                    return new Unreadable(c.tainted);
                }
                if (c.keys == null) {
                    // javac jumps on the negation of the source's condition: the fall-through is "true"
                    int target = f.code.indexOf(((JumpInsnNode) insn).label);
                    DNode yes = explore(f, s.copy(), pc + 1, leaves, paths);
                    DNode no = explore(f, s.copy(), target, leaves, paths);
                    return new Test(negate(c.js), yes, no, f.site(pc));
                }
                DNode[] targets = new DNode[c.targets.length];
                for (int i = 0; i < targets.length; i++) {
                    targets[i] = explore(f, s.copy(), c.targets[i], leaves, paths);
                }
                return new Multi(c.js, c.keys, targets, explore(f, s.copy(), c.dflt, leaves, paths), f.site(pc));
            }
            if (op == Opcodes.GOTO) {
                pc = f.code.indexOf(((JumpInsnNode) insn).label);
                continue;
            }
            if (f.flow.guarded(pc) || !pureStep(f, s, insn)) {
                return new Leaf(pc, s, new int[] {leaves[0]++});
            }
            // an instruction that is refused ends the path before it, with the state it had: the arm
            // runs it again and reports the refusal (the step may have taken its operands by then)
            State before = s.copy();
            try {
                step(f, s, pc, insn, true);
            } catch (Refused | NeedsJava e) {
                return new Leaf(pc, before, new int[] {leaves[0]++});
            }
            pc++;
        }
    }

    private static JsNode negate(JsNode js) {
        return js instanceof JsNode.Not n ? n.a() : new JsNode.Not(js);
    }

    private static Unreadable firstUnreadable(DNode n) {
        return switch (n) {
            case Unreadable g -> g;
            case Test t -> firstUnreadable(t.yes()) != null ? firstUnreadable(t.yes()) : firstUnreadable(t.no());
            case Multi m -> {
                for (DNode d : m.targets()) {
                    if (firstUnreadable(d) != null) {
                        yield firstUnreadable(d);
                    }
                }
                yield firstUnreadable(m.dflt());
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
            case Unreadable g -> {}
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
        Set<String> seen = new java.util.HashSet<>();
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
            case Test t -> JsNode.at(t.site()) + "if (" + script.js(t.cond()) + ") { " + render(t.yes(), script, keyOf, checksOf)
                    + " } else { " + render(t.no(), script, keyOf, checksOf) + " }";
            case Multi m -> {
                StringBuilder sb = new StringBuilder(JsNode.at(m.site()) + "switch (" + script.js(m.key()) + ") {");
                for (int i = 0; i < m.keys().length; i++) {
                    sb.append(" case ").append(m.keys()[i]).append(": { ")
                            .append(render(m.targets()[i], script, keyOf, checksOf)).append(" }");
                }
                sb.append(" default: { ").append(render(m.dflt(), script, keyOf, checksOf)).append(" } }");
                yield sb.toString();
            }
            case Unreadable g -> throw new IllegalStateException("an unreadable test in a decision being rendered");
        };
    }

    /** Whether evaluating the decision can fail where Java throws (a null, an index out of range). */
    private static boolean canFail(DNode n) {
        return switch (n) {
            case Leaf l -> false;
            case Test t -> canFail(t.cond()) || canFail(t.yes()) || canFail(t.no());
            case Multi m -> canFail(m.key()) || Arrays.stream(m.targets()).anyMatch(Evaluator::canFail) || canFail(m.dflt());
            case Unreadable g -> false;
        };
    }

    /** Whether evaluating {@code whole} always evaluates {@code part}: not what only one side of a choice does. */
    private static boolean evaluates(JsNode whole, JsNode part) {
        JsNode check = part instanceof JsNode.At a ? a.check() : part;
        if (whole.equals(check)) {
            return true;
        }
        return switch (whole) {
            case JsNode.Not n -> evaluates(n.a(), check);
            case JsNode.Op o -> evaluates(o.a(), check) || !o.op().equals("&&") && !o.op().equals("||") && evaluates(o.b(), check);
            case JsNode.Call c -> c.args().stream().anyMatch(x -> evaluates(x, check));
            case JsNode.Cond c -> evaluates(c.test(), check);
            case JsNode.At a -> evaluates(a.check(), check);
            default -> false;
        };
    }

    static boolean canFail(JsNode n) {
        return switch (n) {
            case JsNode.Call c -> !Set.of("all", "eq", "oeq", "dcmpl", "dcmpg", "key", "str", "z", "zstr", "cstr", "bothnull", "num", "chn").contains(c.fn())
                    || c.args().stream().anyMatch(Evaluator::canFail);
            case JsNode.Op o -> canFail(o.a()) || canFail(o.b());
            case JsNode.Not x -> canFail(x.a());
            case JsNode.Cond c -> canFail(c.test()) || canFail(c.a()) || canFail(c.b());
            case JsNode.At a -> canFail(a.check());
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
        }
        return merged;
    }

    /**
     * The checks paths that merge without a SWITCH owe, as one check that makes each path's own,
     * chosen by the decision's tests: a path that never dereferences a value never fails on it.
     */
    private void addPathChecks(State merged, DNode tree, Map<Integer, Set<JsNode>> checksOf) {
        if (checksOf.values().stream().anyMatch(c -> !c.isEmpty())) {
            merged.guards.add(pathChecks(tree, checksOf)); // each check in it names its own line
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
            case Unreadable g -> new JsNode.Const(true);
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
            case Unreadable g -> new JsNode.Const(null);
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
        for (int k = 0; k < states.size(); k++) {
            if (!sets.get(k).isEmpty()) {
                seqs.get(k).add(graph.setVariable(graph.alloc("set_paths"), sets.get(k), site));
            }
            merged.guards.addAll(states.get(k).guards);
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
        String path = "${workflow.variables." + var + "}";
        for (int k = 0; k < values.size(); k++) {
            // a double an arm computed is a computed double still, read through the variable
            if (values.get(k) instanceof Sym s && computedDouble(s)) {
                computedDoubles.add(path);
            }
            sets.get(k).put(var, pathOf(values.get(k), seqs.get(k), site));
        }
        return new Sym(new Expr.Path(path), type, nullable);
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
     * Emits the checks this path owes before its next step: Java would have thrown already, so a
     * check that fails ends the workflow there, with the exception Java throws and the line.
     */
    private void flushGuards(Frame f, State s, int pc) {
        if (s.guards.isEmpty()) {
            return;
        }
        String site = f.site(pc);
        JsNode.Script script = new JsNode.Script();
        StringBuilder body = new StringBuilder(JsNode.at(site));
        for (JsNode g : s.guards) {
            body.append(script.js(g)).append("; ");
        }
        body.append("return '").append(JsNode.OK).append("';");
        s.guards.clear();
        Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
        cases.put(JsNode.OK, new ArrayList<>());
        String ref = graph.alloc("check_null");
        out().add(graph.decision(ref, JsNode.program(body.toString()), script.bindings, cases, failWith(ref, site), site));
    }

    /** A check the path owed, made by a step already emitted on it. */
    private static void discharge(State s, JsNode check) {
        if (s != null) {
            s.guards.removeIf(g -> g.equals(check) || g instanceof JsNode.At a && a.check().equals(check));
        }
    }

    /**
     * What runs where a script answered a reason instead of a case, because Java would have thrown:
     * the workflow fails with that reason. The compiler wrote it (the exception's name, what failed,
     * the line): no host runs the code to ask the JVM for its own message.
     *
     * <p>The reason is the SWITCH's own result, which the first task of its branch cannot read: the
     * server works out that task's input before it keeps the SWITCH's output. So a step that reads
     * nothing goes first, and the TERMINATE after it reads the reason. (Only a failing run takes it.)
     */
    private List<Map<String, Object>> failWith(String ref, String site) {
        List<Map<String, Object>> arm = new ArrayList<>();
        arm.add(graph.setVariable(graph.alloc("failed"), new LinkedHashMap<>(), site));
        arm.add(graph.failed(graph.alloc("throw"), "${" + ref + ".output.evaluationResult[0]}", site));
        return arm;
    }

    static final String SUGGEST_TASK = "move it into a task, or keep this workflow native";

    /** Code outside the compiled language: refused where it is, since no host runs it. */
    static Refused outside(String site, String what) {
        return new Refused(site, what + ", which a compiled workflow cannot do: the server runs it, not Java", SUGGEST_TASK);
    }

    /** A value only Java would have, needed where the server must write or read it. */
    static Refused outside(NeedsJava nj, String site) {
        return new Refused(nj.site != null ? nj.site : site, nj.why, SUGGEST_TASK);
    }

    /** A check with the line being read: where Java would throw if it fails. */
    JsNode here(JsNode check) {
        return new JsNode.At(siteNow(), check);
    }

    private void guardNotNull(State s, Value v) {
        if (v instanceof Sym sym && sym.nullable() && taintOf(v) == null) {
            s.guards.add(here(new JsNode.Call("nn", List.of(jsOf(v)))));
        }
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

    // ------------------------------------------------------------------ calls

    /** A call: its task, emitted now, and its result, read at run time. */
    Value emitCall(Command cmd) {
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
        if (fanOutCalls != null) {
            // the body of a fanOut: its call is not made here, it is what each item's branch runs
            if (cmd.kind != Command.Kind.SIMPLE || !cmd.blocking() || Markers.PATTERN.matcher(cmd.name).find()) {
                throw new Refused(fanOutSite, "the body of fanOut calls something other than a task of your workers", FAN_OUT_BODY);
            }
            fanOutCalls.add(cmd);
            return new Sym(new Expr.Path(FAN_RESULT), cmd.resultType, true);
        }
        boolean dynamic = Markers.PATTERN.matcher(cmd.name).find();
        String ref = graph.alloc(dynamic ? (cmd.explicitRef != null && !Markers.PATTERN.matcher(cmd.explicitRef).find()
                ? cmd.explicitRef : "dynamic_task") : cmd.ref());
        Map<String, Object> entry = graph.task(cmd, ref, site);
        Object input;
        try {
            if (dynamic) {
                dynamicTask(entry, substitute(cmd.name, site));
            }
            input = substitute(entry.get("inputParameters"), site);
        } catch (NeedsJava nj) {
            throw outside(nj, site);
        }
        flushGuards(f, s, pc);
        entry.put("inputParameters", input);
        out().add(entry);
        if (!Markers.PATTERN.matcher(cmd.ref()).find()) {
            nativeBases.put(ref, cmd.ref());
        }
        if (!cmd.blocking()) {
            return new Concrete(null);
        }
        Value result = resultOf(cmd, ref);
        if (result instanceof Sym sym && sym.expr() instanceof Expr.Path where && Inbound.typed(cmd.resultType)) {
            // a native run decodes the result into its type: here the server checks it has that
            // type's shape, and fails the workflow at this step when it does not
            Inbound check = new Inbound(this, site);
            check.add(where, cmd.resultType);
            if (!check.isEmpty()) {
                out().add(checked(graph.alloc("check_" + ref), check, site));
            }
        }
        return result;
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
            // Java reads such a result as the output, or as its "result" when that is all it holds
            return new Sym(new Expr.Tainted("uses a task's result typed Object, whose place in the output only Java tells", null),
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
     * A value as a task's input holds it. A double the server computed has lost its form (3.0
     * comes back from JavaScript as 3, where Java writes 3.0), so it is written nowhere: it may be
     * compared, and no more. A double from outside that the code only passes on is read where it
     * is, as it was sent. ({@code compare} is for a value kept only to be compared later.)
     */
    Object place(Value v, String site, boolean compare) {
        v = wire(v);
        return switch (v) {
            case Concrete c when c.value() instanceof Future<?> || c.value() instanceof Future<?>[] ->
                    throw new Refused(site, "passes on a branch started with async", "join it, then pass its result: branch.resultNow()");
            case Concrete c -> Entries.escape(Json.plain(c.value()));
            case Sym s -> {
                Expr.Tainted t = Expr.taint(s.expr());
                if (t != null) {
                    throw new NeedsJava(t.why(), t.site() != null ? t.site() : site);
                }
                if (!compare && computedDouble(s)) {
                    throw new Refused(site, "passes on a double the workflow computed, which the server would write as 3 where Java"
                            + " writes 3.0", "compute it in a task; a compiled workflow can compare a double it computes, and"
                            + " pass on one it was given");
                }
                yield Expr.server(materialize(s.expr(), s.type(), site));
            }
            default -> throw new Refused(site, "a lambda or an unfinished object cannot be passed to the server", null);
        };
    }

    /** Workflow variables that hold a double the server computed: read through one, it is still computed. */
    private final Set<String> computedDoubles = new java.util.HashSet<>();

    /** A double or float the server computed (in JavaScript), not one read as it was sent. */
    private boolean computedDouble(Sym s) {
        Class<?> raw = rawOf(s.type());
        if (raw != double.class && raw != Double.class && raw != float.class && raw != Float.class) {
            return false;
        }
        return hasJs(s.expr()) || s.expr() instanceof Expr.Path p && computedDoubles.contains(p.path());
    }

    private static boolean hasJs(Expr e) {
        return e instanceof Expr.Js;
    }

    /**
     * A value as the SDK's encoder writes it. The JVM and the compiled JavaScript hold a char as its
     * code; JSON holds the character. A char the server computed is turned into its character
     * wherever it is written: in a task's input, a list, a map, a record, the output.
     */
    Value wire(Value v) {
        if (v instanceof Sym s && (rawOf(s.type()) == char.class || rawOf(s.type()) == Character.class)) {
            return charOut(v);
        }
        return v;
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
                Expr.Obj built = new Expr.Obj(fields);
                if (!nullable.containsKey(o)) {
                    yield built;
                }
                // a record with a component that may be null: the encoder leaves a null one out,
                // so the server drops the keys that are null before the record goes anywhere
                String ref = graph.alloc("record");
                out().add(graph.withoutNulls(ref, Expr.server(built), site));
                yield new Expr.Path(ref + ".output.result");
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
            cases.put(JsNode.OK, new ArrayList<>());
            String check = graph.alloc("check_value");
            out().add(graph.decision(check, JsNode.program(JsNode.at(site) + "var v = " + js + "; return '" + JsNode.OK + "';"),
                    script.bindings, cases, failWith(check, site), site));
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
                return place(markers.value(m.group()), site);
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
                throw notText(rawOf(s.type()), site);
            }
            return s.expr() instanceof Expr.Js ? materialize(s.expr(), s.type(), site) : s.expr();
        }
        throw notText(Object.class, site);
    }

    /** Text the server would not write as Java does: a double (4 for 4.0), an object, a list of text. */
    static Refused notText(Class<?> type, String site) {
        return new Refused(site, "writes a " + type.getSimpleName() + " into text, which the server does not write as Java does",
                "write only text, int, boolean, char or enum values into text, or build the text in a task");
    }

    /** Whether the server's toString of the value's JSON is Java's text for it. */
    boolean templateSafe(Sym s) {
        Class<?> raw = rawOf(s.type());
        if (s.expr() instanceof Expr.Js) {
            // an INLINE's number comes back as an integer when it is whole: only ints, strings and
            // booleans, and an enum constant, which a script holds as its name
            return raw == int.class || raw == Integer.class || raw == String.class || raw == boolean.class
                    || raw == Boolean.class || raw == short.class || raw == byte.class || raw.isEnum() && plainEnum(raw);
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
                throw new Refused(site, "switches on a value whose text the server does not write as Java does (a double, an object)",
                        "switch on text, an int, a boolean or an enum");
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
        armDepth++;
        try {
            for (Map.Entry<String, Supplier<?>> e : cases.entrySet()) {
                List<Map<String, Object>> seq = new ArrayList<>();
                Object result = compileArm(seq, e.getValue());
                results.add(result);
                arms.put(e.getKey(), seq);
                seqs.add(seq);
            }
            List<Map<String, Object>> dflt = new ArrayList<>();
            if (otherwise != null) {
                Object result = compileArm(dflt, otherwise);
                results.add(result);
                seqs.add(dflt);
            } else {
                // native fails an unmatched value with this text
                Object keyText = "switch " + name + " has no case for ${" + ref + ".output.evaluationResult[0]}";
                dflt.add(graph.failed(graph.alloc("throw"), keyText, site));
            }
            out().add(graph.decision(ref, JsNode.program(body), script.bindings, arms, dflt, site));
        } finally {
            armDepth--;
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

    // ------------------------------------------------------------------ forks and loops the server runs

    private static final String ASYNC_THEN_JOIN = "start the branches one after another, then join them all:"
            + " a = async(..); b = async(..); join(a, b)";
    private static final String FAN_OUT_BODY = "make the body one task call that is given the item and returns the task's result:"
            + " fanOut(items, item -> tasks.theTask(item))";
    /** The item and the result as the body of a fanOut sees them: never written, found again in the call the body makes. */
    private static final String FAN_ITEM = "\u0000item\u0000";
    private static final String FAN_RESULT = "\u0000result\u0000";

    /** The branches async started that join has not yet put into a fork; and every branch, to find one never joined. */
    private final List<Branch<?>> waiting = new ArrayList<>();
    private final List<Branch<?>> started = new ArrayList<>();
    /** How many checks the branches' own code owed when the last one was compiled: they are made after the join. */
    private int owed;
    /** The calls the body of a fanOut makes, while it is read: not made, they are what each item's branch runs. */
    private List<Command> fanOutCalls;
    private String fanOutSite;

    /**
     * async: the body is one lane of a FORK_JOIN, compiled here and placed by {@link #join}. Its
     * value is what the body ends with, read where the server keeps it once the join has waited.
     */
    <T> Future<T> async(Supplier<T> body) {
        Frame f = frame;
        State s = frameState;
        int pc = framePc;
        String site = f.site(pc);
        if (waiting.isEmpty()) {
            // what the code before the fork owes is checked before it
            flushGuards(f, s, pc);
        } else {
            onlyBranches(s, site);
        }
        List<Map<String, Object>> steps = new ArrayList<>();
        Object result;
        // a branch may fork too: its own branches are started and joined inside it
        List<Branch<?>> outer = new ArrayList<>(waiting);
        int outerOwed = owed;
        int guardFrom = s.guards.size();
        waiting.clear();
        armDepth++;
        try {
            result = compileArm(steps, body);
            if (!waiting.isEmpty()) {
                throw new Refused(waiting.get(0).site, "starts a branch with async that join never waits for", ASYNC_THEN_JOIN);
            }
        } finally {
            armDepth--;
            waiting.clear();
            waiting.addAll(outer);
            owed = outerOwed;
        }
        if (result == ENDED) {
            throw new Refused(site, "starts a branch that always ends the workflow", "end the workflow after join");
        }
        Branch<T> branch = new Branch<>(steps, result, out(), out().size(), site, this::siteNow);
        branch.guardFrom = guardFrom;
        branch.guardTo = s.guards.size();
        waiting.add(branch);
        started.add(branch);
        owed = s.guards.size();
        return branch;
    }

    /**
     * Between async and join the code only starts other branches: a step there would run beside
     * the branches, as a native run makes it, and a fork has no lane for it.
     */
    private void onlyBranches(State s, String site) {
        Branch<?> first = waiting.get(0);
        if (first.lane != out() || first.at != out().size() || s.guards.size() != owed) {
            throw new Refused(site, "does something else between async and join, which would run beside the branches", ASYNC_THEN_JOIN);
        }
    }

    /**
     * join: the FORK_JOIN of the branches started, and the JOIN that waits for the last step of each.
     * Every branch runs to its own end: a failure in one ends that branch, not the others. Then the
     * run fails with the failure of the branch written first, if any failed (the specification's
     * fork). On the server a branch's task that fails is optional, and the rest of its branch runs
     * only if it did not fail; a failure the branch's code reaches is kept, not ended with; and after
     * the JOIN one check reads each branch's failures, branch by branch in the order join is given
     * them (where Java takes their results), each branch's then what its code owes after its last step.
     */
    void join(List<? extends Future<?>> branches) {
        Frame f = frame;
        State s = frameState;
        int pc = framePc;
        String site = f.site(pc);
        if (waiting.isEmpty() || branches.size() != waiting.size() || !new java.util.HashSet<Object>(branches).containsAll(waiting)) {
            throw new Refused(site, "join does not name exactly the branches async started before it", ASYNC_THEN_JOIN);
        }
        onlyBranches(s, site);
        String ref = graph.alloc("fork");
        List<List<Map<String, Object>>> lanes = new ArrayList<>();
        List<String> last = new ArrayList<>();
        Map<Branch<?>, List<JsNode>> checksOf = new IdentityHashMap<>();
        // the checks the branches' code owes, in the order they were added: each branch's own are a run of them
        List<JsNode> owedChecks = new ArrayList<>(s.guards);
        for (Branch<?> branch : waiting) {
            List<JsNode> checks = new ArrayList<>();
            checksOf.put(branch, checks);
            List<Failable> failable = new ArrayList<>();
            List<Map<String, Object>> steps = toItsEnd(branch.steps, failable);
            branch.steps.clear();
            branch.steps.addAll(steps);
            if (branch.steps.isEmpty() || !failable.isEmpty()) {
                // a branch that calls nothing: the server needs a step in every lane; one that can
                // fail ends with a step that always runs, which the JOIN waits for
                branch.steps.add(graph.setVariable(graph.alloc("branch"), new LinkedHashMap<>(), branch.site));
            }
            for (Failable x : failable) {
                checks.add(x.check());
            }
            checks.addAll(owedChecks.subList(branch.guardFrom, branch.guardTo));
            lanes.add(branch.steps);
            last.add(String.valueOf(branch.steps.get(branch.steps.size() - 1).get("taskReferenceName")));
            branch.joined = true;
        }
        out().add(graph.fork(ref, lanes, site));
        out().add(graph.join(graph.alloc(ref + "_join"), last, site));
        waiting.clear();
        owed = 0;
        // the branches' failures and what their code owes, which reads their tasks: checked now
        // that they have run, in the order join is given the branches
        s.guards.clear();
        for (Future<?> branch : branches) {
            s.guards.addAll(checksOf.get((Branch<?>) branch));
        }
        flushGuards(f, s, pc);
    }

    /**
     * A step of a branch that can fail: a task, by its status, or a failure the branch's code
     * reached, by the reason a step kept for it.
     */
    private record Failable(String ref, boolean task) {

        /** Whether it did not fail: true for one that did not run. */
        JsNode ran() {
            return task ? new JsNode.Call("ran", List.of(new JsNode.Bind(new Expr.Path(ref + ".status"))))
                    : new JsNode.Call("none", List.of(new JsNode.Bind(new Expr.Path(ref + ".output.result"))));
        }

        /** The check after the join: fails the run as the failure would have, at once, outside a branch. */
        JsNode check() {
            return task ? new JsNode.Call("stepok", List.of(new JsNode.Bind(new Expr.Path(ref + ".status")),
                    new JsNode.Bind(new Expr.Path(ref + ".taskId")), new JsNode.Bind(new Expr.Path(ref + ".reasonForIncompletion"))))
                    : new JsNode.Call("thrown", List.of(new JsNode.Bind(new Expr.Path(ref + ".output.result"))));
        }
    }

    /** The steps the compiler writes that cannot fail, and those that hold steps of their own (not changed here). */
    private static final Set<String> CANNOT_FAIL = Set.of("SWITCH", "SET_VARIABLE", "INLINE", "JSON_JQ_TRANSFORM", "WAIT", "JOIN",
            "TERMINATE");
    private static final Set<String> HOLDS_STEPS = Set.of("DO_WHILE", "FORK_JOIN", "FORK_JOIN_DYNAMIC");

    /**
     * A branch's steps as they run to the branch's own end: a task that can fail is optional, a
     * failure the code reaches keeps its reason in a step instead of ending the run, and the steps
     * after either run only if it did not fail. What can fail is added to {@code failable}.
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> toItsEnd(List<Map<String, Object>> steps, List<Failable> failable) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> step = steps.get(i);
            String type = String.valueOf(step.get("type"));
            String ref = String.valueOf(step.get("taskReferenceName"));
            List<Failable> here = new ArrayList<>();
            if (type.equals("TERMINATE") && ((Map<String, Object>) step.get("inputParameters")).get("terminationStatus").equals("FAILED")) {
                Object reason = ((Map<String, Object>) step.get("inputParameters")).get("terminationReason");
                String site = (String) ((Map<String, Object>) step.get("metadata")).get("site");
                step = graph.carry(ref, reason, site);
                here.add(new Failable(ref, false));
            } else if (type.equals("SWITCH")) {
                Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
                for (Map.Entry<String, List<Map<String, Object>>> c : ((Map<String, List<Map<String, Object>>>) step.get("decisionCases"))
                        .entrySet()) {
                    cases.put(c.getKey(), toItsEnd(c.getValue(), here));
                }
                step.put("decisionCases", cases);
                List<Map<String, Object>> otherwise = (List<Map<String, Object>>) step.get("defaultCase");
                step.put("defaultCase", toItsEnd(otherwise == null ? List.of() : otherwise, here));
            } else if (!CANNOT_FAIL.contains(type) && !HOLDS_STEPS.contains(type)) {
                step.put("optional", true);
                here.add(new Failable(ref, true));
            }
            out.add(step);
            failable.addAll(here);
            if (!here.isEmpty() && i + 1 < steps.size()) {
                // the rest of the branch runs only if this step did not fail
                List<Map<String, Object>> rest = toItsEnd(steps.subList(i + 1, steps.size()), failable);
                JsNode.Script script = new JsNode.Script();
                StringBuilder test = new StringBuilder();
                for (Failable x : here) {
                    test.append(test.length() == 0 ? "" : " && ").append(script.js(x.ran()));
                }
                Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
                cases.put(JsNode.OK, rest);
                String site = (String) ((Map<String, Object>) step.get("metadata")).get("site");
                out.add(graph.decision(graph.alloc("ran"), JsNode.program("return " + test + " ? '" + JsNode.OK + "' : 'failed';"),
                        script.bindings, cases, new ArrayList<>(), site));
                break;
            }
        }
        return out;
    }

    /**
     * forEach: one task per item, one after another, as a DO_WHILE over the list (the loop a native
     * run hands the server, too); then the results in item order, each as its task returned it.
     */
    @SuppressWarnings("unchecked")
    private Value forEach(Frame f, State s, int pc, Value[] args, String site) {
        String name = args.length == 3 ? stepName(args[0], "forEach", site) : "for_each";
        Value items = items(s, args[args.length - 2], "forEach", site);
        Command task = taskOf(args[args.length - 1], new Object[] {null}, "forEach", site);
        if (task.input.size() != 1) {
            throw new Refused(site, "forEach over a task that does not take the item as its only parameter", "give the task one parameter");
        }
        String itemParameter = task.input.keySet().iterator().next();
        task.input.clear();
        String result = resultKey(task, "forEach", site);
        Object list = place(items, site);
        flushGuards(f, s, pc);
        String loopRef = graph.alloc(name);
        String taskRef = graph.alloc(loopRef + "_task");
        Map<String, Object> each = graph.task(task, taskRef, site);
        ((Map<String, Object>) each.get("inputParameters")).put(itemParameter, "${" + loopRef + ".output.loopItem}");
        out().add(graph.loop(loopRef, list, List.of(each), site));
        nativeBases.put(loopRef, name);
        nativeBases.put(taskRef, name + "_task");
        Map<String, Object> read = new LinkedHashMap<>();
        read.put("loop", "${" + loopRef + ".output}");
        return gathered(loopRef + "_results", ". as $in | [range(1; (($in.loop.iteration // 0) + 1)) as $i | $in.loop[($i | tostring)]["
                + jqText(taskRef) + "]" + result + "]", read, task.resultType, site);
    }

    /**
     * fanOut: one task per item, all at once, as a FORK_JOIN_DYNAMIC. A jq step before it makes
     * each item's task and its input, handing the item on as it is; one after the JOIN puts the
     * results in item order.
     */
    private Value fanOut(Frame f, State s, int pc, Value[] args, String site) {
        String name = args.length == 3 ? stepName(args[0], "fanOut", site) : "fanout";
        Value items = items(s, args[args.length - 2], "fanOut", site);
        Value body = args[args.length - 1];
        Object list = place(items, site);
        flushGuards(f, s, pc);
        Sym item = new Sym(new Expr.Path(FAN_ITEM), elementOf(items), false);
        Command call;
        if (body instanceof Concrete c && c.value() != null && taskRefs.containsKey(c.value())) {
            call = taskOf(body, new Object[] {markers.of(item)}, "fanOut", site);
        } else if (body instanceof Closure closure) {
            List<Command> calls = new ArrayList<>();
            List<Map<String, Object>> steps = new ArrayList<>();
            Object ended;
            fanOutCalls = calls;
            fanOutSite = site;
            outs.push(steps);
            try {
                ended = callClosure(closure, new Object[] {markers.of(item)});
            } catch (EndedHere e) {
                throw new Refused(site, "the body of fanOut ends the workflow", FAN_OUT_BODY);
            } finally {
                outs.pop();
                fanOutCalls = null;
            }
            boolean itsResult = markers.valueOf(ended) instanceof Sym r && r.expr() instanceof Expr.Path p && p.path().equals(FAN_RESULT);
            if (calls.size() != 1 || !steps.isEmpty() || !itsResult) {
                throw new Refused(site, "the body of fanOut does more than call one task and return its result", FAN_OUT_BODY);
            }
            if (!s.guards.isEmpty()) {
                // the body runs once per item, and not at all for an empty list: a check has no such place
                throw new Refused(site, "the body of fanOut reads a value that may be null, or computes one that can fail",
                        "read or compute it before fanOut, and pass the result to the task");
            }
            call = calls.get(0);
        } else {
            throw new Refused(site, "the body of fanOut is not a lambda or a method reference written here", FAN_OUT_BODY);
        }
        String result = resultKey(call, "fanOut", site);
        String fanRef = graph.allocFork(name, "_item_");
        String each = fanRef + "_item_";
        Map<String, Object> task = graph.task(call, fanRef, site);
        Object input = task.remove("inputParameters");
        task.remove("taskReferenceName");
        Map<String, Object> bound = new LinkedHashMap<>();
        bound.put("items", list);
        bound.put("task", task);
        String itemInput = jqOf(input, bound, site);
        String itemRef = "(" + jqText(each) + " + (.key | tostring))";
        String tasksRef = graph.alloc(fanRef + "_items");
        out().add(graph.jq(tasksRef, ". as $in | $in.items | to_entries | {tasks: map($in.task + {taskReferenceName: " + itemRef
                + "}), inputs: (map({key: " + itemRef + ", value: " + itemInput + "}) | from_entries)}", bound, site));
        out().add(graph.dynamicFork(fanRef, "${" + tasksRef + ".output.result.tasks}", "${" + tasksRef + ".output.result.inputs}", site));
        String joinRef = graph.alloc(fanRef + "_join");
        out().add(graph.join(joinRef, new ArrayList<>(), site));
        nativeBases.put(each, call.ref());
        Map<String, Object> read = new LinkedHashMap<>();
        read.put("join", "${" + joinRef + ".output}");
        read.put("tasks", "${" + tasksRef + ".output.result.tasks}");
        return gathered(fanRef + "_results", ". as $in | [range(0; ($in.tasks | length)) as $i | $in.join[" + jqText(each)
                + " + ($i | tostring)]" + result + "]", read, call.resultType, site);
    }

    /** The name of a step, which is text written in the code: it names the step in the definition. */
    private static String stepName(Value name, String what, String site) {
        if (name instanceof Concrete c && c.value() instanceof String text && !text.isBlank()) {
            return text;
        }
        throw new Refused(site, "names a " + what + " with text known only when the workflow runs", "write the name in the code");
    }

    /** The list a forEach or a fanOut goes over. A null one fails as Java does when it copies it. */
    private Value items(State s, Value items, String what, String site) {
        Expr.Tainted taint = taintOf(items);
        if (taint != null) {
            throw new Refused(taint.site() != null ? taint.site() : site, taint.why(), SUGGEST_TASK);
        }
        if (!(items instanceof Sym) && !(items instanceof Concrete c && c.value() instanceof List<?>)) {
            throw new Refused(site, what + " over something that is not a list", "pass a list");
        }
        guardNotNull(s, items);
        return items;
    }

    /** The type of a list's items, where the code declares it. */
    private static java.lang.reflect.Type elementOf(Value items) {
        if (items instanceof Sym sym && sym.type() instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 1) {
            java.lang.reflect.Type item = pt.getActualTypeArguments()[0];
            return item instanceof Class<?> || item instanceof ParameterizedType ? item : Object.class;
        }
        return Object.class;
    }

    /** The task a method reference names ({@code tasks::labelItem}), with these arguments: the method is not run. */
    private Command taskOf(Value ref, Object[] args, String what, String site) {
        Handle impl = ref instanceof Concrete c && c.value() != null ? taskRefs.get(c.value()) : null;
        Method method = impl == null ? null : MethodRefs.method(spec.type.getClassLoader(), impl);
        if (method == null || !method.isAnnotationPresent(com.netflix.conductor.sdk.workflow.task.WorkerTask.class)) {
            throw new Refused(site, what + " does not name its task with a method reference to a task method",
                    "write " + what + "(items, tasks::theTask), where the task takes the item as its only parameter");
        }
        try {
            return TaskStubs.taskCommand(method, args);
        } catch (RuntimeException e) {
            throw new Refused(site, what + " cannot call " + method.getName() + " with one item (" + e.getMessage() + ")",
                    "give the task the item as its only parameter");
        }
    }

    /** Where a task's result is in its output, as jq reads it: the output itself for a record. */
    private static String resultKey(Command call, String what, String site) {
        Class<?> raw = rawOf(call.resultType);
        if (call.httpBody) {
            return "[\"response\"][\"body\"]";
        }
        if (call.outputKey != null) {
            return "[" + jqText(call.outputKey) + "]";
        }
        if (raw == Object.class) {
            throw new Refused(site, what + " over a task whose result is typed Object, whose place in the output only Java tells",
                    "give the task's result a type");
        }
        return Json.isWrapped(call.resultType) || raw == void.class || raw == Void.class ? "[\"result\"]" : "";
    }

    /**
     * A jq step that puts results into a list, and the check that each has the shape of the task's
     * result type, as the check of a single call's result is.
     */
    private Value gathered(String base, String query, Map<String, Object> input, java.lang.reflect.Type element, String site) {
        String ref = graph.alloc(base);
        out().add(graph.jq(ref, query, input, site));
        java.lang.reflect.Type type = listOf(element);
        Expr.Path where = new Expr.Path(ref).field("output").field("result");
        Inbound check = new Inbound(this, site);
        check.add(where, type);
        if (!check.isEmpty()) {
            out().add(checked(graph.alloc("check_" + ref), check, site));
        }
        return new Sym(where, type, false);
    }

    /** {@code List<element>}: the type of a forEach's or a fanOut's results. */
    private static java.lang.reflect.Type listOf(java.lang.reflect.Type element) {
        Class<?> raw = rawOf(element);
        if (raw == void.class || raw == Void.class) {
            return new ListType(Object.class);
        }
        return new ListType(element instanceof Class<?> c && c.isPrimitive() ? MethodType.methodType(c).wrap().returnType() : element);
    }

    private record ListType(java.lang.reflect.Type item) implements ParameterizedType {
        @Override
        public java.lang.reflect.Type[] getActualTypeArguments() {
            return new java.lang.reflect.Type[] {item};
        }

        @Override
        public java.lang.reflect.Type getRawType() {
            return List.class;
        }

        @Override
        public java.lang.reflect.Type getOwnerType() {
            return null;
        }

        @Override
        public String getTypeName() {
            return "java.util.List<" + item.getTypeName() + ">";
        }
    }

    /**
     * One item's task input as jq builds it: the item where the body passed it, whole, and every
     * other value bound to the step as it is.
     */
    private String jqOf(Object node, Map<String, Object> bound, String site) {
        if (!mentionsItem(node)) {
            String key = "b" + bound.size();
            bound.put(key, substitute(node, site));
            return "$in." + key;
        }
        if (node instanceof Map<?, ?> map) {
            List<String> fields = new ArrayList<>();
            map.forEach((k, v) -> fields.add(jqText(String.valueOf(k)) + ": " + jqOf(v, bound, site)));
            return "{" + String.join(", ", fields) + "}";
        }
        if (node instanceof List<?> list) {
            List<String> each = new ArrayList<>();
            list.forEach(v -> each.add(jqOf(v, bound, site)));
            return "[" + String.join(", ", each) + "]";
        }
        if (node instanceof String text && Markers.PATTERN.matcher(text).matches() && markers.value(text) instanceof Sym sym
                && sym.expr() instanceof Expr.Path p && p.path().equals(FAN_ITEM)) {
            return ".value";
        }
        throw new Refused(site, "the body of fanOut builds a value from the item", "pass the item whole, and build the value in the task");
    }

    private boolean mentionsItem(Object node) {
        if (node instanceof Map<?, ?> map) {
            return map.values().stream().anyMatch(this::mentionsItem);
        }
        if (node instanceof List<?> list) {
            return list.stream().anyMatch(this::mentionsItem);
        }
        if (node instanceof String text) {
            Matcher m = Markers.PATTERN.matcher(text);
            while (m.find()) {
                if (String.valueOf(markers.value(m.group())).contains(FAN_ITEM)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Text as a jq string. */
    private static String jqText(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (char ch : text.toCharArray()) {
            if (ch == '"' || ch == '\\') {
                out.append('\\').append(ch);
            } else if (ch < 0x20) {
                out.append(String.format("\\u%04x", (int) ch));
            } else {
                out.append(ch);
            }
        }
        return out.append('"').toString();
    }

    private static final Object ENDED = new Object();

    /** Thrown through the SDK when every case ended the workflow: the code after it never runs. */
    static final class EndedHere extends RuntimeException {
        EndedHere() {
            super(null, null, false, false);
        }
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
            outerState.guards.addAll(end.guards);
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
        if (recv instanceof Closure) {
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
        Frame prevFrame = frame;
        int prevPc = framePc;
        current = s;
        // the line a check names is this instruction's, also while a decision's paths are explored
        frame = f;
        framePc = pc;
        try {
            stepIn(f, s, pc, insn, testing);
        } finally {
            current = prev;
            frame = prevFrame;
            framePc = prevPc;
        }
    }

    private void stepIn(Frame f, State s, int pc, AbstractInsnNode insn, boolean testing) {
        int op = insn.getOpcode();
        String site = f.site(pc);
        switch (insn) {
            case VarInsnNode v -> {
                if (op >= Opcodes.ILOAD && op <= Opcodes.ALOAD) {
                    Value x = s.locals[v.var];
                    if (x == null) {
                        throw new IllegalStateException("reads local " + v.var + ", which holds nothing here");
                    }
                    s.push(x);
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
                    throw array(site);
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
                admit(language.constant(c), site, c instanceof Float ? "uses a float" : "loads a constant of a kind the server has no form for");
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
                // -x, not 0 - x: the negation of 0.0 is -0.0
                s.push(a instanceof Concrete c ? new Concrete(-((Number) c.value()).doubleValue())
                        : js(new JsNode.Op("*", new JsNode.Const(-1), jsOf(a)), double.class, a));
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
            case Opcodes.AASTORE -> {
                Value v = s.pop();
                Value i = s.pop();
                Value arr = s.pop();
                if (!(arr instanceof Concrete ca && ca.value() instanceof Future<?>[] branches && i instanceof Concrete ci
                        && v instanceof Concrete cv && cv.value() instanceof Branch<?> branch)) {
                    throw array(site);
                }
                branches[intOf(ci.value())] = branch;
            }
            case Opcodes.ARRAYLENGTH -> {
                Value a = s.pop();
                if (!(a instanceof Concrete c && c.value() != null && c.value().getClass().isArray())) {
                    throw array(site);
                }
                s.push(new Concrete(java.lang.reflect.Array.getLength(((Concrete) a).value())));
            }
            case Opcodes.IALOAD, Opcodes.AALOAD, Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD -> {
                Value i = s.pop();
                Value arr = s.pop();
                s.push(arrayLoad(arr, i, op, site));
            }
            case Opcodes.MONITORENTER, Opcodes.MONITOREXIT ->
                    throw new Refused(site, "synchronized in a workflow", "a workflow runs one step at a time: remove it");
            default -> {
                // longs, floats and conversions: computed now on constants, where the JVM defines the
                // result exactly; on a run-time value the server has no exact form for them
                int[] effect = stackEffect(op);
                if (op == Opcodes.MULTIANEWARRAY) {
                    throw array(site);
                }
                if (effect == null) {
                    throw new Refused(site, "an instruction the compiler does not read (opcode " + op + ")", SUGGEST_TASK);
                }
                if (op >= Opcodes.LALOAD && op <= Opcodes.DALOAD || op >= Opcodes.IASTORE && op <= Opcodes.SASTORE) {
                    throw array(site);
                }
                Value[] in = new Value[effect[0]];
                for (int k = in.length - 1; k >= 0; k--) {
                    in[k] = s.pop();
                }
                Object folded = Arrays.stream(in).allMatch(x -> x instanceof Concrete c && c.value() != null) ? fold(op, in) : null;
                if (folded == null) {
                    throw new Refused(site, "computes with a long or a float, or converts between number types, on a value known only"
                            + " when the workflow runs: the server's numbers are not Java's there",
                            "use int or double, or compute it in a task");
                }
                s.push(new Concrete(folded));
            }
        }
    }

    private static Refused array(String site) {
        return new Refused(site, "uses an array (a call with a variable number of arguments makes one too), which can change after"
                + " it is made", "use List.of(...)");
    }

    /** A long, a float or a conversion of constants: null where the compiler does not compute it. */
    private static Object fold(int op, Value[] in) {
        Object x = ((Concrete) in[0]).value();
        Object y = in.length > 1 ? ((Concrete) in[1]).value() : 0;
        if (!(x instanceof Number || x instanceof Character || x instanceof Boolean)
                || !(y instanceof Number || y instanceof Character || y instanceof Boolean)) {
            return null;
        }
        Number a = x instanceof Number n ? n : (Number) intOf(x);
        Number b = y instanceof Number n ? n : (Number) intOf(y);
        long la = a.longValue();
        long lb = b.longValue();
        float fa = a.floatValue();
        float fb = b.floatValue();
        switch (op) {
            case Opcodes.I2L:
                return (long) a.intValue();
            case Opcodes.I2F:
                return (float) a.intValue();
            case Opcodes.L2I:
                return (int) la;
            case Opcodes.L2F:
                return (float) la;
            case Opcodes.L2D:
                return (double) la;
            case Opcodes.F2I:
                return (int) fa;
            case Opcodes.F2L:
                return (long) fa;
            case Opcodes.F2D:
                return (double) fa;
            case Opcodes.D2I:
                return (int) a.doubleValue();
            case Opcodes.D2L:
                return (long) a.doubleValue();
            case Opcodes.D2F:
                return (float) a.doubleValue();
            case Opcodes.I2B:
                return (int) (byte) a.intValue();
            case Opcodes.I2C:
                return (int) (char) a.intValue();
            case Opcodes.I2S:
                return (int) (short) a.intValue();
            case Opcodes.LNEG:
                return -la;
            case Opcodes.FNEG:
                return -fa;
            case Opcodes.LADD:
                return la + lb;
            case Opcodes.LSUB:
                return la - lb;
            case Opcodes.LMUL:
                return la * lb;
            case Opcodes.LDIV:
                return lb == 0 ? null : (Object) (la / lb);
            case Opcodes.LREM:
                return lb == 0 ? null : (Object) (la % lb);
            case Opcodes.LAND:
                return la & lb;
            case Opcodes.LOR:
                return la | lb;
            case Opcodes.LXOR:
                return la ^ lb;
            case Opcodes.LSHL:
                return la << b.intValue();
            case Opcodes.LSHR:
                return la >> b.intValue();
            case Opcodes.LUSHR:
                return la >>> b.intValue();
            case Opcodes.LCMP:
                return Long.compare(la, lb);
            case Opcodes.FADD:
                return fa + fb;
            case Opcodes.FSUB:
                return fa - fb;
            case Opcodes.FMUL:
                return fa * fb;
            case Opcodes.FDIV:
                return fa / fb;
            case Opcodes.FREM:
                return fa % fb;
            case Opcodes.FCMPL:
                return fa > fb ? 1 : fa == fb ? 0 : -1;
            case Opcodes.FCMPG:
                return fa > fb ? 1 : fa == fb ? 0 : fa < fb ? -1 : 1;
            default:
                return null;
        }
    }

    /** How many values an instruction pops and pushes: longs, floats, conversions and arrays. */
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
                JsNode out = new JsNode.Call("fail", List.of(new JsNode.Const("ArrayIndexOutOfBoundsException")));
                for (int k = n - 1; k >= 0; k--) {
                    out = new JsNode.Cond(new JsNode.Op("===", jsInt(i), new JsNode.Const(k)),
                            new JsNode.Const(java.lang.reflect.Array.getInt(array, k)), out);
                }
                return new Sym(new Expr.Js(out), int.class, false);
            }
        }
        throw array(site);
    }

    private Value intArith(int op, Value a, Value b, String site) {
        // constants are computed here, but for a division by zero: it has no result to write, and
        // fails when the workflow reaches it, as any other division by zero does
        boolean byZero = (op == Opcodes.IDIV || op == Opcodes.IREM) && b instanceof Concrete zero && intOf(zero.value()) == 0;
        if (a instanceof Concrete ca && b instanceof Concrete cb && !byZero) {
            int x = intOf(ca.value());
            int y = intOf(cb.value());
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
                // join(a, b) passes its branches as an array: the one array a compiled workflow makes
                Value length = s.pop();
                if (!t.desc.equals("java/util/concurrent/Future") || !(length instanceof Concrete n)) {
                    throw array(site);
                }
                admit(language.form("step.fork"), site, "passes branches to join");
                s.push(new Concrete(new Future<?>[intOf(n.value())]));
            }
            case Opcodes.CHECKCAST -> {
                Value v = s.pop();
                Class<?> to = loadOrNull(t.desc);
                if (v instanceof Sym sym && taintOf(v) == null && to != null && !to.isAssignableFrom(rawOf(sym.type()))) {
                    // a cast Java checks: a value of another class throws ClassCastException
                    if (to == String.class || to == Boolean.class) {
                        admit(language.form("cast.checked"), site, "casts a value to " + to.getSimpleName());
                        s.guards.add(here(new JsNode.Call("ck", List.of(jsOf(v), new JsNode.Const(to == String.class ? "string" : "boolean")))));
                        s.push(new Sym(sym.expr(), to, sym.nullable()));
                    } else {
                        throw new Refused(site, "casts a value to " + to.getSimpleName() + ", which the server cannot check as Java does",
                                "give the value its type where it comes from (a typed task method, or .as(" + to.getSimpleName()
                                        + ".class)); a cast to String or Boolean compiles");
                    }
                } else {
                    admit(language.form("cast.known"), site, "casts a value");
                    s.push(v);
                }
            }
            default -> { // INSTANCEOF
                Value v = s.pop();
                if (v instanceof Concrete c) {
                    Class<?> to = loadOrNull(t.desc);
                    s.push(new Concrete(c.value() != null && to != null && to.isInstance(c.value()) ? 1 : 0));
                } else {
                    throw outside(site, "tests a value's class (instanceof)");
                }
            }
        }
    }

    private int uninits;

    private void fieldInsn(Frame f, State s, FieldInsnNode fi, String site) {
        switch (fi.getOpcode()) {
            case Opcodes.GETSTATIC -> {
                // A constant javac inlined is no read at all. What is left is read only where every
                // host has the same value: an enum's constant, and the table javac makes for a
                // switch on an enum. Any other static is the compiling host's own value.
                java.lang.reflect.Field field = field(fi);
                if (field != null && Modifier.isFinal(field.getModifiers())) {
                    boolean table = field.getDeclaringClass().isSynthetic() && fi.name.startsWith("$SwitchMap$");
                    Language.Entry rule = field.isEnumConstant() ? language.form("field.enum")
                            : table ? language.form("field.switch-table") : null;
                    if (rule != null) {
                        try {
                            field.setAccessible(true);
                            Object v = field.get(null);
                            used.add(rule.key());
                            s.push(new Concrete(v));
                            return;
                        } catch (ReflectiveOperationException | RuntimeException e) {
                            // refused below
                        }
                    }
                }
                if (fi.name.equals("$assertionsDisabled")) {
                    throw new Refused(site, "an assert, which runs or not by how the JVM was started", "use if and throw");
                }
                throw new Refused(site, "reads static field " + fi.name + ", whose value is the compiling host's, not the code's",
                        "use a constant javac inlines (a static final int, boolean or String set to a literal), write the value"
                                + " where it is used, or pass it in the workflow's input");
            }
            case Opcodes.PUTSTATIC -> throw new Refused(site, "sets static field " + fi.name + ": state that outlives a step",
                    "keep what the workflow knows in local variables; " + SUGGEST_TASK);
            case Opcodes.GETFIELD -> {
                Value owner = s.pop();
                if (owner instanceof Concrete c && c.value() == instance) {
                    java.lang.reflect.Field field = field(fi);
                    try {
                        field.setAccessible(true);
                        Object v = field.get(instance);
                        if (v != null && TaskStubs.isStubClass(v.getClass().getName())) {
                            admit(language.form("field.stub"), site, "reads a task stub from field " + fi.name);
                            s.push(new Concrete(v));
                            return;
                        }
                    } catch (ReflectiveOperationException | RuntimeException e) {
                        // refused below
                    }
                    throw new Refused(site, "reads field " + fi.name + " of the workflow object, whose value is the compiling host's",
                            "a compiled workflow reads its task stubs from its fields and nothing else: pass the value in the"
                                    + " workflow's input, or write it where it is used");
                }
                throw new Refused(site, "reads field " + fi.name + " of an object", "use a record and its accessors");
            }
            default -> // PUTFIELD
                throw new Refused(site, "sets field " + fi.name + ": state that changes", "use a local variable; "
                        + SUGGEST_TASK);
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

    /** Lambdas being compiled that were called from inside a loop. */
    private int loopCalls;

    /**
     * A step is written once where the code calls it, not once per turn of a Java loop: {@code
     * forEach} and {@code fanOut} are the loops over steps. Read from the instructions, so it holds
     * however the loop is laid out in the source.
     */
    private void notInALoop(Frame f, int pc, String site) {
        if (f.flow.inLoop(pc) || loopCalls > 0) {
            throw new Refused(site, "a loop that calls a task or the server is not compiled yet",
                    "use forEach or fanOut, or keep this workflow native");
        }
    }

    private Value dispatch(Frame f, State s, int pc, MethodInsnNode mi, Value recv, Value[] args, Type[] argTypes, Type ret,
            String site, boolean testing) {
        // a branch async started: read after join, as the value its code ended with
        if (recv instanceof Concrete c && c.value() instanceof Branch<?> branch) {
            if (mi.name.equals("resultNow") && args.length == 0) {
                admit(language.form("call.branch"), site, "reads a branch");
                return markers.valueOf(branch.read(site));
            }
            throw new Refused(site, "calls Future." + mi.name + " on a branch", "join the branch, then read it with resultNow()");
        }
        // a lambda the code made, called: its body is compiled here
        if (recv instanceof Closure c) {
            if (testing) {
                throw new NeedsJava("calls a lambda in a condition", site);
            }
            admit(language.form("call.lambda"), site, "calls a lambda");
            Object[] real = new Object[args.length];
            for (int i = 0; i < args.length; i++) {
                real[i] = markers.objectOf(args[i]);
            }
            boolean looped = f.flow.inLoop(pc);
            loopCalls += looped ? 1 : 0;
            try {
                return fromJava(callClosure(c, real), ret);
            } finally {
                loopCalls -= looped ? 1 : 0;
            }
        }
        // a task, through its stub
        if (recv instanceof Concrete c && c.value() != null && TaskStubs.isStubClass(c.value().getClass().getName())) {
            Method m = workerMethod(c.value().getClass(), mi);
            if (m != null) {
                admit(language.form("call.task"), site, "calls a task");
                notInALoop(f, pc, site);
                // the method is never run: its arguments are only encoded, so any value can be a marker
                Object[] real = new Object[args.length];
                for (int i = 0; i < args.length; i++) {
                    Class<?> param = m.getParameterTypes()[i];
                    // the JVM holds a char as its code: a worker, native or Java, is passed the character
                    Value arg = charOutIfChar(args[i], param);
                    real[i] = arg instanceof Concrete k ? toJava(k.value(), param)
                            : arg instanceof Sym sym ? markers.of((Sym) wire(sym))
                            : refuseValue(site, "a lambda or an unfinished object");
                }
                Command call;
                try {
                    call = TaskStubs.taskCommand(m, real);
                } catch (IllegalArgumentException e) {
                    if (Refused.within(e) != null) {
                        throw Refused.within(e);
                    }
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
            admit(language.step(mi.owner, mi.name, mi.desc), site, "calls " + simple(mi.owner) + "." + mi.name);
            notInALoop(f, pc, site);
            return sdk(f, s, pc, mi, recv, args, ret, site);
        }
        // a value the server cannot read, used: refused for what it is, not for the call
        for (Value v : recv == null ? List.of(args) : java.util.stream.Stream.concat(java.util.stream.Stream.of(recv), Arrays.stream(args)).toList()) {
            Expr.Tainted t = taintOf(v);
            if (t != null) {
                throw new Refused(t.site() != null ? t.site() : site, t.why(), SUGGEST_TASK);
            }
        }
        Class<?> owner = loadOrNull(mi.owner);
        if (owner != null && owner.isRecord() && recv instanceof Sym sym && args.length == 0) {
            Value read = recordRead(owner, mi, sym, s, site);
            if (read != null) {
                admit(language.form("call.record"), site, "reads a record's component");
                return read;
            }
            if (!plainRecord(owner)) {
                throw new Refused(site, "reads " + owner.getSimpleName() + ", a record with its own constructor, accessors or"
                        + " getters, or a Jackson annotation: its JSON form is not its components",
                        "make it a plain record (components only), or read it in a task");
            }
        }
        // a constant of a plain enum: its name and its position are the code's own, the same on every host
        boolean enumText = args.length == 0 && (mi.name.equals("ordinal") || mi.name.equals("name") || mi.name.equals("toString"));
        if (owner != null && owner.isEnum() && recv instanceof Sym && mi.name.equals("ordinal") && args.length == 0
                && !javacEnumSwitch(mi)) {
            // a position among the constants is no value of the language: javac's switch on an enum
            // reads it, as the key of its table, and nothing else may
            throw new Refused(site, "reads the position of an enum value (ordinal), which is not in the compiled workflow language",
                    "switch on the enum, or compare it with ==");
        }
        if (owner != null && owner.isEnum() && recv instanceof Concrete c && c.value() instanceof Enum<?> constant && enumText
                && plainEnum(owner)) {
            admit(language.form("call.enum.constant"), site, "calls " + mi.name + " on an enum constant");
            return new Concrete(mi.name.equals("ordinal") ? (Object) constant.ordinal() : constant.name());
        }
        if (owner != null && owner.isEnum() && recv instanceof Sym sym && taintOf(recv) == null && enumText && plainEnum(owner)) {
            admit(language.form("call.enum.value"), site, "calls " + mi.name + " on an enum");
            guardNotNull(s, recv);
            return mi.name.equals("ordinal") ? js(ordinal(owner, sym), int.class, recv) : new Sym(sym.expr(), String.class, false);
        }
        // a lambda or method reference that calls a task, run by Java code: the compiler does not
        // follow it there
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
            return pure;
        }
        // any other call: there is no host to run it
        String call = simple(mi.owner) + "." + mi.name;
        if (mi.owner.equals("java/io/PrintStream") || mi.owner.startsWith("org/slf4j/") || mi.owner.equals("java/util/logging/Logger")
                || mi.owner.equals("java/lang/System$Logger") || mi.owner.startsWith("org/apache/logging/log4j/")) {
            throw new Refused(site, "logs with " + call + ", which no host would run: the server runs a compiled workflow, not Java",
                    "remove it, or log in a task");
        }
        if (recv instanceof Concrete c && c.value() == instance || mi.owner.equals(Type.getInternalName(spec.type))) {
            throw new Refused(site, "calls " + call + ", a method of the workflow's own class, which is not compiled yet",
                    "write its code where it is called, or make it a task");
        }
        // a method the language has, in a form it does not: the conditions its rule admits it under
        Language.Entry listed = language.call(mi.owner, mi.name, mi.desc);
        if (listed == null && owner != null && owner.isEnum() && mi.name.equals("equals")) {
            listed = language.form("call.enum.equals");
        }
        if (listed != null) {
            String conditions = language.conditions(listed, mi.name);
            throw new Refused(site, "calls " + call + " in a form a compiled workflow does not have",
                    (conditions.isEmpty() ? "" : "it is admitted when " + conditions + ": ") + SUGGEST_TASK);
        }
        throw new Refused(site, "calls " + call + ", which is not in the compiled workflow language", NOT_IN_LANGUAGE);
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

    /** {@code new X(...)}: a plain record of values, or a JDK or SDK exception to throw. Nothing else is made. */
    private void construct(Frame f, State s, MethodInsnNode mi, Value recv, Value[] args, String site) {
        if (!(recv instanceof Uninit u)) {
            return; // a constructor calling its superclass's
        }
        Class<?> type = loadOrNull(u.internalName());
        Value made;
        if (type == null) {
            throw outside(site, "makes a new " + simple(u.internalName()));
        } else if (java.util.Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            throw new Refused(site, "makes a new " + type.getSimpleName() + ", a list or map that can change after it is made",
                    "use List.of(...) or Map.of(...), or build it in a task");
        } else if (Throwable.class.isAssignableFrom(type)) {
            if (!type.getName().startsWith("java.") && !type.getName().startsWith(SDK_PACKAGE)) {
                throw new Refused(site, "makes a new " + type.getSimpleName() + ", an exception class of your own, whose constructor the"
                        + " compiler does not run", "throw a JDK exception (IllegalStateException) or the SDK's WorkflowFailedException");
            }
            admit(language.make(u.internalName(), mi.desc), site, "makes a new " + type.getSimpleName() + " this way");
            made = newReal(type, mi, args, site);
        } else if (type.isRecord() && plainRecord(type) && isCanonical(type, mi.desc)) {
            admit(language.form("new.record"), site, "makes a new record");
            if (Arrays.stream(args).allMatch(a -> a instanceof Concrete)) {
                made = newReal(type, mi, args, site);
            } else {
                LinkedHashMap<String, Expr> fields = new LinkedHashMap<>();
                Set<String> maybeNull = new LinkedHashSet<>();
                RecordComponent[] rcs = type.getRecordComponents();
                for (int i = 0; i < rcs.length; i++) {
                    Value a = args[i];
                    if (a instanceof Concrete c && c.value() == null) {
                        continue; // the encoder leaves out a null component
                    }
                    String name = MethodRefs.propertyName(rcs[i].getAccessor());
                    fields.put(name, exprOf(a, rcs[i].getGenericType(), site));
                    if (a instanceof Sym sym && sym.nullable() && !rcs[i].getType().isPrimitive()) {
                        maybeNull.add(name); // left out when it is null as the workflow runs
                    }
                }
                Expr.Obj obj = new Expr.Obj(fields);
                if (!maybeNull.isEmpty()) {
                    nullable.put(obj, maybeNull);
                }
                made = new Sym(obj, type, false);
            }
        } else if (type.isRecord()) {
            throw new Refused(site, "makes a new " + type.getSimpleName() + ", a record with its own constructor, accessors or getters, or a"
                    + " Jackson annotation: its JSON form is not its components",
                    "make it a plain record (components only), or build it in a task");
        } else {
            throw new Refused(site, "makes a new " + type.getSimpleName() + ", an object the server has no form for",
                    "a compiled workflow makes plain records, List.of(...) and Map.of(...): " + SUGGEST_TASK);
        }
        s.replace(u, made);
    }

    /**
     * Records made here with components that may be null as the workflow runs, by the object the
     * server builds for each: the encoder leaves a null component out, so the server drops those
     * keys when their values are null, before the record is written anywhere.
     */
    private final Map<Expr.Obj, Set<String>> nullable = new IdentityHashMap<>();

    private Value newReal(Class<?> type, MethodInsnNode mi, Value[] args, String site) {
        try {
            Class<?>[] params = MethodType.fromMethodDescriptorString(mi.desc, type.getClassLoader()).parameterArray();
            var ctor = type.getDeclaredConstructor(params);
            ctor.setAccessible(true);
            return new Concrete(ctor.newInstance(javaArgs(args, params, site)));
        } catch (InvocationTargetException e) {
            throw new Refused(site, "makes a new " + type.getSimpleName() + ", whose constructor throws " + e.getCause(), "fix its arguments");
        } catch (ReflectiveOperationException e) {
            throw outside(site, "makes a new " + type.getSimpleName() + " in a way the compiler cannot (" + e + ")");
        }
    }

    /** A value as part of a server object or list. */
    Expr exprOf(Value v, java.lang.reflect.Type type, String site) {
        v = wire(charOutIfChar(v, type));
        return switch (v) {
            case Concrete c -> new Expr.Lit(Json.plain(c.value() instanceof Integer i && type == boolean.class ? i != 0 : c.value()));
            case Sym s -> {
                if (computedDouble(s)) {
                    throw new Refused(site, "puts a double the workflow computed into a value, which the server would write as 3 where"
                            + " Java writes 3.0", "compute it in a task; a compiled workflow can compare a double it computes, and"
                            + " pass on one it was given");
                }
                yield s.expr();
            }
            default -> throw new Refused(site, "puts a lambda or an unfinished object inside a value", null);
        };
    }

    private Value sdk(Frame f, State s, int pc, MethodInsnNode mi, Value recv, Value[] args, Type ret, String site) {
        if (recv == null && mi.owner.equals(CONDUCTOR) && mi.name.equals("forEach")) {
            return forEach(f, s, pc, args, site);
        }
        if (recv == null && mi.owner.equals(CONDUCTOR) && mi.name.equals("fanOut")) {
            return fanOut(f, s, pc, args, site);
        }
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
        Language.Entry callSite = language.bootstrap(bsm, indy.bsm.getName());
        if (callSite == null) {
            throw outside(site, "uses " + simple(bsm) + "." + indy.bsm.getName() + " (a pattern switch, a record's own toString or equals,"
                    + " or another dynamic call)");
        }
        used.add(callSite.key());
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
                    taskRefs.put(real, impl);
                }
                s.push(new Concrete(real));
                return;
            }
            s.push(new Closure(impl, List.of(args), iface, indy.name));
            return;
        }
        throw outside(site, "uses " + simple(bsm) + "." + indy.bsm.getName() + " (a pattern switch, a record's own toString or equals,"
                + " or another dynamic call)");
    }

    /** Method references, made for real, to methods that call tasks: what each names. */
    private final Map<Object, String> durableRefs = new IdentityHashMap<>();
    /** The same references, with the method each names: a forEach's or a fanOut's task is read from it. */
    private final Map<Object, Handle> taskRefs = new IdentityHashMap<>();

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
                    if (cv.value() instanceof Double || cv.value() instanceof Float) {
                        throw notText(cv.value().getClass(), site); // its text changed between Java releases
                    }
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
                            throw notText(rawOf(((Sym) v).type()), site);
                        }
                        asTemplate = false;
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
        return new Sym(new Expr.Js(textJs(parts)), String.class, false);
    }

    /** Text as JavaScript makes it: its parts, each as text, joined. */
    private static JsNode textJs(List<Object> parts) {
        JsNode node = null;
        for (Object part : parts) {
            JsNode p = part instanceof String str ? new JsNode.Const(str)
                    : part instanceof Expr.Js js ? js.node()
                    // text built earlier with a part JavaScript computes: the server cannot fill that
                    // template in by itself, so it is made of its own parts here
                    : part instanceof Expr.Tmpl inner && !Expr.placeable(inner) ? textJs(inner.parts())
                    : new JsNode.Call("str", List.of(new JsNode.Bind((Expr) part)));
            node = node == null ? p : new JsNode.Op("+", node, p);
        }
        return node == null ? new JsNode.Const("") : node;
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
                throw notText(rawOf(typed.type()), site);
            }
            if (s.expr() instanceof Expr.Js js) {
                // javac computes a boolean as 1 or 0 and a char as its code: the text is Java's
                String fn = t.getSort() == Type.BOOLEAN ? "zstr" : t.getSort() == Type.CHAR ? "cstr" : "str";
                return new Expr.Js(new JsNode.Call(fn, List.of(js.node())));
            }
            return s.expr();
        }
        throw notText(Object.class, site);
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
            current.guards.add(here(node));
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
        JsNode out = new JsNode.Call("fail", List.of(new JsNode.Const("IllegalArgumentException: not a constant of the enum")));
        JsNode read = new JsNode.Call("nn", List.of(jsOf(v)));
        for (int i = constants.length - 1; i >= 0; i--) {
            out = new JsNode.Cond(new JsNode.Op("===", read, new JsNode.Const(String.valueOf(Json.plain(constants[i])))),
                    new JsNode.Const(i), out);
        }
        return out;
    }

    static Expr.Tainted taintOf(Value v) {
        return v instanceof Sym s ? Expr.taint(s.expr()) : null;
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
            if (jacksonAnnotated(t) || supertypesAnnotated(t)) {
                return false;
            }
            List<String> components = new ArrayList<>();
            for (RecordComponent rc : t.getRecordComponents()) {
                if (jacksonAnnotated(rc) || jacksonAnnotated(rc.getAccessor())) {
                    return false;
                }
                components.add(MethodRefs.propertyName(rc.getAccessor()));
            }
            try {
                // what the encoder writes is the components and nothing else: no getter of the record's own
                if (!new java.util.HashSet<>(jsonProperties(t)).equals(new java.util.HashSet<>(components))) {
                    return false;
                }
            } catch (RuntimeException e) {
                return false;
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

    /** A Jackson annotation on an interface the type implements, or on one of its methods: it changes the JSON too. */
    private static boolean supertypesAnnotated(Class<?> type) {
        Deque<Class<?>> todo = new ArrayDeque<>(List.of(type.getInterfaces()));
        Set<Class<?>> seen = new java.util.HashSet<>();
        while (!todo.isEmpty()) {
            Class<?> c = todo.pop();
            if (!seen.add(c)) {
                continue;
            }
            if (jacksonAnnotated(c) || Arrays.stream(c.getDeclaredMethods()).anyMatch(Evaluator::jacksonAnnotated)) {
                return true;
            }
            todo.addAll(List.of(c.getInterfaces()));
        }
        return false;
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

    /** An enum written by its name, as JSON and as text: no Jackson annotation on it or its constants, no toString of its own. */
    /** The next instruction that is code: not a label, a line number or a frame. */
    static AbstractInsnNode nextCode(AbstractInsnNode x) {
        AbstractInsnNode n = x.getNext();
        while (n != null && n.getOpcode() < 0) {
            n = n.getNext();
        }
        return n;
    }

    /** The code instruction before this one. */
    static AbstractInsnNode previousCode(AbstractInsnNode x) {
        AbstractInsnNode p = x.getPrevious();
        while (p != null && p.getOpcode() < 0) {
            p = p.getPrevious();
        }
        return p;
    }

    /**
     * Whether a call of {@code ordinal()} is javac's switch on an enum: the position is read only as
     * the switch's key, directly (an enum of the same source file) or through the table javac makes
     * ({@code $SwitchMap$...[e.ordinal()]}). The switch is then on the enum itself, which is in the
     * language.
     */
    static boolean javacEnumSwitch(MethodInsnNode ordinal) {
        AbstractInsnNode next = nextCode(ordinal);
        if (next != null && next.getOpcode() == Opcodes.IALOAD) {
            next = nextCode(next);
        }
        return next instanceof TableSwitchInsnNode || next instanceof LookupSwitchInsnNode;
    }

    /**
     * Whether a call of {@code String.hashCode()} is javac's switch on a String: the hash is read
     * only as the key of a switch, and every case of that switch begins by comparing the same text
     * with {@code equals} to a constant of that hash. The switch is then on the text itself, which
     * is in the language; the hash only finds the case sooner.
     */
    static boolean javacStringSwitch(MethodInsnNode hash) {
        if (!(previousCode(hash) instanceof VarInsnNode text) || text.getOpcode() != Opcodes.ALOAD) {
            return false;
        }
        AbstractInsnNode next = nextCode(hash);
        List<LabelNode> labels = new ArrayList<>();
        List<Integer> keys = new ArrayList<>();
        LabelNode otherwise;
        if (next instanceof LookupSwitchInsnNode ls) {
            labels.addAll(ls.labels);
            keys.addAll(ls.keys);
            otherwise = ls.dflt;
        } else if (next instanceof TableSwitchInsnNode ts) {
            for (int i = 0; i < ts.labels.size(); i++) {
                labels.add(ts.labels.get(i));
                keys.add(ts.min + i);
            }
            otherwise = ts.dflt;
        } else {
            return false;
        }
        for (int i = 0; i < labels.size(); i++) {
            if (labels.get(i) == otherwise) {
                continue; // a gap in a table: no case has that hash
            }
            AbstractInsnNode load = nextCode(labels.get(i));
            AbstractInsnNode constant = load == null ? null : nextCode(load);
            AbstractInsnNode equals = constant == null ? null : nextCode(constant);
            boolean confirmed = load instanceof VarInsnNode v && v.getOpcode() == Opcodes.ALOAD && v.var == text.var
                    && constant instanceof LdcInsnNode ldc && ldc.cst instanceof String c && c.hashCode() == keys.get(i)
                    && equals instanceof MethodInsnNode m && m.owner.equals("java/lang/String") && m.name.equals("equals")
                    && m.desc.equals("(Ljava/lang/Object;)Z");
            if (!confirmed) {
                return false;
            }
        }
        return true;
    }

    static boolean plainEnum(Class<?> type) {
        if (jacksonAnnotated(type)) {
            return false;
        }
        // its text is its name: Java writes a constant into text with toString, which an enum (or
        // one constant's own body) may override, where the server has only the name
        for (Object constant : type.getEnumConstants()) {
            try {
                if (constant.getClass().getMethod("toString").getDeclaringClass() != Enum.class) {
                    return false;
                }
            } catch (NoSuchMethodException ex) {
                return false;
            }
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
