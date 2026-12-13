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
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Which Java loops the calling code is inside. A {@code for} or {@code while} compiles to a backward
 * jump, so the compiled method says which lines each loop covers; the call stack says which line
 * each method is on. A step's loops only name what the execution diagram groups: nothing depends on
 * them when the code is replayed. A {@code doWhile} names its loop instead: every call made from its
 * body or condition is in it.
 */
public final class CodeLoops {

    private record Loop(int first, int last, String id) {}

    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    /** Loops of each method, outermost first, by class, method name and descriptor. */
    private static final Map<String, List<Loop>> LOOPS = new ConcurrentHashMap<>();

    /**
     * The {@code doWhile} loops running on this thread, by the compiled method of each body and
     * condition (class, method name and descriptor), innermost last.
     */
    private static final ThreadLocal<Map<String, Deque<String>>> NAMED = ThreadLocal.withInitial(HashMap::new);
    /** The pass each running {@code doWhile} is in, by name, from 1. */
    private static final ThreadLocal<Map<String, Integer>> PASSES = ThreadLocal.withInitial(HashMap::new);
    private static final ThreadLocal<Deque<String>> FRAMELESS = ThreadLocal.withInitial(ArrayDeque::new);

    private CodeLoops() {}

    /** A {@code doWhile} that is running; {@link #leave()} when it ends. */
    public static final class Named {
        private final List<String> keys;
        private final String name;
        /** The pass of an outer loop of the same name, restored when this one leaves. */
        private final Integer outer;
        private final boolean frameless;

        private Named(List<String> keys, String name, boolean frameless) {
            this.keys = keys;
            this.name = name;
            this.frameless = frameless;
            this.outer = PASSES.get().put(name, 1);
            if (frameless) {
                FRAMELESS.get().addLast(name);
            }
        }

        /** The body runs again: the calls it makes are in the next pass. */
        public void nextPass() {
            PASSES.get().merge(name, 1, Integer::sum);
        }

        public void leaveFrameless() {
            if (frameless) {
                FRAMELESS.get().removeLastOccurrence(name);
            }
        }

        public void leave() {
            if (outer == null) {
                PASSES.get().remove(name);
            } else {
                PASSES.get().put(name, outer);
            }
            Map<String, Deque<String>> named = NAMED.get();
            for (String key : keys) {
                Deque<String> names = named.get(key);
                if (names != null) {
                    names.pollLast();
                    if (names.isEmpty()) {
                        named.remove(key);
                    }
                }
            }
        }
    }

    /** Every call made from these lambdas, on this thread, is in the loop {@code name} until it leaves. */
    public static Named enter(String name, Serializable... code) {
        List<String> keys = new ArrayList<>();
        boolean frameless = false;
        for (Serializable c : code) {
            try {
                MethodRefs.Implementation impl = MethodRefs.implementation(c);
                frameless |= isTask(c, impl);
                String key = impl.owner().replace('/', '.') + "#" + impl.name() + impl.descriptor();
                NAMED.get().computeIfAbsent(key, k -> new ArrayDeque<>()).addLast(name);
                keys.add(key);
            } catch (RuntimeException e) {
                // loops only draw the diagram; never fail a workflow over one
            }
        }
        return new Named(keys, name, frameless);
    }

    private static boolean isTask(Serializable c, MethodRefs.Implementation impl) {
        Method m = MethodRefs.method(c.getClass().getClassLoader(),
                new Handle(Opcodes.H_INVOKEVIRTUAL, impl.owner(), impl.name(), impl.descriptor(), false));
        return m != null && m.isAnnotationPresent(WorkerTask.class);
    }

    public static List<String> frameless() {
        return List.copyOf(FRAMELESS.get());
    }

    /** The pass a running {@code doWhile} of this name is in, or null when none is running. */
    public static Integer namedPass(String name) {
        return PASSES.get().get(name);
    }

