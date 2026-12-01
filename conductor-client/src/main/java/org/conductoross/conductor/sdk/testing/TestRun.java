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
package org.conductoross.conductor.sdk.testing;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.Functions.Fn0;
import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.Functions.Proc0;
import org.conductoross.conductor.sdk.Functions.Proc1;
import org.conductoross.conductor.sdk.Query;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;

/**
 * An in-memory execution. Signals sent before {@link #result()} are delivered before the workflow
 * code starts; {@link #result()} runs the code to the end.
 */
public final class TestRun<R> {

    private final DurableTestEnvironment env;
    private final Method method;
    private final Object input;
    private final List<Object[]> signals = new ArrayList<>();
    private DirectEngine engine;
    private Object instance;
    private R result;
    private RuntimeException failure;
    /** The execution on the in-memory server; null in memory. */
    private WorkflowHandle<R> handle;
    private final Fn1<?, ?, R> workflow;
    private int generation;
    private boolean finished;

    TestRun(DurableTestEnvironment env, Method method, Object input, WorkflowHandle<R> handle, Fn1<?, ?, R> workflow) {
        this.env = env;
        this.method = method;
        this.input = input;
        this.handle = handle;
        this.workflow = workflow;
        this.generation = env.realPath() ? env.generation() : 0;
    }

    /** The execution's handle, through the environment's client now: made again after a restart. */
    private WorkflowHandle<R> handle() {
        env.ensureHosted();
        if (generation != env.generation()) {
            handle = env.attach(workflow, handle.workflowId());
            generation = env.generation();
        }
        return handle;
    }

    /** The execution's id: on the in-memory server, the server's; in memory, a test id. */
    public String workflowId() {
        return handle != null ? handle.workflowId() : engineId();
    }

    private String engineId() {
        run();
        return engine.workflowId();
    }

    /**
     * Sends a signal. In memory signals are applied before the code starts; on the in-memory
     * server, as a client sends one, to the running execution.
     */
    public <T, A> TestRun<R> signal(Proc1<T, A> handler, A argument) {
        if (handle != null) {
            handle().signal(handler, argument);
            return this;
        }
        signals.add(new Object[] {MethodRefs.resolve(handler), argument});
        return this;
    }

    public <T> TestRun<R> signal(Proc0<T> handler) {
        if (handle != null) {
            handle().signal(handler);
            return this;
        }
        signals.add(new Object[] {MethodRefs.resolve(handler), null});
        return this;
    }

    /**
     * Sends an update and returns the handler's value. In memory it is applied to the instance
     * before the run (or after it, on the finished instance); on the in-memory server, as a client
     * sends one, through the execution's handler lane.
     */
    @SuppressWarnings("unchecked")
    public <T, A, V> V update(Fn1<T, A, V> handler, A argument) {
        if (handle != null) {
            return handle().update(handler, argument);
        }
        Method m = MethodRefs.resolve(handler);
        if (m.getAnnotation(Update.class) == null) {
            throw new IllegalArgumentException(m.getName() + " is not an @Update handler");
        }
        return (V) Replayer.invokeHandler(instance(), m, Json.plain(argument));
    }

    /**
     * Runs a {@code @Query} handler on the workflow's state as it is now: before {@link #result},
     * with the signals and updates given so far; after it, as the run left it.
     */
    @SuppressWarnings("unchecked")
    public <T, V> V query(Fn0<T, V> handler) {
        if (handle != null) {
            return handle().query(handler);
        }
        Method m = MethodRefs.resolve(handler);
        if (m.getAnnotation(Query.class) == null) {
            throw new IllegalArgumentException(m.getName() + " is not a @Query handler");
        }
        Object value = Replayer.invokeHandler(instance(), m, null);
        return (V) Json.convert(Json.plain(value), m.getGenericReturnType());
    }

