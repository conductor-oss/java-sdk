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
package org.conductoross.conductor.sdk;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Functions.Fn0;
import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.Functions.Fn2;
import org.conductoross.conductor.sdk.Functions.Fn3;
import org.conductoross.conductor.sdk.Functions.Fn4;
import org.conductoross.conductor.sdk.Functions.Pred;
import org.conductoross.conductor.sdk.Functions.Proc0;
import org.conductoross.conductor.sdk.Functions.Proc1;
import org.conductoross.conductor.sdk.Functions.Proc2;
import org.conductoross.conductor.sdk.Functions.Proc3;
import org.conductoross.conductor.sdk.Functions.Proc4;
import org.conductoross.conductor.sdk.Functions.VoidWorkflowCall;
import org.conductoross.conductor.sdk.Functions.WorkflowCall;
import org.conductoross.conductor.sdk.internal.ActionCase;
import org.conductoross.conductor.sdk.internal.CodeLoops;
import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.LambdaCalls;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.TaskStubs;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.WorkflowStubs;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;

import tools.jackson.core.type.TypeReference;

/**
 * Native workflows for Conductor.
 *
 * <p>Inside a {@link Workflow} method, a call to a {@code @WorkerTask} method of a task class the
 * workflow takes in its constructor, or of the workflow's own class, and the static methods of this
 * class, are the workflow's calls to the server: each one becomes a task in the execution's graph.
 * Everything else in the method is ordinary Java. Import the static methods statically:
 *
 * <pre>{@code
 * import static Conductor.*;
 *
 * public class OrderWorkflow {
 *     private final PaymentTasks payments; // a stub Conductor passes: its calls schedule the tasks
 *
 *     public OrderWorkflow(PaymentTasks payments) {
 *         this.payments = payments;
 *     }
 *
 *     @Workflow(name = "order", version = 1)
 *     public OrderResult process(OrderRequest order) {
 *         Payment payment = payments.charge(order.id(), order.total());
 *         if (payment.declined()) return OrderResult.declined();
 *         sleep(Duration.ofMinutes(5));
 *         return OrderResult.ok(payment);
 *     }
 * }
 * }</pre>
 *
 * <p>Outside workflow code, an instance of this class runs native workflows over a {@link
 * ConductorClient}: create one with {@link #of(ConductorClient)}, run workflows and tasks with
 * {@link #host}, and start executions with {@link #start}. The client is configured as for any
 * Conductor client (its builder, {@link ConductorClient#fromEnvironment()}, an Orkes {@code
 * ApiClient} with keys, or the Spring bean), and stays its creator's to shut down.
 *
 * <pre>{@code
 * ConductorClient client = ConductorClient.fromEnvironment();
 * try (Conductor conductor = Conductor.of(client)) {
 *     conductor.host().workflows(OrderWorkflow.class).tasks(new PaymentTasks()).startHosting();
 *     OrderResult result = conductor.execute(OrderWorkflow::process, order, Duration.ofMinutes(1));
 * }
 * client.shutdown();
 * }</pre>
 *
 * <p>Rules for workflow code: anything non-deterministic or with a side effect that is not a task
 * goes through {@link #once}, {@link #now} or {@link #random}; blocking I/O belongs in tasks.
 */
public final class Conductor implements AutoCloseable {


    // ================================================================== workflow code

    /**
     * A task stub: an instance of a class with {@code @WorkerTask} methods whose calls schedule
     * those tasks. Conductor passes one for each task-class parameter of a workflow's
     * constructor; this is for a factory given to {@code conductor.host().workflows(Type.class, factory)},
     * when the constructor also takes something else:
     *
     * <pre>{@code
     * conductor.host().workflows(OrderWorkflow.class, () -> new OrderWorkflow(Conductor.stub(OrderTasks.class), config))
     * }</pre>
     */
    public static <T> T stub(Class<T> taskClass) {
        return TaskStubs.stub(taskClass);
    }

    /** A task by name: for names known only at runtime, or tasks owned by another team. */
    public static TaskCall task(String name) {
        return new TaskCall(name);
    }

    // ------------------------------------------------------------------ values recorded once

    /** Runs the supplier here, once, and records the result; a re-run returns the recorded value. */
    @SuppressWarnings("unchecked")
    public static <T> T once(String name, Supplier<T> supplier) {
        return (T) Engine.current().once(name, supplier);
    }

    /** Runs the action here, once: a re-run does not run it again. */
    public static void once(String name, Runnable action) {
        Engine.current().once(name, () -> {
            action.run();
            return true;
        });
    }

    /** The current time, recorded so that a re-run sees the same instant. */
    public static Instant now() {
        return Engine.current().now();
    }

    /** A random number in [0, 1), recorded. */
    public static double random() {
        return Engine.current().random();
    }

    /** The id of the execution this code is running for. */
    public static String workflowId() {
        return Engine.current().workflowId();
    }

    // ------------------------------------------------------------------ parallelism

    /**
     * Runs the block as a parallel branch (a lane of its own in a FORK_JOIN) and carries on without
     * waiting for it. The branch's result is a {@link Future}: wait with {@link #join} and read it
     * with {@link Future#resultNow()}, or wait and read at once with {@link Future#get()}, which
     * wraps what the branch threw in an {@link ExecutionException}. For one
     * branch per item of a list, waited for together, use {@link #fanOut}.
     *
     * <pre>{@code
     * Future<Quote> a = async(() -> tasks.quote("a"));
     * Future<Quote> b = async(() -> tasks.quote("b"));
     * join(a, b);                                   // the branches' failures are thrown here
     * Quote best = cheaper(a.resultNow(), b.resultNow());
     * }</pre>
     *
     * The wait is durable: the workflow pauses on a JOIN and no thread waits. A branch cannot be
     * cancelled ({@code cancel} returns false), and {@code get(timeout, unit)} is not supported. A
     * branch that is never joined still runs, the workflow stays running until it finishes, and its
     * failure does not fail the workflow.
     */
    public static <T> Future<T> async(Supplier<T> body) {
        return Engine.current().async(body);
    }

    /** As {@link #async(Supplier)}, for a branch that returns nothing: its future's value is {@code null}. */
    public static Future<Void> async(Runnable body) {
        return Engine.current().async(() -> {
            body.run();
            return null;
        });
    }

    /**
     * Waits for the given branches and everything they started, then throws the first failure
     * among them, in the order given, as the branch threw it (a {@link TaskFailure}, say).
     */
    public static void join(Future<?>... branches) {
        Engine.current().join(List.of(branches));
    }

    /**
     * Waits for the given branches and everything they started, then throws the first failure
     * among them, in the order given, as the branch threw it (a {@link TaskFailure}, say).
     */
    public static <T> void join(List<Future<T>> branches) {
        Engine.current().join(branches);
    }

    /**
     * Runs the body once per item, in parallel, each item a branch of a FORK_JOIN, and waits for
     * them all: returns the results in item order, as {@link #forEach} does for items one after
     * another. A failed item throws here, as the item threw it. On a replay the recorded results
     * are paired with the items by position, so the list must hold the same items in the same
     * order on every run.
     */
    public static <I, R> List<R> fanOut(String name, List<I> items, Function<I, R> body) {
        return Engine.current().fanOut(name, new ArrayList<>(items), body);
    }

    public static <I, R> List<R> fanOut(List<I> items, Function<I, R> body) {
        return fanOut("fanout", items, body);
    }