    /** The named loop a method runs in, if it is the body or condition of a running {@code doWhile}. */
    private static List<String> named(Class<?> type, String method, String descriptor) {
        Deque<String> names = NAMED.get().get(type.getName() + "#" + method + descriptor);
        return names == null || names.isEmpty() ? List.of() : List.of(names.peekLast());
    }

    /** The loops around the calling code, outermost first: through lambdas and helper methods. */
    public static List<String> here() {
        List<String> path = new ArrayList<>();
        WALKER.forEach(frame -> {
            if (!Entries.isWorkflowCode(frame.getClassName())) {
                return;
            }
            path.addAll(0, around(frame.getDeclaringClass(), frame.getMethodName(), frame.getDescriptor(), frame.getLineNumber()));
        });
        for (String name : FRAMELESS.get()) {
            if (!path.contains(name)) {
                path.add(name);
            }
        }
        return List.copyOf(path);
    }

    /** The loops of a method around a line, outermost first. */
    public static List<String> around(Class<?> type, String method, String descriptor, int line) {
        List<String> ids = new ArrayList<>(named(type, method, descriptor));
        for (Loop loop : loopsOf(type, method, descriptor)) {
            if (loop.first <= line && line <= loop.last) {
                ids.add(loop.id);
            }
        }
        return ids;
    }

    /** The loops of a method read from its bytecode around a line, outermost first. */
    public static List<String> around(MethodNode method, String className, int line) {
        List<String> ids = new ArrayList<>();
        for (Loop loop : loops(method, className)) {
            if (loop.first <= line && line <= loop.last) {
                ids.add(loop.id);
            }
        }
        return ids;
    }

    private static List<Loop> loopsOf(Class<?> type, String method, String descriptor) {
        String key = type.getName() + "#" + method + descriptor;
        return LOOPS.computeIfAbsent(key, k -> read(type, method, descriptor));
    }

