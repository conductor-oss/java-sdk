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

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.List;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;

/**
 * The control flow of one method, instruction by instruction: where each instruction goes next,
 * where paths meet again (immediate post-dominators), which instructions repeat (loops) and which
 * are protected by a catch. Returns and throws go to a virtual exit, {@link #EXIT}.
 */
final class Flow {

    static final int EXIT = -1;

    final MethodNode method;
    final InsnList code;
    private final int size;
    private final int[][] succ;
    private final int[] ipdom;
    private final int[] lineAt;
    private final BitSet inLoop = new BitSet();
    private final BitSet guarded = new BitSet();

    Flow(MethodNode method) {
        this.method = method;
        this.code = method.instructions;
        this.size = code.size();
        this.succ = new int[size][];
        this.lineAt = new int[size];
        int line = 0;
        for (int i = 0; i < size; i++) {
            AbstractInsnNode insn = code.get(i);
            if (insn instanceof LineNumberNode ln) {
                line = ln.line;
            }
            lineAt[i] = line;
            succ[i] = successors(i, insn);
        }
        for (TryCatchBlockNode tc : method.tryCatchBlocks) {
            int from = code.indexOf(tc.start);
            int to = code.indexOf(tc.end);
            guarded.set(from, to);
        }
        this.ipdom = postDominators();
        findLoops();
    }

    private int[] successors(int i, AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (insn instanceof JumpInsnNode j) {
            int target = code.indexOf(j.label);
            return op == Opcodes.GOTO ? new int[] {target} : new int[] {i + 1, target};
        }
        if (insn instanceof TableSwitchInsnNode t) {
            List<Integer> out = new ArrayList<>();
            out.add(code.indexOf(t.dflt));
            t.labels.forEach(l -> out.add(code.indexOf(l)));
            return out.stream().distinct().mapToInt(Integer::intValue).toArray();
        }
        if (insn instanceof LookupSwitchInsnNode l) {
            List<Integer> out = new ArrayList<>();
            out.add(code.indexOf(l.dflt));
            l.labels.forEach(x -> out.add(code.indexOf(x)));
            return out.stream().distinct().mapToInt(Integer::intValue).toArray();
        }
        if ((op >= Opcodes.IRETURN && op <= Opcodes.RETURN) || op == Opcodes.ATHROW) {
            return new int[] {EXIT};
        }
        return i + 1 < size ? new int[] {i + 1} : new int[] {EXIT};
    }

    int[] succ(int i) {
        return succ[i];
    }

    int line(int i) {
        return i >= 0 && i < size ? lineAt[i] : 0;
    }

    /** Whether instruction {@code i} runs inside a try block that has a handler. */
    boolean guarded(int i) {
        return guarded.get(i);
    }

    /** Whether instruction {@code i} is part of a loop: some path from it comes back to it. */
    boolean inLoop(int i) {
        return inLoop.get(i);
    }

    /** The instruction every path from {@code i} passes through first, or {@link #EXIT}. */
    int ipdom(int i) {
        return ipdom[i];
    }

    /** The first instruction every path from each of {@code from} passes through, or {@link #EXIT}. */
    int join(Collection<Integer> from) {
        int j = Integer.MIN_VALUE;
        for (int i : from) {
            j = j == Integer.MIN_VALUE ? i : meet(j, i);
        }
        return j == Integer.MIN_VALUE ? EXIT : j;
    }

    /** The nearest instruction that post-dominates both, walking up the post-dominator tree. */
    private int meet(int a, int b) {
        BitSet up = new BitSet();
        for (int x = a; x != EXIT; x = ipdom[x]) {
            up.set(x);
        }
        for (int y = b; y != EXIT; y = ipdom[y]) {
            if (up.get(y)) {
                return y;
            }
        }
        return EXIT;
    }

