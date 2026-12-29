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

import java.io.Serializable;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * The loops of the code the calling code is inside: a {@code doWhile}, or a {@code forEach} whose
 * body is code. Every call made from its body or condition is in it, so the call stack says which
 * loops a call is in, through lambdas and helper methods. A plain Java loop is code, not one of
 * them. A step's loops only name what the execution diagram groups: nothing depends on them when
 * the code is replayed.
 */
public final class CodeLoops {

    private static final StackWalker WALKER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    /**
     * The {@code doWhile} loops running on this thread, by the compiled method of each body and
     * condition (class, method name and descriptor), innermost last.
     */
    private static final ThreadLocal<Map<String, Deque<String>>> NAMED = ThreadLocal.withInitial(HashMap::new);
    /** The pass each running {@code doWhile} is in, by name, from 1. */
    private static final ThreadLocal<Map<String, Integer>> PASSES = ThreadLocal.withInitial(HashMap::new);
    /** The number of passes of a running loop that knows it beforehand: a forEach's items. */
    private static final ThreadLocal<Map<String, Integer>> ITEMS = ThreadLocal.withInitial(HashMap::new);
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

        /** The loop makes this many passes, one per item, whether or not each calls anything. */
        public void items(int count) {
            ITEMS.get().put(name, count);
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
            ITEMS.get().remove(name);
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

    /** The number of items of a running {@code forEach} of this name, or null when none is running. */
    public static Integer items(String name) {
        return ITEMS.get().get(name);
    }

    /** The pass a running loop of this name is in, from 1, or null when none is running. */
    public static Integer namedPass(String name) {
        return PASSES.get().get(name);
    }

    /** The loop a method runs in, if it is the body or condition of a running {@code doWhile} or {@code forEach}. */
    public static List<String> named(Class<?> type, String method, String descriptor) {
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
            path.addAll(0, named(frame.getDeclaringClass(), frame.getMethodName(), frame.getDescriptor()));
        });
        for (String name : FRAMELESS.get()) {
            if (!path.contains(name)) {
                path.add(name);
            }
        }
        return List.copyOf(path);
    }
}