    private static List<Loop> read(Class<?> type, String methodName, String descriptor) {
        String resource = type.getName().replace('.', '/') + ".class";
        try (InputStream in = type.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                return List.of();
            }
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_FRAMES);
            for (MethodNode method : node.methods) {
                if (method.name.equals(methodName) && method.desc.equals(descriptor)) {
                    return loops(method, type.getSimpleName());
                }
            }
        } catch (IOException | RuntimeException e) {
            return List.of(); // loops only draw the diagram; never fail a workflow over one
        }
        return List.of();
    }

    /**
     * The last line of the code right after a loop's conditional jump back, when that code ends by
     * jumping to where the loop's own condition (a jump forward on the loop's first line) exits; 0
     * when it does not.
     */
    private static int armAfter(InsnList code, int head, int at, int firstLine) {
        Set<Integer> exits = new HashSet<>();
        int line = 0;
        for (int i = head; i <= at; i++) {
            AbstractInsnNode insn = code.get(i);
            if (insn instanceof LineNumberNode n) {
                line = n.line;
            } else if (insn instanceof JumpInsnNode j && j.getOpcode() != Opcodes.GOTO && line == firstLine
                    && code.indexOf(j.label) > at) {
                exits.add(code.indexOf(j.label));
            }
        }
        if (exits.isEmpty()) {
            return 0;
        }
        // only code the loop itself goes on to: the jump back falling through to it, or a jump from
        // inside the loop to it, and nothing from outside (a switch's next case also follows a loop)
        Set<Integer> start = new HashSet<>();
        for (int i = at + 1; i < code.size(); i++) {
            start.add(i);
            if (code.get(i).getOpcode() >= 0) {
                break;
            }
        }
        boolean fromInside = code.get(at).getOpcode() != Opcodes.GOTO;
        boolean fromOutside = false;
        for (int i = 0; i < code.size(); i++) {
            for (int t : jumpTargets(code, code.get(i))) {
                if (start.contains(t)) {
                    if (i >= head && i <= at) {
                        fromInside = true;
                    } else {
                        fromOutside = true;
                    }
                }
            }
        }
        if (!fromInside || fromOutside) {
            return 0;
        }
        // the arm: what runs from just after the jump back, without going back into the loop
        int last = 0;
        boolean out = false;
        ArrayDeque<Integer> todo = new ArrayDeque<>(List.of(at + 1));
        Set<Integer> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            int i = todo.pop();
            if (i <= at || i >= code.size() || !seen.add(i)) {
                continue;
            }
            if (exits.contains(i)) {
                out = true;
                continue;
            }
            AbstractInsnNode insn = code.get(i);
            if (insn instanceof LineNumberNode n) {
                last = Math.max(last, n.line);
            }
            int op = insn.getOpcode();
            if ((op >= Opcodes.IRETURN && op <= Opcodes.RETURN) || op == Opcodes.ATHROW) {
                continue;
            }
            jumpTargets(code, insn).forEach(todo::push);
            if (op == Opcodes.GOTO || insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode) {
                continue;
            }
            todo.push(i + 1);
        }
        return out ? last : 0;
    }

    /** Where an instruction can jump to: a jump's target, a switch's default and cases. */
    static List<Integer> jumpTargets(InsnList code, AbstractInsnNode insn) {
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

    /**
     * Whether code at {@code head} is a pattern switch's dispatch: a guard that fails jumps back to
     * it to try the next case, which is no loop in the code.
     */
    private static boolean restartsAPatternSwitch(InsnList code, int head) {
        for (int i = head; i < code.size(); i++) {
            AbstractInsnNode insn = code.get(i);
            if (insn instanceof InvokeDynamicInsnNode indy) {
                return indy.bsm.getOwner().equals("java/lang/runtime/SwitchBootstraps");
            }
            if (insn instanceof JumpInsnNode || insn instanceof TableSwitchInsnNode
                    || insn instanceof LookupSwitchInsnNode
                    || insn instanceof MethodInsnNode) {
                return false;
            }
        }
        return false;
    }

    /** A backward jump closes a loop: the lines between its target and the jump are the loop. */
    private static List<Loop> loops(MethodNode method, String className) {
        InsnList code = method.instructions;
        Map<Integer, Integer> lastByFirst = new TreeMap<>();
        for (int at = 0; at < code.size(); at++) {
            if (code.get(at) instanceof JumpInsnNode jump && code.indexOf(jump.label) < at
                    && !restartsAPatternSwitch(code, code.indexOf(jump.label))) {
                // the line in effect at the loop's start (a for-each's hasNext has no line entry of
                // its own: its line is the one its iterator() call started)
                int first = Integer.MAX_VALUE;
                int head = code.indexOf(jump.label);
                for (int i = head; i < code.size() && code.get(i).getOpcode() < 0; i++) {
                    if (code.get(i) instanceof LineNumberNode line) {
                        first = line.line; // the loop's own line, given right at its start
                        break;
                    }
                }
                for (int i = head; first == Integer.MAX_VALUE && i >= 0; i--) {
                    if (code.get(i) instanceof LineNumberNode line) {
                        first = line.line;
                    }
                }
                int last = 0;
                for (int i = head; i <= at; i++) {
                    AbstractInsnNode insn = code.get(i);
                    if (insn instanceof LineNumberNode line) {
                        first = Math.min(first, line.line);
                        last = Math.max(last, line.line);
                    }
                }
                if (last > 0) {
                    // an arm after the last jump back that ends by breaking out (`if (c) { ...; break; }`
                    // or an else that breaks, last in a loop): it jumps to where the loop's condition
                    // exits, so it is in the loop
                    last = Math.max(last, armAfter(code, head, at, first));
                    lastByFirst.merge(first, last, Math::max);
                }
            }
        }
        // outermost first: by first line, which the map is ordered by
        List<Loop> loops = new ArrayList<>();
        lastByFirst.forEach((first, last) -> loops.add(new Loop(first, last, className + "_loop_" + first)));
        return loops;
    }
}
