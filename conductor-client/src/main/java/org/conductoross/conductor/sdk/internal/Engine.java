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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Functions;

/**
 * What workflow code can ask of whatever is running it. The static API in {@code Conductor}
 * forwards every call to the engine bound to the current thread: the replay engine when the code
 * runs against a server, the in-memory engine in tests.
 */
public interface Engine {

    /**
     * A call to the server: returns its result decoded, or throws TaskFailure. A call that needs
     * no result (an event, a workflow started without waiting) returns null at once.
     */
    Object call(Command command);

    Object once(String name, Supplier<?> supplier);

    Instant now();

    double random();

    <T> Future<T> async(Supplier<T> body);

    void join(List<? extends Future<?>> branches);

    <I, R> List<R> fanOut(String name, List<I> items, Function<I, R> body);

    boolean awaitCondition(BooleanSupplier condition, Duration timeout);

    Object repeatUntil(Supplier<?> body, Functions.Pred<?> condition, Backoff backoff);

    /** Runs one task per item, sequentially, on the server (a DO_WHILE over the items). */
    List<Object> forEach(String name, List<?> items, Command task, String itemParameter);

    /**
     * A SWITCH on {@code value}: emits the switch with every declared case so the graph shows
     * all branches, runs the body of the case the value selects (or {@code otherwise}), and
     * returns what it returned. Cases are keyed by the value's string form. An engine that
     * replays runs the case the execution recorded for this switch, once it has recorded one,
     * whatever the value is now.
     */
    Object switchOn(String name, Object value, Map<String, Supplier<?>> cases, Supplier<?> otherwise);

    /**
     * Whether the {@code doWhile} named {@code name} runs another pass. The condition is always
     * evaluated; an engine that replays answers with what the execution recorded for this pass.
     */
    default boolean loopAgain(String name, BooleanSupplier condition) {
        return condition.getAsBoolean();
    }

    String workflowId();

    // ------------------------------------------------------------------ binding

    /** Throws when the engine is shutting this code down and no call may take effect. */
    default void assertRunning() {}

    ThreadLocal<Engine> CURRENT = new ThreadLocal<>();

    static Engine current() {
        Engine engine = CURRENT.get();
        if (engine == null) {
            throw new IllegalStateException(outsideWorkflowCode());
        }
        engine.assertRunning();
        return engine;
    }

    /**
     * Why a workflow call made with no workflow running fails: the call, where it was made, and,
     * when that is a {@code @WorkerTask} method, that a worker task is not workflow code.
     */
    private static String outsideWorkflowCode() {
        StackWalker.StackFrame[] sdkAndCaller = new StackWalker.StackFrame[2];
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).forEach(f -> {
            if (sdkAndCaller[1] != null) {
                return;
            }
            if (f.getClassName().startsWith("org.conductoross.conductor.sdk.")) {
                sdkAndCaller[0] = f; // the outermost SDK frame so far: the call the code made
            } else {
                sdkAndCaller[1] = f;
            }
        });
        StackWalker.StackFrame call = sdkAndCaller[0];
        StackWalker.StackFrame caller = sdkAndCaller[1];
        String what = call == null ? "this call"
                : call.getDeclaringClass().getSimpleName() + "." + call.getMethodName() + "(...)";
        if (caller == null) {
            return what + " is only valid inside a @Workflow method that Conductor runs";
        }
        String where = caller.getDeclaringClass().getSimpleName() + "." + caller.getMethodName()
                + " (" + caller.getFileName() + ":" + caller.getLineNumber() + ")";
        boolean inWorkerTask = false;
        for (java.lang.reflect.Method m : caller.getDeclaringClass().getDeclaredMethods()) {
            if (m.getName().equals(caller.getMethodName())
                    && m.isAnnotationPresent(com.netflix.conductor.sdk.workflow.task.WorkerTask.class)) {
                inWorkerTask = true;
            }
        }
        if (inWorkerTask) {
            return what + " was called in " + where + ", a @WorkerTask method. A worker task runs as ordinary"
                    + " Java on the worker, not as workflow code, so Conductor's workflow calls do not work there:"
                    + " make the call in the @Workflow method, or do the work with plain Java in the task (an HTTP"
                    + " client for an HTTP call, say)";
        }
        return what + " was called in " + where + ", which no workflow is running: it is only valid inside a"
                + " @Workflow method that Conductor runs, on a worker hosting it or in a DurableTestEnvironment";
    }
}