    /**
     * As {@link #fanOut}, for a body that returns nothing, such as {@code fanOutEach("process",
     * items, item -> process(item))}: runs it once per item, in parallel, and waits for them all.
     */
    public static <I> void fanOutEach(String name, List<I> items, Functions.ItemAction<I> body) {
        Engine.current().fanOut(name, new ArrayList<>(items), item -> {
            body.accept(item);
            return null;
        });
    }

    public static <I> void fanOutEach(List<I> items, Functions.ItemAction<I> body) {
        fanOutEach("fanout", items, body);
    }

    // ------------------------------------------------------------------ control flow helpers

    /**
     * A switch the engine can see. Declares every case up front, so the execution's graph shows
     * the decision with all its branches and which one the value took (a SWITCH task, with the
     * taken case in its output); the body of the taken case runs as ordinary workflow code, and
     * its calls appear inside that branch.
     *
     * <pre>{@code
     * switchOn("oddEvenDecision", stats.oddEven())
     *     .when("0", () -> { tasks.even(); })
     *     .when("1", () -> { tasks.odd(); })
     *     .otherwise(() -> notes.add("unexpected"))
     *     .run();
     *
     * String carrier = switchOn("region", region)
     *     .when("eu", () -> tasks.euCarrier(item))
     *     .otherwise(() -> tasks.hold(item))
     *     .get();
     * }</pre>
     *
     * A case with no task calls is an empty branch; a value no case handles runs {@code otherwise},
     * or fails the workflow when there is none. Plain {@code if}/{@code else} remains ordinary
     * code; use this when the branch should be visible in the execution.
     */
    public static SwitchStart switchOn(String name, Object value) {
        return new SwitchStart(name, value);
    }

    /** A switch before its first case; the first case's body fixes the result type. */
    public static final class SwitchStart {
        private final String name;
        private final Object value;

        SwitchStart(String name, Object value) {
            this.name = name;
            this.value = value;
        }

        /** The body for this case; the key is compared with the value's string form. */
        public <R> Switch<R> when(Object key, Functions.CaseBody<R> body) {
            return new Switch<R>(name, value).when(key, body);
        }

        public Switch<Void> when(Object key, Functions.CaseAction body) {
            return new Switch<Void>(name, value).when(key, body);
        }
    }

    /** A switch under construction; see {@link #switchOn(String, Object)}. */
    public static final class Switch<T> {
        private final String name;
        private final Object value;
        private final LinkedHashMap<String, Supplier<?>> cases = new LinkedHashMap<>();
        private Supplier<?> otherwise;

        Switch(String name, Object value) {
            this.name = name;
            this.value = value;
        }

        /**
         * The body for this case. The key and the value are compared in their JSON form, as the
         * server sees them: an enum by its name, whatever its {@code toString()}.
         */
        public Switch<T> when(Object key, Functions.CaseBody<? extends T> body) {
            if (cases.putIfAbsent(String.valueOf(Json.plain(key)), body) != null) {
                throw new IllegalArgumentException("case " + key + " of " + name + " is declared twice");
            }
            return this;
        }

        public Switch<T> when(Object key, Functions.CaseAction body) {
            return when(key, new ActionCase<T>(body));
        }

        /** The body when no case matches; without it an unmatched value fails the workflow. */
        public Switch<T> otherwise(Functions.CaseBody<? extends T> body) {
            this.otherwise = body;
            return this;
        }

        public Switch<T> otherwise(Functions.CaseAction body) {
            return otherwise(new ActionCase<T>(body));
        }

        /** Runs the taken case and returns its value. */
        @SuppressWarnings("unchecked")
        public T get() {
            return (T) Engine.current().switchOn(name, value, cases, otherwise);
        }

        /** Runs the taken case. */
        public void run() {
            get();
        }
    }

    /** Waits on the server (a WAIT task); the code resumes when the timer fires. */
    public static void sleep(Duration duration) {
        Command wait = new Command(Command.Kind.WAIT, "sleep");
        wait.input.put("duration", Entries.duration(duration));
        wait.resultType = Void.class;
        Engine.current().call(wait);
    }

    /**
     * Waits on the server until the given instant (a WAIT task with {@code until}). The server
     * resolves {@code until} to the minute, so the wait ends at the start of the minute after
     * {@code when} at the latest.
     */
    public static void sleepUntil(Instant when) {
        Instant minute = when.truncatedTo(ChronoUnit.MINUTES);
        if (minute.isBefore(when)) {
            minute = minute.plus(Duration.ofMinutes(1));
        }
        String until = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'")
                .withZone(ZoneOffset.UTC)
                .format(minute);
        Command wait = new Command(Command.Kind.WAIT, "sleep_until");
        wait.input.put("until", until);
        wait.resultType = Void.class;
        Engine.current().call(wait);
    }

    /**
     * Runs a task once per item, one after another, on the server (a DO_WHILE over the items),
     * and returns the results in order (a task that returns nothing gives {@code null} for each).
     * The code is woken once, when all items are done. The task is a method reference, such as
     * {@code forEach("process", items, this::process)} for a task that takes the item as its only
     * parameter, or a lambda whose body is one task call, such as {@code forEach("deposits",
     * amounts, amount -> deposit(amount, toAccount, txnId))}: each argument is the item, a value
     * computed before {@code forEach}, or a constant; the task runs on the server for each item.
     * Any other body, such as one with an {@code if}, several calls or a computed argument, runs as
     * a loop of the code, as {@link #doWhile} does: the body runs here once per item, in order, and
     * the execution draws a DO_WHILE named {@code name} with one iteration per item, each showing
     * the tasks its item's pass called; it returns a list of nulls. For items in parallel, use
     * {@link #fanOut}.
     *
     * <p>The items are read once, here: {@code @Signal} and {@code @Update} handlers and
     * {@code @Variable} changes made later do not reach the loop, and a {@code @Query} sees the
     * values from when the loop started.
     */
    @SuppressWarnings("unchecked")
    public static <I, R> List<R> forEach(String name, List<I> items, Functions.ItemTask<I> task) {
        LambdaCalls.ItemCall call = LambdaCalls.item(task);
        if (call == null) {
            // a body that is code: a loop of the code, as doWhile is, one pass per item
            CodeLoops.Named loop = CodeLoops.enter(name, task);
            loop.items(items.size());
            try {
                for (int k = 0; k < items.size(); k++) {
                    if (k > 0) {
                        loop.nextPass();
                    }
                    task.apply(items.get(k));
                }
            } finally {
                loop.leaveFrameless();
            }
            loop.leave();
            return new ArrayList<>(Collections.nCopies(items.size(), null));
        }
        Command command = TaskStubs.taskCommand(call.task(), call.args());
        String itemParameter = MethodRefs.taskParameterNames(call.task())[call.item()];
        command.input.remove(itemParameter);
        return (List<R>) (List<?>) Engine.current().forEach(name, new ArrayList<>(items), command, itemParameter);
    }

    public static <I, R> List<R> forEach(List<I> items, Functions.ItemTask<I> task) {
        return forEach("for_each", items, task);
    }

