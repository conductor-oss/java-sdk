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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Functions;
import org.conductoross.conductor.sdk.HumanOutcome;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;
import com.netflix.conductor.sdk.workflow.task.OutputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;
import com.netflix.conductor.sdk.workflow.task.WorkflowInstanceIdInputParam;

/**
 * Runs workflow code in process, answering every server call at once: tasks call the registered
 * task objects (typically Mockito mocks), timers are skipped, forks run their lanes one after the
 * other, child workflows run inline, and HTTP, human, external and LLM steps answer from the test's
 * stubs. Reference names are derived exactly as against a server, so the graph is assertable.
 */
final class DirectEngine implements Engine {

    private final DurableTestEnvironment env;
    private final String workflowId;
    private final Set<String> used = new HashSet<>();
    final List<String> ran = new ArrayList<>();
    /**
     * Each step's input, by reference name: as its worker receives it, or for a step the server
     * runs (an LLM, HTTP or MCP call, say), as the server receives it, as on the in-memory server.
     */
    final Map<String, Map<String, Object>> inputs = new LinkedHashMap<>();
    private Group pendingGroup;
    private int blockingCalls;
    /** How far the run's clock is ahead of the wall clock: the timers it skipped. */
    private Duration skipped = Duration.ZERO;
    private boolean capture;

    DirectEngine(DurableTestEnvironment env, String workflowId) {
        this.env = env;
        this.workflowId = workflowId;
    }

    private static final class Group {
        final String forkName;
        final List<DirectFuture<?>> members = new ArrayList<>();
        boolean blocked;

        Group(String forkName) {
            this.forkName = forkName;
        }
    }

    private String alloc(String base) {
        String ref = base;
        for (int n = 2; used.contains(ref); n++) {
            ref = base + "_" + n;
        }
        used.add(ref);
        return ref;
    }


    private void settleGroup() {
        if (pendingGroup != null) {
            Group g = pendingGroup;
            pendingGroup = null;
            closeGroup(g);
        }
    }

    private void closeGroup(Group g) {
        if (g.blocked) {
            String fork = alloc(g.forkName != null ? g.forkName : "fork");
            ran.add(fork);
            ran.add(alloc(fork + "_join"));
        }
    }

    @Override
    public String workflowId() {
        return workflowId;
    }

    @Override
    public Object call(Command cmd) {
        if (capture) {
            throw new Command.Capture(cmd);
        }
        settleGroup();
        if (cmd.until != null && cmd.until.getAsBoolean()) {
            return HumanOutcome.condition(); // as Replayer.call: already true, no task
        }
        // numbered like Replayer.call: x, x_2, x_3 by how many came before
        String ref = alloc(cmd.ref());
        return execute(cmd, ref);
    }

    private Object execute(Command cmd, String ref) {
        ran.add(ref);
        inputs.put(ref, new LinkedHashMap<>(cmd.input));
        if (cmd.blocking()) {
            blockingCalls++;
        }
        return switch (cmd.kind) {
            case SIMPLE -> decode(cmd, invokeTask(cmd, ref));
            case SUB_WORKFLOW -> decode(cmd, Json.encodeOutput(child(cmd, ref)));
            case START_WORKFLOW, EVENT -> null;
            case WAIT -> {
                if (!cmd.emptyIsEmpty) {
                    waited(cmd.input); // a sleep: its time passes
                    yield null;
                }
                DurableTestEnvironment.Answer a = answer("external:", cmd, ref);
                if (a == null || a.timeout) {
                    waited(cmd.input); // nothing came: the whole timeout passed
                    yield Optional.empty();
                }
                yield Optional.ofNullable(Json.convert(a.value, cmd.resultType));
            }
            case HUMAN -> {
                DurableTestEnvironment.Answer a = answer("human:", cmd, ref);
                if (a == null || a.timeout) {
                    if (cmd.fields.get("taskDefinition") instanceof Map<?, ?> def
                            && def.get("timeoutSeconds") instanceof Number seconds) {
                        skipped = skipped.plusSeconds(seconds.longValue());
                    }
                    // with awaitUnless, signals were applied before the code started: only the timeout is left
                    yield cmd.until != null ? HumanOutcome.timeout() : Optional.empty();
                }
                Object answer = Json.convert(a.value, cmd.resultType);
                yield cmd.until != null ? HumanOutcome.answered(answer) : Optional.ofNullable(answer);
            }
            case HTTP -> {
                DurableTestEnvironment.Answer a = answer("http:", cmd, ref);
                if (a == null || a.failure != null) {
                    throw new TaskFailure(ref, "FAILED", a == null ? "no http stub for " + ref : a.failure);
                }
                yield Json.convertAnswer(Waits.parse(String.valueOf(a.value)), cmd.resultType);
            }
            case MCP_LIST, MCP_CALL, AGENT -> {
                String kind = cmd.kind == Command.Kind.AGENT ? "agent:" : "mcp:";
                DurableTestEnvironment.Answer a = answer(kind, cmd, ref);
                if (a == null || a.failure != null) {
                    throw new TaskFailure(ref, "FAILED", a == null ? "no stub for " + ref : a.failure);
                }
                if (cmd.outputKey != null) {
                    yield Json.convertAnswer(a.value, cmd.resultType);
                }
                yield decode(cmd, Json.encodeOutput(a.value));
            }
            case LLM -> {
                DurableTestEnvironment.Answer a = answer("llm:", cmd, ref);
                if (a == null || a.failure != null) {
                    throw new TaskFailure(ref, "FAILED", a == null ? "no llm stub for " + ref : a.failure);
                }
                Map<String, Object> output = DurableTestEnvironment.llmOutput(a.value, cmd.input);
                yield cmd.outputKey != null
                        ? Json.convertAnswer(output.get(cmd.outputKey), cmd.resultType)
                        : Json.convert(output, cmd.resultType);
            }
            case INDEX_TEXT -> null; // the server embeds and stores it: nothing comes back
            case SEARCH_INDEX -> {
                DurableTestEnvironment.Answer a = answer("search:", cmd, ref);
                if (a == null || a.failure != null) {
                    throw new TaskFailure(ref, "FAILED", a == null ? "no search stub for " + ref : a.failure);
                }
                yield Json.convert(Json.plain(a.value), cmd.resultType);
            }
        };
    }