    /**
     * Runs the workflow to the end and returns its result. A run that fails throws what a client of
     * a server gets: {@link WorkflowFailedException}, with the reason the execution failed with (for
     * an exception the code threw, {@code "<SimpleName>: <message>"}, the exception as its cause).
     */
    public R result() {
        run();
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    /** Runs the workflow to the end once; a failure is kept for {@link #result}. */
    @SuppressWarnings("unchecked")
    private void run() {
        if (handle != null) {
            awaitServer();
            return;
        }
        if (engine == null) {
            WorkflowSpec spec = WorkflowSpec.forMethod(method);
            engine = new DirectEngine(env, "test-" + UUID.randomUUID());
            Object target = instance();
            for (Object[] s : signals) {
                Method handler = (Method) s[0];
                if (handler.getAnnotation(Signal.class) == null) {
                    throw new IllegalArgumentException(handler.getName() + " is not a @Signal handler");
                }
                Replayer.invokeHandler(target, handler, Json.plain(s[1]));
            }
            try {
                Object value = DirectEngine.runWorkflow(spec, target, DirectEngine.plainInput(method, input), engine);
                result = (R) Json.decodeOutput(Json.encodeOutput(value), method.getGenericReturnType());
            } catch (TaskFailure | WorkflowFailedException e) {
                failure = new WorkflowFailedException(e.getMessage());
            } catch (DurableTestEnvironment.SetupError e) {
                throw e; // the test is missing something: not how the execution ends
            } catch (RuntimeException e) {
                // as the server fails the execution: Replayer.errorOf
                failure = new WorkflowFailedException(e.getClass().getSimpleName() + ": " + e.getMessage());
                failure.initCause(e);
            }
        }
    }

    /** Waits for the execution on the in-memory server, letting its clock skip idle time meanwhile. */
    private void awaitServer() {
        if (finished) {
            return;
        }
        WorkflowHandle<R> h = handle();
        InMemoryServer server = env.server();
        server.waitingForResult(true);
        try {
            var future = h.resultAsync();
            long deadline = System.currentTimeMillis() + env.resultTimeout().toMillis();
            while (true) {
                try {
                    result = future.get(50, TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException e) {
                    if (server.stuck()) {
                        future.cancel(false);
                        throw new AssertionError("workflow " + handle.workflowId()
                                + " can never finish: nothing runs, nothing is due; the in-memory server holds:\n"
                                + server.describe(handle.workflowId()));
                    }
                    if (System.currentTimeMillis() > deadline) {
                        throw e;
                    }
                }
            }
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof WorkflowFailedException)) {
                throw e.getCause() instanceof RuntimeException re ? re : new IllegalStateException(e.getCause());
            }
            // the reason alone, as in memory: what the code threw, or the task failure it did not catch
            Object reason = server.call(() -> server.engine.workflowJson(handle.workflowId(), false))
                    .get("reasonForIncompletion");
            failure = new WorkflowFailedException(String.valueOf(reason));
            failure.initCause(e.getCause());
        } catch (TimeoutException e) {
            throw new AssertionError("workflow " + handle.workflowId() + " did not finish within "
                    + env.resultTimeout() + "; the in-memory server holds:\n" + server.describe(handle.workflowId()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            server.waitingForResult(false);
        }
        finished = true;
    }

    /** On the in-memory server: the execution's tasks, in the order they were scheduled. */
    private List<ServerEngine.Row> serverRows() {
        InMemoryServer server = env.server();
        return server.call(() -> {
            List<ServerEngine.Row> rows = new ArrayList<>(server.engine.runs.get(handle.workflowId()).rows);
            rows.sort((a, b) -> Integer.compare(a.seq, b.seq));
            return rows;
        });
    }

    private List<String> ranRefs() {
        if (handle == null) {
            return engine.ran;
        }
        LinkedHashSet<String> refs = new LinkedHashSet<>();
        for (ServerEngine.Row row : serverRows()) {
            refs.add(row.ref);
        }
        return new ArrayList<>(refs);
    }

    /**
     * What ran, for a test that needs to see why: on the in-memory server, every task it holds for
     * the execution with its status, input and output, and anything it could not do (a missing
     * stub, a task no worker polls); in memory, the reference names in the order they ran.
     */
    public String describe() {
        if (handle == null) {
            run();
            StringBuilder sb = new StringBuilder();
            for (String ref : engine.ran) {
                sb.append(ref);
                Map<String, Object> in = engine.inputs.get(ref);
                if (in != null) {
                    sb.append(" in=").append(in);
                }
                sb.append('\n');
            }
            return sb.toString();
        }
        return env.server().describe(handle.workflowId());
    }

    /** Whether a server step with this reference name ran (or was attempted). */
    public boolean ran(String ref) {
        run();
        return ranRefs().contains(ref);
    }

    /** Reference names that ran with this base: {@code base}, {@code base_2}, and so on. */
    public List<String> tasks(String base) {
        run();
        return ranRefs().stream().filter(r -> r.equals(base) || r.matches(Pattern.quote(base) + "_\\d+")).toList();
    }

    /**
     * The input a task was called with, as its worker would receive it ({@code ref} as {@link
     * #ranTasks} names it); null when no task of that name ran.
     */
    public Map<String, Object> inputOf(String ref) {
        run();
        if (handle != null) {
            Map<String, Object> input = null;
            for (ServerEngine.Row row : serverRows()) {
                if (row.ref.equals(ref)) {
                    input = row.input;
                }
            }
            return input;
        }
        return engine.inputs.get(ref);
    }

    /**
     * All reference names, in the order the in-memory engine ran them. It runs each lane started
     * with {@code async} to its end, one after another, and lists the fork and its join after them
     * ({@code [ta, tb, fork, fork_join]}); a server lists the fork first, and orders the lanes'
     * tasks as they happen to run. A server also adds a JOIN {@code <fork>_wait} when the code
     * joins a lane that is still running after its fork has moved on, which depends on timing and
     * is not listed here.
     */
    public List<String> ranTasks() {
        run();
        return List.copyOf(ranRefs());
    }

    private Object instance() {
        if (instance == null) {
            instance = env.newInstance(WorkflowSpec.forMethod(method));
        }
        return instance;
    }
}