    /**
     * Repeats a single task call on the server until the condition holds or the attempts run out,
     * waiting between attempts (a DO_WHILE with a WAIT). The code is woken once, at the end. The
     * condition is a method reference to a boolean property of the result, e.g. {@code
     * JobStatus::done}, so that the server can evaluate it.
     *
     * <p>Returns the last result: the one the condition held for, or, when the attempts ran out,
     * the last one, the condition still false. A check that failed is retried as a task; when the
     * last attempt's check failed, this throws its {@link TaskFailure}.
     *
     * <p>The call's input is evaluated once, here: {@code @Signal} and {@code @Update} handlers and
     * {@code @Variable} changes do not reach the passes, and a {@code @Query} sees the values from
     * when the loop started. A loop that must react to messages is a plain Java loop or a {@link
     * #doWhile}, under the server's cap.
     */
    @SuppressWarnings("unchecked")
    public static <T> T repeatUntil(Supplier<T> body, Pred<T> until, Backoff backoff) {
        return (T) Engine.current().repeatUntil(body, until, backoff);
    }

    /**
     * A loop the execution shows as one, named: runs {@code body}, then runs it again while {@code
     * condition} holds, as a Java {@code do}-{@code while} does. The body is ordinary workflow code:
     * it may call tasks, branch, fork, start sub workflows and loop again, and each call wakes the
     * code as usual. The execution diagram draws the calls as one loop named {@code name}, with an
     * iteration for each pass showing the tasks that ran in it. A plain Java loop is code and draws
     * nothing of its own: only its calls.
     *
     * <pre>{@code
     * doWhile("poll_shipment", () -> {
     *     status = tasks.shipmentStatus(orderId);
     *     if (!status.delivered()) {
     *         sleep(Duration.ofHours(1));
     *     }
     * }, () -> !status.delivered());
     * }</pre>
     *
     * For one task the server repeats on its own, waking the code once at the end, use {@link
     * #forEach} or {@link #repeatUntil}.
     *
     * <p>As in a plain Java loop, each task call, branch and wait in the body adds entries to the
     * execution's definition, which the server caps at
     * {@code conductor.app.nativeWorkflow.maxDefinitionTasks}. A continuation that would pass the
     * cap fails the execution, and a retry cannot recover it.
     */
    public static void doWhile(String name, Functions.CaseAction body, Functions.Condition condition) {
        CodeLoops.Named loop = CodeLoops.enter(name, body, condition);
        // no engine outside workflow code (a handler, say): a plain loop there, as nothing replays it
        Engine engine = Engine.CURRENT.get();
        try {
            while (true) {
                body.run();
                if (!(engine == null ? condition.getAsBoolean() : engine.loopAgain(name, condition))) {
                    break;
                }
                loop.nextPass();
            }
        } finally {
            loop.leaveFrameless();
        }
        // not in a finally: when the body throws, the mark of where it threw is still in the loop
        loop.leave();
    }

    /**
     * Waits until the condition, typically over variables a signal handler changes, holds; returns
     * whether it holds at the end of the wait. A condition that throws when it is checked after a
     * signal or update counts as false, and the exception is logged; one that throws when the
     * workflow code checks it, at the call or when the wait ends, throws into the workflow.
     */
    public static boolean awaitCondition(BooleanSupplier condition, Duration timeout) {
        return Engine.current().awaitCondition(condition, timeout);
    }

    // ------------------------------------------------------------------ other workflows

    /** Runs a {@code @Workflow} method as a child workflow (SUB_WORKFLOW) and waits for its result. */
    public static <T, A, R> R child(Fn1<T, A, R> workflow, A input) {
        return child(MethodRefs.resolve(workflow), new Object[] {input});
    }

    /** Runs a {@code @Workflow} method that takes no input as a child workflow and waits for its result. */
    public static <T, R> R child(Fn0<T, R> workflow) {
        return child(MethodRefs.resolve(workflow), new Object[0]);
    }

    /** Runs a {@code @Workflow} method of two parameters as a child workflow and waits for its result. */
    public static <T, A, B, R> R child(Fn2<T, A, B, R> workflow, A a, B b) {
        return child(MethodRefs.resolve(workflow), new Object[] {a, b});
    }

    /** Runs a {@code @Workflow} method of three parameters as a child workflow and waits for its result. */
    public static <T, A, B, C, R> R child(Fn3<T, A, B, C, R> workflow, A a, B b, C c) {
        return child(MethodRefs.resolve(workflow), new Object[] {a, b, c});
    }

    /** Runs a {@code @Workflow} method of four parameters as a child workflow and waits for its result. */
    public static <T, A, B, C, D, R> R child(Fn4<T, A, B, C, D, R> workflow, A a, B b, C c, D d) {
        return child(MethodRefs.resolve(workflow), new Object[] {a, b, c, d});
    }

    /** Runs a {@code @Workflow} method that takes no input that returns nothing as a child workflow and waits for it to finish. */
    public static <T> void child(Proc0<T> workflow) {
        child(MethodRefs.resolve(workflow), new Object[0]);
    }

    /** Runs a {@code @Workflow} method that returns nothing as a child workflow and waits for it to finish. */
    public static <T, A> void child(Proc1<T, A> workflow, A input) {
        child(MethodRefs.resolve(workflow), new Object[] {input});
    }

    /** Runs a {@code @Workflow} method of two parameters that returns nothing as a child workflow and waits for it to finish. */
    public static <T, A, B> void child(Proc2<T, A, B> workflow, A a, B b) {
        child(MethodRefs.resolve(workflow), new Object[] {a, b});
    }

    /** Runs a {@code @Workflow} method of three parameters that returns nothing as a child workflow and waits for it to finish. */
    public static <T, A, B, C> void child(Proc3<T, A, B, C> workflow, A a, B b, C c) {
        child(MethodRefs.resolve(workflow), new Object[] {a, b, c});
    }

    /** Runs a {@code @Workflow} method of four parameters that returns nothing as a child workflow and waits for it to finish. */
    public static <T, A, B, C, D> void child(Proc4<T, A, B, C, D> workflow, A a, B b, C c, D d) {
        child(MethodRefs.resolve(workflow), new Object[] {a, b, c, d});
    }

    @SuppressWarnings("unchecked")
    private static <R> R child(Method method, Object[] args) {
        WorkflowSpec spec = WorkflowSpec.forMethod(method);
        Command command = new Command(Command.Kind.SUB_WORKFLOW, spec.name);
        command.fields.put("subWorkflowParam", Map.of("name", spec.name, "version", spec.version));
        command.input.putAll(WorkflowSpec.startInput(method, args));
        command.resultType = method.getGenericReturnType();
        command.childMethod = method;
        command.childArgs = args;
        return (R) Engine.current().call(command);
    }