    /** The stub for this call: one given for its numbered name (x_2), else for the name in the code (x). */
    private DurableTestEnvironment.Answer answer(String kind, Command cmd, String ref) {
        DurableTestEnvironment.Answer a = env.answers.get(kind + ref);
        return a != null || cmd.explicitRef == null ? a : env.answers.get(kind + cmd.explicitRef);
    }


    private Object decode(Command cmd, Map<String, Object> output) {
        Object v = cmd.outputKey != null
                ? Json.convert(output.get(cmd.outputKey), cmd.resultType)
                : Json.decodeOutput(output, cmd.resultType);
        return cmd.optional ? Optional.ofNullable(v) : v;
    }

    /**
     * Runs a child workflow to its end. One that fails reaches the parent as a server delivers it: a
     * {@link TaskFailure} of the parent's SUB_WORKFLOW task, FAILED, with the child's reason.
     */
    private Object child(Command cmd, String ref) {
        if (cmd.childMethod == null) {
            // a child by name or by a definition the code built: no workflow code here to run
            DurableTestEnvironment.Answer a = answer("child:", cmd, ref);
            if (a == null || a.failure != null) {
                throw new TaskFailure(ref, "FAILED", a == null
                        ? "no child stub for " + ref + "; give one with env.child(\"" + cmd.ref() + "\")" : a.failure);
            }
            return a.value;
        }
        try {
            return env.runChild(cmd.childMethod, cmd.childArgs);
        } catch (DurableTestEnvironment.SetupError e) {
            throw e;
        } catch (TaskFailure | WorkflowFailedException e) {
            throw new TaskFailure(ref, "FAILED", e.getMessage());
        } catch (RuntimeException e) {
            throw new TaskFailure(ref, "FAILED", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Map<String, Object> invokeTask(Command cmd, String ref) {
        DurableTestEnvironment.TaskStub stub = env.taskStub(ref, cmd.explicitRef, cmd.name);
        if (stub != null) {
            return stubbed(stub, cmd, ref);
        }
        Method method = cmd.method;
        Object target;
        Object[] args;
        if (method != null) {
            target = env.taskObjectFor(method.getDeclaringClass());
            args = cmd.args;
        } else {
            Map.Entry<Object, Method> found = env.taskByName(cmd.name);
            target = found.getKey();
            method = found.getValue();
            String[] names = MethodRefs.taskParameterNames(method);
            args = new Object[names.length];
            for (int i = 0; i < names.length; i++) {
                Object v = names[i] == null ? null : cmd.input.get(names[i]);
                args[i] = v == null && method.getParameterTypes()[i].isPrimitive()
                        ? Json.convert(0, method.getGenericParameterTypes()[i])
                        : Json.convert(v, method.getGenericParameterTypes()[i]);
            }
        }
        // as a worker fills it: the execution's id, not the input
        java.lang.reflect.Parameter[] params = method.getParameters();
        for (int i = 0; i < params.length; i++) {
            if (params[i].isAnnotationPresent(WorkflowInstanceIdInputParam.class)) {
                args = args == cmd.args ? args.clone() : args;
                args[i] = workflowId;
            }
        }
        int retries = retries(method);
        method.setAccessible(true);
        for (int attempt = 0; ; attempt++) {
            try {
                return workerOutput(method, method.invoke(target, args));
            } catch (InvocationTargetException e) {
                Throwable c = e.getCause();
                boolean terminal = c instanceof NonRetryableException;
                if (terminal || attempt >= retries) {
                    throw new TaskFailure(
                            ref,
                            terminal ? "FAILED_WITH_TERMINAL_ERROR" : "FAILED",
                            c.getMessage() == null ? c.toString() : c.getMessage());
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** A task's output as its worker writes it: under its {@code @OutputParam} name, if it has one. */
    private static Map<String, Object> workerOutput(Method method, Object result) {
        OutputParam named = method.getAnnotatedReturnType().getAnnotation(OutputParam.class);
        if (named != null && result != null) {
            Map<String, Object> output = new LinkedHashMap<>();
            output.put(named.value(), Json.plain(result));
            return output;
        }
        return Json.encodeOutput(result);
    }

    /**
     * Retried like the server retries a task: the {@code @WorkerTask} retry count (default 3),
     * except after a {@link NonRetryableException}. Delays are skipped.
     */
    private static int retries(Method method) {
        WorkerTask wt = method == null ? null : method.getAnnotation(WorkerTask.class);
        return wt != null && wt.retryCount() >= 0 ? wt.retryCount() : 3;
    }

    /** A task answered by its stub, retried as its worker's answers would be. */
    private Map<String, Object> stubbed(DurableTestEnvironment.TaskStub stub, Command cmd, String ref) {
        stub.requireAnswer();
        int retries = retries(cmd.method);
        for (int attempt = 0; ; attempt++) {
            try {
                return Json.encodeOutput(stub.answer(new LinkedHashMap<>(cmd.input)));
            } catch (NonRetryableException e) {
                throw new TaskFailure(ref, "FAILED_WITH_TERMINAL_ERROR", e.getMessage() == null ? e.toString() : e.getMessage());
            } catch (RuntimeException e) {
                if (attempt >= retries) {
                    throw new TaskFailure(ref, "FAILED", e.getMessage() == null ? e.toString() : e.getMessage());
                }
            }
        }
    }

    @Override
    public Object switchOn(String name, Object value, Map<String, Supplier<?>> cases, Supplier<?> otherwise) {
        settleGroup();
        ran.add(alloc(name));
        Object plain = Json.plain(value);
        String key = plain == null ? "null" : String.valueOf(plain);
        Supplier<?> body = cases.containsKey(key) ? cases.get(key) : otherwise;
        if (body == null) {
            throw new WorkflowFailedException("switch " + name + " has no case for " + key);
        }
        Object result = body.get();
        settleGroup(); // lanes the case started are forked inside it, as Replayer forks them
        return result;
    }

    @Override
    public Object once(String name, Supplier<?> supplier) {
        settleGroup();
        ran.add(alloc(name));
        // as against a server: the code gets the value read back from its JSON, so a value that
        // would come back different, or not at all, on a re-run shows in the test
        return Json.recorded(Json.record(supplier.get()), supplier.getClass().getClassLoader());
    }

    @Override
    public Instant now() {
        settleGroup();
        ran.add(alloc("now"));
        return clock();
    }

    /** The run's time: the wall clock plus every timer the run skipped. */
    private Instant clock() {
        return Instant.now().plus(skipped);
    }

    /** A WAIT's time passes: its {@code duration}, or up to its {@code until}. */
    private void waited(Map<String, Object> input) {
        Duration duration = Waits.duration(input);
        Instant until = Waits.until(input);
        if (duration != null) {
            skipped = skipped.plus(duration);
        } else if (until != null && clock().isBefore(until)) {
            skipped = skipped.plus(Duration.between(clock(), until));
        }
    }

    @Override
    public double random() {
        settleGroup();
        ran.add(alloc("random"));
        return ThreadLocalRandom.current().nextDouble();
    }

    @Override
    public <T> Future<T> async(Supplier<T> body) {
        if (pendingGroup == null) {
            pendingGroup = new Group(null);
        }
        return run(pendingGroup, body);
    }

    private <T> DirectFuture<T> run(Group g, Supplier<T> body) {
        int before = blockingCalls;
        Group saved = pendingGroup;
        pendingGroup = null;
        DirectFuture<T> p = new DirectFuture<>(this);
        try {
            p.value = body.get();
        } catch (RuntimeException e) {
            p.error = e;
        }
        pendingGroup = saved;
        if (blockingCalls > before) {
            g.blocked = true;
        }
        g.members.add(p);
        return p;
    }

    @Override
    public void join(List<? extends Future<?>> branches) {
        settleGroup();
        for (Future<?> f : branches) {
            if (f instanceof DirectFuture<?> p && p.error != null) {
                throw p.error;
            }
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public <I, R> List<R> fanOut(String name, List<I> items, Function<I, R> body) {
        settleGroup();
        Group g = new Group(name);
        for (I item : items) {
            run(g, () -> body.apply(item));
        }
        closeGroup(g);
        List<R> results = new ArrayList<>();
        for (DirectFuture<?> p : g.members) {
            if (p.error != null) {
                throw p.error;
            }
            results.add((R) p.value);
        }
        return results;
    }

    @Override
    public boolean awaitCondition(BooleanSupplier condition, Duration timeout) {
        settleGroup();
        if (condition.getAsBoolean()) {
            return true;
        }
        ran.add(alloc("condition"));
        blockingCalls++;
        // signals and updates were applied before the code started: nothing can make it true now
        skipped = skipped.plus(timeout);
        return false;
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public Object repeatUntil(Supplier<?> body, Functions.Pred<?> condition, Backoff backoff) {
        settleGroup();
        Command check;
        capture = true;
        try {
            body.get();
            throw new IllegalArgumentException("the repeatUntil body must make exactly one task call");
        } catch (Command.Capture c) {
            check = c.command;
            check.assertRepeatable();
        } finally {
            capture = false;
        }
        String property = MethodRefs.propertyName(MethodRefs.resolve(condition));
        boolean booleanResult = (check.resultType == Boolean.class || check.resultType == boolean.class)
                && property.equals("booleanValue");
        if (Json.isWrapped(check.resultType) && !booleanResult) {
            throw new IllegalArgumentException(
                    "repeatUntil needs a result with properties, not " + check.resultType.getTypeName());
        }
        String loopRef = alloc("poll");
        String checkRef = loopRef + "_check";
        used.add(loopRef + "_backoff");
        used.add(loopRef + "_wait");
        used.add(checkRef);
        ran.add(loopRef);
        Object result = null;
        TaskFailure failed = null;
        for (int i = 0; i < backoff.attempts(); i++) {
            // the server waits out the backoff before each check (Replayer.loopEntry)
            long wait = Math.round(backoff.interval().toSeconds() * Math.pow(backoff.factor(), i));
            skipped = skipped.plusSeconds(Math.max(1, Math.min(wait, backoff.max().toSeconds())));
            try {
                result = execute(check, checkRef);
                failed = null;
            } catch (TaskFailure e) {
                // the loop goes on to its next attempt, as the server's does
                result = null;
                failed = e;
                continue;
            }
            if (result != null && ((Functions.Pred) condition).test(result)) {
                break;
            }
        }
        if (failed != null) {
            throw failed; // the last check failed: the code gets its failure, as against a server
        }
        return result;
    }

    @Override
    public List<Object> forEach(String name, List<?> items, Command task, String itemParameter) {
        settleGroup();
        List<Object> results = new ArrayList<>();
        if (items.isEmpty()) {
            return results;
        }
        String loopRef = alloc(name);
        String taskRef = loopRef + "_task";
        used.add(taskRef);
        ran.add(loopRef);
        blockingCalls++;
        for (Object item : items) {
            task.input.put(itemParameter, Json.plain(item));
            task.args = new Object[] {item};
            results.add(execute(task, taskRef));
        }
        return results;
    }

    /** A branch run inline: done by the time async returns. */
    private static final class DirectFuture<T> implements Future<T> {
        private final DirectEngine engine;
        T value;
        RuntimeException error;

        DirectFuture(DirectEngine engine) {
            this.engine = engine;
        }

        /** Waits for the lane, a JOIN on a server: the lanes started so far are forked first. */
        @Override
        public T get() throws ExecutionException {
            engine.settleGroup();
            if (error != null) {
                throw new ExecutionException(error);
            }
            return value;
        }

        @Override
        public T get(long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException(
                    "workflow code waits for a branch with join(...) or get(); a deadline on the wait is not supported");
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public boolean isDone() {
            return true;
        }
    }

    static Object runWorkflow(WorkflowSpec spec, Object instance, Map<String, Object> input, DirectEngine engine) {
        Engine previous = Engine.CURRENT.get();
        Engine.CURRENT.set(engine);
        try {
            return spec.method.invoke(instance, WorkflowSpec.decodeInput(spec.method, input));
        } catch (InvocationTargetException e) {
            Throwable c = e.getCause();
            if (c instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(c);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        } finally {
            // lanes nothing joined before the method ended: forked, with a detached join
            engine.settleGroup();
            Engine.CURRENT.set(previous);
        }
    }
}