    /**
     * Immediate post-dominators, by the iterative algorithm of Cooper, Harvey and Kennedy on the
     * reversed graph. An instruction that never reaches the exit (an endless loop) gets {@link
     * #EXIT}.
     */
    private int[] postDominators() {
        // order: reverse post-order of the reversed graph, from the exit
        int n = size + 1; // node n-1 is the exit
        int exitNode = size;
        List<List<Integer>> preds = new ArrayList<>(); // successors in the reversed graph
        for (int i = 0; i < n; i++) {
            preds.add(new ArrayList<>());
        }
        for (int i = 0; i < size; i++) {
            for (int s : succ[i]) {
                preds.get(s == EXIT ? exitNode : s).add(i);
            }
        }
        int[] order = new int[n];
        int[] rank = new int[n];
        java.util.Arrays.fill(rank, -1);
        int count = 0;
        // iterative DFS over the reversed graph from the exit, recording post-order
        BitSet seen = new BitSet();
        int[] stack = new int[n];
        int[] child = new int[n];
        int sp = 0;
        stack[sp] = exitNode;
        child[sp] = 0;
        seen.set(exitNode);
        int[] post = new int[n];
        int postCount = 0;
        while (sp >= 0) {
            int node = stack[sp];
            List<Integer> next = preds.get(node);
            if (child[sp] < next.size()) {
                int m = next.get(child[sp]++);
                if (!seen.get(m)) {
                    seen.set(m);
                    sp++;
                    stack[sp] = m;
                    child[sp] = 0;
                }
            } else {
                post[postCount++] = node;
                sp--;
            }
        }
        for (int k = postCount - 1; k >= 0; k--) {
            order[count] = post[k];
            rank[post[k]] = count;
            count++;
        }
        int[] idom = new int[n];
        java.util.Arrays.fill(idom, -1);
        idom[exitNode] = exitNode;
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int k = 1; k < count; k++) {
                int b = order[k];
                int newIdom = -1;
                // b's predecessors in the reversed graph are its successors in the code
                for (int s : b == exitNode ? new int[0] : succ[b]) {
                    int p = s == EXIT ? exitNode : s;
                    if (idom[p] == -1) {
                        continue;
                    }
                    newIdom = newIdom == -1 ? p : intersect(idom, rank, p, newIdom);
                }
                if (newIdom != -1 && idom[b] != newIdom) {
                    idom[b] = newIdom;
                    changed = true;
                }
            }
        }
        int[] out = new int[size];
        for (int i = 0; i < size; i++) {
            out[i] = idom[i] == -1 || idom[i] == exitNode ? EXIT : idom[i];
        }
        return out;
    }

    private static int intersect(int[] idom, int[] rank, int a, int b) {
        while (a != b) {
            while (rank[a] > rank[b]) {
                a = idom[a];
            }
            while (rank[b] > rank[a]) {
                b = idom[b];
            }
        }
        return a;
    }

    /** Marks the instructions of every cycle: those on a path from a back edge's target to its source. */
    private void findLoops() {
        // a back edge goes to an instruction that can reach the edge's source: found by reachability
        for (int i = 0; i < size; i++) {
            for (int s : succ[i]) {
                if (s != EXIT && s <= i && reaches(s, i)) {
                    markCycle(s, i);
                }
            }
        }
    }

    private boolean reaches(int from, int to) {
        BitSet seen = new BitSet();
        java.util.ArrayDeque<Integer> todo = new java.util.ArrayDeque<>();
        todo.push(from);
        while (!todo.isEmpty()) {
            int x = todo.pop();
            if (x == to) {
                return true;
            }
            if (x == EXIT || seen.get(x)) {
                continue;
            }
            seen.set(x);
            for (int s : succ[x]) {
                todo.push(s);
            }
        }
        return false;
    }

    /** Marks every instruction on a path from {@code head} to {@code tail} that stays within the cycle. */
    private void markCycle(int head, int tail) {
        for (int x = 0; x < size; x++) {
            if (reaches(head, x) && reaches(x, tail)) {
                inLoop.set(x);
            }
        }
        inLoop.set(head);
        inLoop.set(tail);
    }
}