    /**
     * Runs any registered workflow, written in code or in JSON, as a child workflow (SUB_WORKFLOW)
     * and waits for it. The result is the child's output read as {@code resultType}, as a task's
     * output is: a record from the output's fields, a value from its {@code result}.
     */
    public static <R> R child(String name, int version, Map<String, ?> input, Class<R> resultType) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("child(name, version, ...) needs the name of a registered workflow");
        }
        Command command = new Command(Command.Kind.SUB_WORKFLOW, name);
        command.fields.put("subWorkflowParam", Map.of("name", name, "version", version));
        input.forEach((k, v) -> command.input.put(k, Json.plain(v)));
        command.resultType = resultType;
        @SuppressWarnings("unchecked")
        R result = (R) Engine.current().call(command);
        return result;
    }

    /**
     * Runs a workflow the code built, {@code definition}, as a child workflow (SUB_WORKFLOW) and
     * waits for it. The definition travels with the task, so nothing is registered: the server
     * starts the child from it. {@code ref} names the task, so a definition whose name comes from
     * data names the same task on every replay. The definition is read when the call is first
     * made; a replay gets the result of the child that ran. The result is the child's output read
     * as {@code resultType}, as a task's output is.
     */
    public static <R> R child(String ref, WorkflowDef definition, Map<String, ?> input, Class<R> resultType) {
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("child(ref, definition, ...) needs a reference name");
        }
        if (definition == null || definition.getName() == null || definition.getName().isBlank()) {
            throw new IllegalArgumentException("the definition of child " + ref + " has no name");
        }
        if (definition.getTasks() == null || definition.getTasks().isEmpty()) {
            throw new IllegalArgumentException("the definition of child " + ref + " (" + definition.getName()
                    + ") has no tasks");
        }
        if (definition.getMetadata() != null && definition.getMetadata().get("native") != null) {
            throw new IllegalArgumentException("the definition of child " + ref + " (" + definition.getName()
                    + ") is a native workflow's; call its @Workflow method with child(Sub::run, input)");
        }
        Command command = new Command(Command.Kind.SUB_WORKFLOW, ref);
        command.explicitRef = ref;
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("name", definition.getName());
        param.put("version", definition.getVersion());
        // written as built: its ${...} are the child's own (02-protocol §8, obligation 9)
        param.put("workflowDefinition", Json.plain(definition));
        command.fields.put("subWorkflowParam", param);
        input.forEach((k, v) -> command.input.put(k, Json.plain(v)));
        command.resultType = resultType;
        @SuppressWarnings("unchecked")
        R result = (R) Engine.current().call(command);
        return result;
    }

    /**
     * Text to place in a definition the code builds for {@link #child(String, WorkflowDef, Map, Class)}
     * as data, not as a mapping: every {@code ${} in it is written {@code $${}, which the child's
     * evaluation turns back into {@code ${}. The definition's own mappings, such as {@code
     * ${workflow.input.text}}, are written plain.
     */
    public static String literal(String text) {
        return text == null ? null : Entries.escape(text);
    }

    /**
     * A value to place in a definition the code builds as data: a record or a map as its JSON,
     * with every {@code ${} in its text written {@code $${}, at any depth.
     */
    public static Object literal(Object value) {
        return Entries.escape(Json.plain(value));
    }

    /** Starts a {@code @Workflow} method as an independent execution and does not wait. */
    public static <T, A, R> void startWorkflow(Fn1<T, A, R> workflow, A input) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[] {input});
    }

    /** Starts a {@code @Workflow} method that takes no input as an independent execution and does not wait. */
    public static <T, R> void startWorkflow(Fn0<T, R> workflow) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[0]);
    }

    /** Starts a {@code @Workflow} method of two parameters as an independent execution and does not wait. */
    public static <T, A, B, R> void startWorkflow(Fn2<T, A, B, R> workflow, A a, B b) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[] {a, b});
    }

    /** Starts a {@code @Workflow} method of three parameters as an independent execution and does not wait. */
    public static <T, A, B, C, R> void startWorkflow(Fn3<T, A, B, C, R> workflow, A a, B b, C c) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[] {a, b, c});
    }

    /** Starts a {@code @Workflow} method of four parameters as an independent execution and does not wait. */
    public static <T, A, B, C, D, R> void startWorkflow(Fn4<T, A, B, C, D, R> workflow, A a, B b, C c, D d) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[] {a, b, c, d});
    }

    /** Starts a {@code @Workflow} method that takes no input that returns nothing as an independent execution and does not wait. */
    public static <T> void startWorkflow(Proc0<T> workflow) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[0]);
    }

    /** Starts a {@code @Workflow} method that returns nothing as an independent execution and does not wait. */
    public static <T, A> void startWorkflow(Proc1<T, A> workflow, A input) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[] {input});
    }

    /** Starts a {@code @Workflow} method of two parameters that returns nothing as an independent execution and does not wait. */
    public static <T, A, B> void startWorkflow(Proc2<T, A, B> workflow, A a, B b) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[] {a, b});
    }

    /** Starts a {@code @Workflow} method of three parameters that returns nothing as an independent execution and does not wait. */
    public static <T, A, B, C> void startWorkflow(Proc3<T, A, B, C> workflow, A a, B b, C c) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[] {a, b, c});
    }

    /** Starts a {@code @Workflow} method of four parameters that returns nothing as an independent execution and does not wait. */
    public static <T, A, B, C, D> void startWorkflow(Proc4<T, A, B, C, D> workflow, A a, B b, C c, D d) {
        startWorkflow(MethodRefs.resolve(workflow), new Object[] {a, b, c, d});
    }

    private static void startWorkflow(Method method, Object[] args) {
        WorkflowSpec spec = WorkflowSpec.forMethod(method);
        startWorkflowCommand(spec.name, spec.version, WorkflowSpec.startInput(method, args));
    }


    /** Starts any registered workflow by name and does not wait. */
    public static void startWorkflow(String name, int version, Map<String, ?> input) {
        Map<String, Object> plain = new LinkedHashMap<>();
        input.forEach((k, v) -> plain.put(k, Json.plain(v)));
        startWorkflowCommand(name, version, plain);
    }

    private static void startWorkflowCommand(String name, int version, Map<String, Object> input) {
        Command command = new Command(Command.Kind.START_WORKFLOW, "start_" + name);
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("name", name);
        start.put("version", version);
        start.put("input", input);
        command.input.put("startWorkflow", start);
        Engine.current().call(command);
    }

    // ------------------------------------------------------------------ server steps

    public static HttpCall http(String ref) {
        return new HttpCall(ref);
    }

    public static HumanCall human(String ref) {
        return new HumanCall(ref);
    }

    /**
     * A human task whose reference the SDK makes: {@code human}, then {@code human_2}, ... for the
     * next ones in the run. Name it ({@link #human(String)}) when something completes it by its
     * reference.
     */
    public static HumanCall human() {
        return human("human");
    }

    /**
     * A wait any system ends by completing the task {@code ref}: {@code
     * external(ref).await(Type.class, timeout)}.
     */
    public static ExternalWait external(String ref) {
        return new ExternalWait(ref);
    }

    public static EventCall event(String ref) {
        return new EventCall(ref);
    }

    public static LlmCall llm(String ref) {
        return new LlmCall(ref);
    }

    /** A chat completion whose reference the SDK makes: {@code llm}, then {@code llm_2}, ... */
    public static LlmCall llm() {
        return llm("llm");
    }

    /** Calls an MCP server's tools from the Conductor server. */
    public static McpCall mcp(String ref) {
        return new McpCall(ref);
    }

    /** As {@link #mcp(String)}, with a reference the SDK makes: {@code mcp}, then {@code mcp_2}, ... */
    public static McpCall mcp() {
        return mcp("mcp");
    }

    /**
     * Adds a document to a vector index on the server (LLM_INDEX_TEXT): {@code index("add_faq",
     * DOCS).add(docId, text)}.
     */
    public static IndexCall index(String ref, VectorIndex where) {
        return new IndexCall(ref, where);
    }

    /**
     * Finds the documents of a vector index nearest to a query, on the server (LLM_SEARCH_INDEX):
     * {@code search("find", DOCS).maxResults(3).query(question)}.
     */
    public static SearchCall search(String ref, VectorIndex where) {
        return new SearchCall(ref, where);
    }

    /** Calls an AI agent (remote over A2A, or a Conductor agent) from the Conductor server. */
    public static AgentCall agent(String ref) {
        return new AgentCall(ref);
    }

    // ================================================================== client

    private final ConductorClient client;
    /** Read by starts and queries while other threads add workers: iterated as a snapshot. */
    private final List<Workers> started = new CopyOnWriteArrayList<>();
    private final Set<CompletableFuture<?>> waiting = ConcurrentHashMap.newKeySet();
    /** The checks of the results waiting here, by execution, for {@link #checkResultNow}. */
    private final Map<String, Set<Runnable>> checksByExecution = new ConcurrentHashMap<>();
    /** Created by the first wait for a result. */
    private final AtomicReference<ScheduledExecutorService> poller = new AtomicReference<>();

    private Conductor(ConductorClient client) {
        this.client = client;
    }

    /**
     * Native workflows over a client. The client is not owned: {@link #close()} stops the workers
     * this instance started and leaves the client to its creator, so a shared or injected client
     * keeps working.
     */
    public static Conductor of(ConductorClient client) {
        return new Conductor(Objects.requireNonNull(client, "client"));
    }

    public ConductorClient client() {
        return client;
    }

    /**
     * Registers the definitions of these workflow classes, and their schedules, without starting
     * workers: for a deploy step that publishes what a build contains. {@link Workers#startHosting()}
     * does the same on start-up. Each workflow's continuation lease is read as a host reads it,
     * from the system properties ({@code conductor.workflow.<name>.continuationTimeout}).
     */
    public void register(Class<?>... workflows) {
        List<WorkflowSpec> specs = new ArrayList<>();
        for (Class<?> type : workflows) {
            specs.addAll(WorkflowSpec.of(type));
        }
        // a compiled workflow is registered compiled, as its host registers it: a method the
        // compiler refuses fails here, with each line and why
        Map<WorkflowSpec, Map<String, Object>> compiled = new java.util.IdentityHashMap<>();
        for (WorkflowSpec spec : specs) {
            if (spec.compiled(System::getProperty)) {
                compiled.put(spec, org.conductoross.conductor.sdk.internal.compiled.Compiler.compile(spec).definition);
            }
        }
        Registration.register(client, specs, List.of(), Conductor::continuationTimeoutSeconds,
                spec -> Workers.continuationBatch(System::getProperty, spec), true, compiled);
    }

    /**
     * The definition that would be registered for a workflow class: its discovered graph, input
     * parameters and native metadata, as JSON. For review, or to diff in a change.
     */
    public static List<Map<String, Object>> definitions(Class<?> workflow) {
        List<Map<String, Object>> defs = new ArrayList<>();
        for (WorkflowSpec spec : WorkflowSpec.of(workflow)) {
            if (spec.compiled(System::getProperty)) {
                defs.add(org.conductoross.conductor.sdk.internal.compiled.Compiler.compile(spec).definition);
            } else {
                defs.add(Registration.skeleton(spec, continuationTimeoutSeconds(spec),
                        Workers.continuationBatch(System::getProperty, spec), true));
            }
        }
        return defs;
    }

    /** A workflow's continuation lease as a host started with the system properties has it. */
    private static long continuationTimeoutSeconds(WorkflowSpec spec) {
        return Workers.continuationTimeoutSeconds(System::getProperty, spec, Workers.CONTINUATION_TIMEOUT);
    }

    /**
     * Hosts workflows and tasks in this process: give the workflow classes and task objects to
     * what this returns, then {@link Workers#startHosting()} registers the definitions and starts
     * polling.
     *
     * <pre>{@code
     * conductor.host()
     *         .workflows(SupportAgent.class)
     *         .tasks(new SupportTasks())
     *         .startHosting();
     * }</pre>
     *
     * Each call is a separate host; closing this Conductor stops them all.
     */
    public Workers host() {
        return newWorkers();
    }

    /** The spec of a workflow class these workers host, with its factory, if any of them does. */
    Optional<WorkflowSpec> hostedSpec(Class<?> type) {
        for (Workers workers : started) {
            Optional<WorkflowSpec> spec = workers.hostedSpec(type);
            if (spec.isPresent()) {
                return spec;
            }
        }
        return Optional.empty();
    }

    private Workers newWorkers() {
        Workers workers = new Workers(this);
        started.add(workers);
        return workers;
    }

    /** Starts an execution of a {@code @Workflow} method. */
    public <T, A, R> WorkflowHandle<R> start(Fn1<T, A, R> workflow, A input) {
        return newExecution(workflow).start(input);
    }

    /** Starts an execution of a {@code @Workflow} method that takes no input: {@code start(Report::daily)}. */
    public <T, R> WorkflowHandle<R> start(Fn0<T, R> workflow) {
        return newExecution(workflow).start();
    }

    /** Starts an execution of a {@code @Workflow} method of two parameters. */
    public <T, A, B, R> WorkflowHandle<R> start(Fn2<T, A, B, R> workflow, A a, B b) {
        return newExecution(workflow).start(a, b);
    }

    /** Starts an execution of a {@code @Workflow} method of three parameters. */
    public <T, A, B, C, R> WorkflowHandle<R> start(Fn3<T, A, B, C, R> workflow, A a, B b, C c) {
        return newExecution(workflow).start(a, b, c);
    }

    /** Starts an execution of a {@code @Workflow} method of four parameters. */
    public <T, A, B, C, D, R> WorkflowHandle<R> start(Fn4<T, A, B, C, D, R> workflow, A a, B b, C c, D d) {
        return newExecution(workflow).start(a, b, c, d);
    }

    /** Starts an execution of a {@code @Workflow} method that takes no input that returns nothing. */
    public <T> WorkflowHandle<Void> start(Proc0<T> workflow) {
        return newExecution(workflow).start();
    }

    /** Starts an execution of a {@code @Workflow} method that returns nothing. */
    public <T, A> WorkflowHandle<Void> start(Proc1<T, A> workflow, A input) {
        return newExecution(workflow).start(input);
    }

    /** Starts an execution of a {@code @Workflow} method of two parameters that returns nothing. */
    public <T, A, B> WorkflowHandle<Void> start(Proc2<T, A, B> workflow, A a, B b) {
        return newExecution(workflow).start(a, b);
    }

    /** Starts an execution of a {@code @Workflow} method of three parameters that returns nothing. */
    public <T, A, B, C> WorkflowHandle<Void> start(Proc3<T, A, B, C> workflow, A a, B b, C c) {
        return newExecution(workflow).start(a, b, c);
    }

    /** Starts an execution of a {@code @Workflow} method of four parameters that returns nothing. */
    public <T, A, B, C, D> WorkflowHandle<Void> start(Proc4<T, A, B, C, D> workflow, A a, B b, C c, D d) {
        return newExecution(workflow).start(a, b, c, d);
    }

    /**
     * A proxy of a workflow class, to start its workflows by calling their methods. A call starts an
     * execution on the server, waits for it to finish and returns its result:
     *
     * <pre>{@code
     * MoneyTransfer transfers = conductor.proxy(MoneyTransfer.class);
     * String id = transfers.transferMoney("a", "b", amount);                          // waits
     * WorkflowHandle<String> h = conductor.start(() -> transfers.transferMoney("a", "b", amount)); // does not
     * }</pre>
     *
     * <p>Use the proxy, not an object made with {@code new}: that one is an ordinary object, whose
     * workflow method runs in the caller's thread without Conductor. The proxy is a generated
     * subclass, made without running the constructor, so neither the class nor its workflow methods
     * can be final. It can be shared between threads. Only its {@code @Workflow} methods can be
     * called; signals, updates and queries go through the {@link WorkflowHandle}. It is for client
     * code: workflow code runs another workflow with {@code child}.
     *
     * <p>A call waits for as long as the execution runs: {@link #proxy(Class, Duration)} sets
     * a limit. It throws what {@link WorkflowHandle#result} throws. Each call starts a new execution,
     * so a call repeated after a failure or a timeout does the work again.
     */
    public <T> T proxy(Class<T> workflowClass) {
        return newWorkflowStub(workflowClass, null);
    }

    /**
     * As {@link #proxy(Class)}, with a limit on how long a call waits. A call that reaches it
     * throws {@link WorkflowTimeoutException}, which has the execution's id; the execution keeps
     * running.
     */
    public <T> T proxy(Class<T> workflowClass, Duration timeout) {
        return newWorkflowStub(workflowClass, Objects.requireNonNull(timeout, "timeout"));
    }

    private <T> T newWorkflowStub(Class<T> workflowClass, Duration timeout) {
        return WorkflowStubs.stub(workflowClass, (method, args) -> {
            StubStart start = STUB_START.get();
            if (start == null) {
                return new StubCall(this, method).startWith(args).await(timeout);
            }
            return start.start(this, method, args);
        });
    }

    /** The {@link #start(WorkflowCall)} running in this thread: a stub called in it starts and does not wait. */
    private static final ThreadLocal<StubStart> STUB_START = new ThreadLocal<>();

    /** A start of one workflow by a call of its stub. */
    private static final class StubStart {
        private final Conductor conductor;
        private WorkflowHandle<Object> handle;
        private Object placeholder;

        StubStart(Conductor conductor) {
            this.conductor = conductor;
        }

        Object start(Conductor owner, Method method, Object[] args) {
            if (owner != conductor) {
                throw new IllegalArgumentException("the workflow proxy was made by another Conductor: start it with that one");
            }
            if (handle != null) {
                throw new IllegalStateException("start(() -> ...) takes one workflow call, and this is a second: "
                        + method.getDeclaringClass().getSimpleName() + "." + method.getName()
                        + " was not started. The first is running as execution " + handle.workflowId());
            }
            handle = new StubCall(conductor, method).startWith(args);
            placeholder = WorkflowStubs.noResult(method);
            return placeholder;
        }
    }

    /** The start of an execution by a stub, with no options. */
    private static final class StubCall extends StartOptions<StubCall, Object> {
        StubCall(Conductor conductor, Method method) {
            super(conductor, method);
        }
    }

    /**
     * Starts an execution by a call of a {@link #proxy workflow proxy}, and returns its handle
     * without waiting for the result:
     *
     * <pre>{@code
     * WorkflowHandle<String> handle = conductor.start(() -> transfers.transferMoney("a", "b", amount));
     * }</pre>
     *
     * <p>The lambda runs at once, in this thread, and makes the one call, with nothing done to what
     * it returns, since there is no result yet. An object made with {@code new} in place of the proxy
     * is refused before anything runs, when the lambda takes it from a local variable or from a
     * field of its class.
     */
    public <R> WorkflowHandle<R> start(WorkflowCall<R> call) {
        return startByStub(call, call);
    }

    /** As {@link #start(WorkflowCall)}, for a workflow that returns nothing. */
    public WorkflowHandle<Void> start(VoidWorkflowCall call) {
        return startByStub(call, () -> {
            call.call();
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private <R> WorkflowHandle<R> startByStub(java.io.Serializable lambda, WorkflowCall<?> call) {
        WorkflowStubs.refuseRealWorkflows(lambda);
        StubStart outer = STUB_START.get(); // a start in the arguments of the call of another
        StubStart start = new StubStart(this);
        STUB_START.set(start);
        Object returned;
        try {
            returned = call.call();
        } catch (Exception e) {
            if (start.handle != null) {
                throw new IllegalStateException("start(() -> ...) failed after it started execution "
                        + start.handle.workflowId() + ", which is running: " + e.getMessage(), e);
            }
            throw e instanceof RuntimeException unchecked ? unchecked : new IllegalStateException(e);
        } finally {
            if (outer == null) {
                STUB_START.remove();
            } else {
                STUB_START.set(outer);
            }
        }
        if (start.handle == null) {
            throw new IllegalStateException("start(() -> ...) started no workflow: the lambda must call a @Workflow"
                    + " method of a proxy from conductor.proxy(...)");
        }
        if (!(lambda instanceof VoidWorkflowCall)
                && !Objects.equals(returned, start.placeholder)) {
            throw new IllegalStateException("the lambda of start(() -> ...) changed the result of the workflow call,"
                    + " which has none yet: make only the call. It started execution " + start.handle.workflowId()
                    + ", which is running");
        }
        return (WorkflowHandle<R>) start.handle;
    }

    /**
     * A new execution with start options, started by {@link StartBuilder#start(Object)}: {@code
     * newExecution(Order::process).correlationId("o-1").start(order)}.
     */
    public <T, A, R> StartBuilder<A, R> newExecution(Fn1<T, A, R> workflow) {
        return new StartBuilder<>(this, MethodRefs.resolve(workflow));
    }

    /** A new execution, of a workflow that takes no input, with start options; end with {@link StartBuilder#start()}. */
    public <T, R> StartBuilder<Void, R> newExecution(Fn0<T, R> workflow) {
        return new StartBuilder<>(this, MethodRefs.resolve(workflow));
    }

    /** A new execution, of a workflow of two parameters, with start options. */
    public <T, A, B, R> StartBuilder2<A, B, R> newExecution(Fn2<T, A, B, R> workflow) {
        return new StartBuilder2<>(this, MethodRefs.resolve(workflow));
    }

    /** A new execution, of a workflow of three parameters, with start options. */
    public <T, A, B, C, R> StartBuilder3<A, B, C, R> newExecution(Fn3<T, A, B, C, R> workflow) {
        return new StartBuilder3<>(this, MethodRefs.resolve(workflow));
    }

    /** A new execution, of a workflow of four parameters, with start options. */
    public <T, A, B, C, D, R> StartBuilder4<A, B, C, D, R> newExecution(Fn4<T, A, B, C, D, R> workflow) {
        return new StartBuilder4<>(this, MethodRefs.resolve(workflow));
    }

    /** A new execution, of a workflow that takes no input that returns nothing, with start options. */
    public <T> StartBuilder<Void, Void> newExecution(Proc0<T> workflow) {
        return new StartBuilder<>(this, MethodRefs.resolve(workflow));
    }

    /** A new execution, of a workflow that returns nothing, with start options. */
    public <T, A> StartBuilder<A, Void> newExecution(Proc1<T, A> workflow) {
        return new StartBuilder<>(this, MethodRefs.resolve(workflow));
    }

    /** A new execution, of a workflow of two parameters that returns nothing, with start options. */
    public <T, A, B> StartBuilder2<A, B, Void> newExecution(Proc2<T, A, B> workflow) {
        return new StartBuilder2<>(this, MethodRefs.resolve(workflow));
    }

    /** A new execution, of a workflow of three parameters that returns nothing, with start options. */
    public <T, A, B, C> StartBuilder3<A, B, C, Void> newExecution(Proc3<T, A, B, C> workflow) {
        return new StartBuilder3<>(this, MethodRefs.resolve(workflow));
    }

    /** A new execution, of a workflow of four parameters that returns nothing, with start options. */
    public <T, A, B, C, D> StartBuilder4<A, B, C, D, Void> newExecution(Proc4<T, A, B, C, D> workflow) {
        return new StartBuilder4<>(this, MethodRefs.resolve(workflow));
    }

    /** Starts an execution and waits for its result. */
    public <T, A, R> R execute(Fn1<T, A, R> workflow, A input, Duration timeout) {
        return start(workflow, input).result(timeout);
    }

    /** Starts an execution of a workflow that takes no input and waits for its result. */
    public <T, R> R execute(Fn0<T, R> workflow, Duration timeout) {
        return start(workflow).result(timeout);
    }

    /** Starts an execution of a workflow of two parameters and waits for its result. */
    public <T, A, B, R> R execute(Fn2<T, A, B, R> workflow, A a, B b, Duration timeout) {
        return start(workflow, a, b).result(timeout);
    }

    /** Starts an execution of a workflow of three parameters and waits for its result. */
    public <T, A, B, C, R> R execute(Fn3<T, A, B, C, R> workflow, A a, B b, C c, Duration timeout) {
        return start(workflow, a, b, c).result(timeout);
    }

    /** Starts an execution of a workflow of four parameters and waits for its result. */
    public <T, A, B, C, D, R> R execute(Fn4<T, A, B, C, D, R> workflow, A a, B b, C c, D d, Duration timeout) {
        return start(workflow, a, b, c, d).result(timeout);
    }

    /** Starts an execution of a workflow that takes no input that returns nothing and waits for it to finish. */
    public <T> void execute(Proc0<T> workflow, Duration timeout) {
        start(workflow).result(timeout);
    }

    /** Starts an execution of a workflow that returns nothing and waits for it to finish. */
    public <T, A> void execute(Proc1<T, A> workflow, A input, Duration timeout) {
        start(workflow, input).result(timeout);
    }

    /** Starts an execution of a workflow of two parameters that returns nothing and waits for it to finish. */
    public <T, A, B> void execute(Proc2<T, A, B> workflow, A a, B b, Duration timeout) {
        start(workflow, a, b).result(timeout);
    }

    /** Starts an execution of a workflow of three parameters that returns nothing and waits for it to finish. */
    public <T, A, B, C> void execute(Proc3<T, A, B, C> workflow, A a, B b, C c, Duration timeout) {
        start(workflow, a, b, c).result(timeout);
    }

    /** Starts an execution of a workflow of four parameters that returns nothing and waits for it to finish. */
    public <T, A, B, C, D> void execute(Proc4<T, A, B, C, D> workflow, A a, B b, C c, D d, Duration timeout) {
        start(workflow, a, b, c, d).result(timeout);
    }

    /**
     * Searches for the executions of a workflow, newest first: {@code
     * search(Orders::process).status(RUNNING).list()}. See {@link WorkflowSearch}.
     */
    public <T, A, R> WorkflowSearch<R> search(Fn1<T, A, R> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Searches for the executions of a workflow that takes no input. */
    public <T, R> WorkflowSearch<R> search(Fn0<T, R> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Searches for the executions of a workflow of two parameters. */
    public <T, A, B, R> WorkflowSearch<R> search(Fn2<T, A, B, R> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Searches for the executions of a workflow of three parameters. */
    public <T, A, B, C, R> WorkflowSearch<R> search(Fn3<T, A, B, C, R> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Searches for the executions of a workflow of four parameters. */
    public <T, A, B, C, D, R> WorkflowSearch<R> search(Fn4<T, A, B, C, D, R> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Searches for the executions of a workflow that takes no input that returns nothing. */
    public <T> WorkflowSearch<Void> search(Proc0<T> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Searches for the executions of a workflow that returns nothing. */
    public <T, A> WorkflowSearch<Void> search(Proc1<T, A> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Searches for the executions of a workflow of two parameters that returns nothing. */
    public <T, A, B> WorkflowSearch<Void> search(Proc2<T, A, B> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Searches for the executions of a workflow of three parameters that returns nothing. */
    public <T, A, B, C> WorkflowSearch<Void> search(Proc3<T, A, B, C> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Searches for the executions of a workflow of four parameters that returns nothing. */
    public <T, A, B, C, D> WorkflowSearch<Void> search(Proc4<T, A, B, C, D> workflow) {
        return new WorkflowSearch<>(this, MethodRefs.resolve(workflow));
    }

    /** Attaches to an existing execution of a {@code @Workflow} method. */
    public <T, A, R> WorkflowHandle<R> attach(Fn1<T, A, R> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    /** Attaches to an existing execution of a {@code @Workflow} method that takes no input. */
    public <T, R> WorkflowHandle<R> attach(Fn0<T, R> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    /** Attaches to an existing execution of a {@code @Workflow} method of two parameters. */
    public <T, A, B, R> WorkflowHandle<R> attach(Fn2<T, A, B, R> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    /** Attaches to an existing execution of a {@code @Workflow} method of three parameters. */
    public <T, A, B, C, R> WorkflowHandle<R> attach(Fn3<T, A, B, C, R> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    /** Attaches to an existing execution of a {@code @Workflow} method of four parameters. */
    public <T, A, B, C, D, R> WorkflowHandle<R> attach(Fn4<T, A, B, C, D, R> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    /** Attaches to an existing execution of a {@code @Workflow} method that takes no input that returns nothing. */
    public <T> WorkflowHandle<Void> attach(Proc0<T> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    /** Attaches to an existing execution of a {@code @Workflow} method that returns nothing. */
    public <T, A> WorkflowHandle<Void> attach(Proc1<T, A> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    /** Attaches to an existing execution of a {@code @Workflow} method of two parameters that returns nothing. */
    public <T, A, B> WorkflowHandle<Void> attach(Proc2<T, A, B> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    /** Attaches to an existing execution of a {@code @Workflow} method of three parameters that returns nothing. */
    public <T, A, B, C> WorkflowHandle<Void> attach(Proc3<T, A, B, C> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    /** Attaches to an existing execution of a {@code @Workflow} method of four parameters that returns nothing. */
    public <T, A, B, C, D> WorkflowHandle<Void> attach(Proc4<T, A, B, C, D> workflow, String workflowId) {
        return attach(MethodRefs.resolve(workflow), workflowId);
    }

    private <R> WorkflowHandle<R> attach(Method method, String workflowId) {
        return new WorkflowHandle<>(this, workflowId, method.getGenericReturnType());
    }

    /**
     * Stops the workers this instance started and cancels the result futures still waiting. The
     * client is left running: it is its creator's.
     */
    @Override
    public void close() {
        started.forEach(Workers::close);
        List.copyOf(waiting).forEach(future -> future.cancel(false));
        ScheduledExecutorService checks = poller.get();
        if (checks != null) {
            checks.shutdownNow();
        }
    }

    /**
     * A future of an execution's outcome: {@code check} runs every 250 ms on this instance's one
     * polling thread, and at once when this process ends the execution ({@link #checkResultNow}),
     * and returns the execution once it has finished (null until then); {@code outcome} turns it
     * into the result or throws. The future completes on the common pool, so a dependent stage
     * cannot hold up the polling of other executions; cancelling it stops the checks.
     */
    <E, R> CompletableFuture<R> whenFinished(String workflowId, Supplier<E> check, Function<E, R> outcome) {
        CompletableFuture<R> future = new CompletableFuture<>();
        AtomicBoolean settled = new AtomicBoolean();
        Runnable tick = () -> {
            if (future.isDone() || settled.get()) {
                return;
            }
            Runnable complete;
            try {
                E execution = check.get();
                if (execution == null) {
                    return;
                }
                R result = outcome.apply(execution);
                complete = () -> future.complete(result);
            } catch (RuntimeException e) {
                complete = () -> future.completeExceptionally(e);
            }
            settled.set(true);
            ForkJoinPool.commonPool().execute(complete);
        };
        // registered before the first check, which may finish the future before this returns
        checksByExecution.computeIfAbsent(workflowId, id -> ConcurrentHashMap.newKeySet()).add(tick);
        ScheduledFuture<?> checks = poller().scheduleWithFixedDelay(tick, 0, 250, TimeUnit.MILLISECONDS);
        waiting.add(future);
        future.whenComplete((result, error) -> {
            checks.cancel(false);
            waiting.remove(future);
            checksByExecution.computeIfPresent(workflowId, (id, ticks) -> {
                ticks.remove(tick);
                return ticks.isEmpty() ? null : ticks;
            });
        });
        return future;
    }

    /**
     * Checks the results waiting for an execution now rather than at their next 250 ms check: this
     * process has just applied the continuation that ended it. The checks run on the same one
     * polling thread as the scheduled ones, so the two never overlap.
     */
    void checkResultNow(String workflowId) {
        Set<Runnable> ticks = checksByExecution.get(workflowId);
        ScheduledExecutorService checks = poller.get();
        if (ticks == null || checks == null) {
            return;
        }
        for (Runnable tick : ticks) {
            try {
                checks.execute(tick);
            } catch (RejectedExecutionException e) {
                return; // closed: the futures were cancelled
            }
        }
    }

    private ScheduledExecutorService poller() {
        ScheduledExecutorService current = poller.get();
        if (current == null) {
            ScheduledExecutorService created = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "conductor-results");
                thread.setDaemon(true);
                return thread;
            });
            current = poller.compareAndExchange(null, created);
            if (current == null) {
                current = created;
            } else {
                created.shutdown(); // another thread's came first; this one never started a thread
            }
        }
        return current;
    }

    /**
     * The options of a new execution, which the start method of each subclass takes the workflow's
     * arguments to start: {@link StartBuilder}, {@link StartBuilder2}, {@link StartBuilder3},
     * {@link StartBuilder4}.
     */
    public abstract static class StartOptions<S extends StartOptions<S, R>, R> {
        private final Conductor conductor;
        private final Method method;
        private String correlationId;
        private String idempotencyKey;
        private Map<String, String> taskToDomain;
        private Integer priority;

        StartOptions(Conductor conductor, Method method) {
            this.conductor = conductor;
            this.method = method;
        }

        @SuppressWarnings("unchecked")
        private S self() {
            return (S) this;
        }

        /** An id of your own to find the execution by, such as an order id; not unique. */
        public S correlationId(String correlationId) {
            this.correlationId = correlationId;
            return self();
        }

        /**
         * Sent with the start as its idempotency key ({@code RETURN_EXISTING}): a server that starts
         * by key returns the execution a first start with the same key created. Conductor's start
         * ignores the key today: each start creates an execution, and a start that fails is not
         * repeated, since its answer may be what was lost.
         */
        public S idempotencyKey(String idempotencyKey) {
            this.idempotencyKey = idempotencyKey;
            return self();
        }

        /**
         * Sends a task to workers polling in a domain, for reusing workers that already run
         * in one: {@code taskToDomain(Map.of("legacy_lookup", "team-a"))}.
         */
        public S taskToDomain(Map<String, String> taskToDomain) {
            this.taskToDomain = taskToDomain;
            return self();
        }

        /** Queue priority of the execution's tasks, 0 (lowest, the default) to 99. */
        public S priority(int priority) {
            if (priority < 0 || priority > 99) {
                throw new IllegalArgumentException("priority must be between 0 and 99");
            }
            this.priority = priority;
            return self();
        }

        /** Starts the execution with these options and the workflow method's arguments. */
        WorkflowHandle<R> startWith(Object[] args) {
            WorkflowSpec spec = WorkflowSpec.forMethod(method);
            Map<String, Object> input = WorkflowSpec.startInput(method, args);
            // a host of this process registers in the background: a start right after it waits
            for (Workers host : conductor.started) {
                host.awaitRegistered(spec, Duration.ofSeconds(30));
            }
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("name", spec.name);
            request.put("version", spec.version);
            request.put("input", input);
            if (correlationId != null) {
                request.put("correlationId", correlationId);
            }
            if (priority != null) {
                request.put("priority", priority);
            }
            if (taskToDomain != null) {
                request.put("taskToDomain", taskToDomain);
            }
            if (idempotencyKey != null) {
                request.put("idempotencyKey", idempotencyKey);
                request.put("idempotencyStrategy", "RETURN_EXISTING");
            }
            // a start is never repeated, with a key or without: when its answer is lost the server
            // may have created the execution, and Conductor's start ignores the key, so a repeat
            // would create a second one
            String id = conductor.client.post("/workflow", request, new TypeReference<String>() {});
            return new WorkflowHandle<>(conductor, id, method.getGenericReturnType());
        }

        int parameterCount() {
            return method.getParameterCount();
        }
    }

    /** A new execution of a workflow of one parameter, or of none. */
    public static final class StartBuilder<A, R> extends StartOptions<StartBuilder<A, R>, R> {
        StartBuilder(Conductor conductor, Method method) {
            super(conductor, method);
        }

        /** Starts the execution, of a workflow that takes no input, with these options. */
        public WorkflowHandle<R> start() {
            return startWith(parameterCount() == 0 ? new Object[0] : new Object[] {null});
        }

        /** Starts the execution with these options. */
        public WorkflowHandle<R> start(A input) {
            return input == null ? start() : startWith(new Object[] {input});
        }
    }

    /** A new execution of a workflow of two parameters. */
    public static final class StartBuilder2<A, B, R> extends StartOptions<StartBuilder2<A, B, R>, R> {
        StartBuilder2(Conductor conductor, Method method) {
            super(conductor, method);
        }

        public WorkflowHandle<R> start(A a, B b) {
            return startWith(new Object[] {a, b});
        }
    }

    /** A new execution of a workflow of three parameters. */
    public static final class StartBuilder3<A, B, C, R> extends StartOptions<StartBuilder3<A, B, C, R>, R> {
        StartBuilder3(Conductor conductor, Method method) {
            super(conductor, method);
        }

        public WorkflowHandle<R> start(A a, B b, C c) {
            return startWith(new Object[] {a, b, c});
        }
    }

    /** A new execution of a workflow of four parameters. */
    public static final class StartBuilder4<A, B, C, D, R> extends StartOptions<StartBuilder4<A, B, C, D, R>, R> {
        StartBuilder4(Conductor conductor, Method method) {
            super(conductor, method);
        }

        public WorkflowHandle<R> start(A a, B b, C c, D d) {
            return startWith(new Object[] {a, b, c, d});
        }
    }
}
