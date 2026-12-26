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

import java.io.Serializable;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.conductoross.conductor.sdk.Functions.Fn0;
import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.Functions.Proc0;
import org.conductoross.conductor.sdk.Functions.Proc1;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.ConductorClientRequest;
import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;
import com.netflix.conductor.common.metadata.workflow.RerunWorkflowRequest;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.common.run.Workflow.WorkflowStatus;

/**
 * An execution, seen from the client: wait for its result, send it signals and updates, query its
 * state, pause, resume or terminate it, and run it again once it has ended. Handlers are addressed by method reference, so renaming a handler is a compile error at
 * every call site.
 */
public final class WorkflowHandle<R> {

    // the Conductor this handle came from: its client, the factories of the workflow classes it
    // hosts (for query), and the one thread that waits for results, which close() stops
    private final Conductor conductor;
    private final WorkflowClient workflows;
    private final String workflowId;
    private final Type resultType;

    WorkflowHandle(Conductor conductor, String workflowId, Type resultType) {
        this.conductor = conductor;
        this.workflows = new WorkflowClient(conductor.client());
        this.workflowId = workflowId;
        this.resultType = resultType;
    }

    public String workflowId() {
        return workflowId;
    }

    /** The status in one request, not retried: null when it cannot be read now. */
    private WorkflowStatus statusNow() {
        try {
            return workflows.getWorkflow(workflowId, false).getStatus();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The execution's status now. */
    public WorkflowStatus status() {
        return execution(false).getStatus();
    }

    /**
     * Waits for the execution to finish and returns its result. Throws {@link
     * WorkflowFailedException} when it ended without completing, and {@link
     * WorkflowTimeoutException} when it is still going after {@code timeout}; the execution keeps
     * running.
     */
    public R result(Duration timeout) {
        return await(Objects.requireNonNull(timeout, "timeout"));
    }

    /** {@link #result(Duration)}, waiting for as long as the execution runs when {@code timeout} is null. */
    R await(Duration timeout) {
        CompletableFuture<R> result = resultAsync();
        try {
            return timeout == null ? result.get() : result.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            result.cancel(false);
            throw new WorkflowTimeoutException(workflowId, statusNow(), timeout);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof RuntimeException cause ? cause : new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            result.cancel(false);
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * The result as a future, completed when the execution finishes: with the workflow method's
     * return value, or exceptionally with a {@link WorkflowFailedException}. For waiting on many
     * executions at once, or composing with other futures:
     *
     * <pre>{@code
     * CompletableFuture<Receipt> a = conductor.start(Order::process, first).resultAsync();
     * CompletableFuture<Receipt> b = conductor.start(Order::process, second).resultAsync();
     * CompletableFuture.allOf(a, b).orTimeout(2, TimeUnit.MINUTES).join();
     * }</pre>
     *
     * One thread per {@link Conductor} checks every pending future, and a server that is
     * restarting is waited out. Cancelling the future only stops waiting: the execution keeps
     * running. Closing the Conductor cancels the futures still waiting.
     */
    public CompletableFuture<R> resultAsync() {
        return conductor.whenFinished(workflowId, () -> {
            Workflow execution;
            try {
                execution = workflows.getWorkflow(workflowId, false);
            } catch (RuntimeException e) {
                if (ConductorClient.isRefusal(e)) {
                    throw e; // no such execution, for one: it will not finish
                }
                return null; // a restarting server: check again
            }
            return execution.getStatus().isTerminal() ? execution : null;
        }, this::outcome);
    }

    /** The result of a finished execution, or the failure it ended with. */
    @SuppressWarnings("unchecked")
    private R outcome(Workflow execution) {
        if (execution.getStatus() == WorkflowStatus.COMPLETED) {
            return (R) Json.decodeOutput(execution.getOutput(), resultType);
        }
        throw new WorkflowFailedException(workflowId, execution.getStatus(), reasonOf(execution));
    }

    private static final java.util.regex.Pattern SERVER_TASK_FAILURE = java.util.regex.Pattern.compile(
            "Task (\\S+) failed with status: \\S+ and reason: '.*'", java.util.regex.Pattern.DOTALL);

    /**
     * Why an execution failed, in the native engine's words: a compiled workflow fails on a task as
     * the server words it, {@code Task <id> failed with status: ... and reason: '...'}, which is told
     * here as the code would have: {@code task <ref> <STATUS>: <reason>}; a glue task's reason is the
     * code's own exception.
     */
    private String reasonOf(Workflow execution) {
        String reason = execution.getReasonForIncompletion();
        java.util.regex.Matcher m = reason == null ? null : SERVER_TASK_FAILURE.matcher(reason);
        if (m == null || !m.matches()) {
            return reason;
        }
        try {
            Workflow full = execution(true);
            if (full.getWorkflowDefinition() == null || full.getWorkflowDefinition().getMetadata() == null
                    || !(full.getWorkflowDefinition().getMetadata().get("compiled") instanceof java.util.Map<?, ?> compiled)) {
                return reason;
            }
            // the native engine names a call base, base_2, ... in the order the run makes them
            Map<?, ?> bases = compiled.get("refs") instanceof Map<?, ?> r ? r : Map.of();
            Map<String, String> nativeRefs = new HashMap<>();
            java.util.Set<String> used = new java.util.HashSet<>();
            for (com.netflix.conductor.common.metadata.tasks.Task t : full.getTasks()) {
                String ref = t.getReferenceTaskName();
                if (bases.get(ref) instanceof String base && !nativeRefs.containsKey(ref)) {
                    String nativeRef = base;
                    for (int n = 2; used.contains(nativeRef); n++) {
                        nativeRef = base + "_" + n;
                    }
                    used.add(nativeRef);
                    nativeRefs.put(ref, nativeRef);
                }
                if (t.getTaskId().equals(m.group(1))) {
                    String own = t.getReasonForIncompletion();
                    if (String.valueOf(compiled.get("glueTask")).equals(t.getTaskDefName())) {
                        return own;
                    }
                    return "task " + nativeRefs.getOrDefault(ref, ref) + " " + t.getStatus()
                            + (own == null || own.isBlank() ? "" : ": " + own);
                }
            }
        } catch (RuntimeException e) {
            // the server's own words, then
        }
        return reason;
    }

    public <T, A> void signal(Proc1<T, A> handler, A argument) {
        send("signal", name(handler, Signal.class), argument);
    }

    public <T> void signal(Proc0<T> handler) {
        send("signal", name(handler, Signal.class), null);
    }

    /**
     * Ends the execution now, as TERMINATED with {@code reason}: nothing more of it runs, and a
     * result waited for throws {@link WorkflowFailedException}.
     */
    public void terminate(String reason) {
        workflows.terminateWorkflow(workflowId, reason);
    }

    /**
     * Stops the execution from going on until {@link #resume()}. Its code does not run and schedules
     * nothing more; a task that is already scheduled can still run, and timers keep counting. The
     * server refuses signals and updates for it meanwhile. Does nothing when it is paused already.
     */
    public void pause() {
        workflows.pauseWorkflow(workflowId);
    }

    /** Lets a paused execution go on from where it was. Does nothing when it is running. */
    public void resume() {
        workflows.resumeWorkflow(workflowId);
    }

    /**
     * Gives a failed execution another try, from where it failed. The server has already retried the
     * task as its definition says, and retries nothing more by itself once the execution has failed:
     * this is the retry a person or a program decides on. The task that failed the execution runs
     * again, and what came before it stays as it was recorded; when the code itself threw, the code
     * goes on from its last step, so a fixed build can finish the execution. Refused for an
     * execution that is running or has completed.
     *
     * <p>Like {@link #restart()} and {@link #rerunFrom}, the request is sent once: a second one that
     * followed a first that did arrive would run tasks twice. When it fails for want of an answer,
     * {@link #status()} tells whether the execution is running again.
     */
    public void retry() {
        workflows.retryLastFailedTask(workflowId, false);
    }

    /**
     * Runs an execution that has ended again from its beginning, under the same id and with the same
     * input. What it did before is gone: its tasks, variables and result. It takes the definition
     * registered now for its version, so it runs the code as it is now.
     */
    public void restart() {
        // not retried: a first request that did arrive has the execution running, or ended again
        workflows.restart(workflowId, false);
    }

    /**
     * Runs an execution that has ended again from one of its tasks: the task runs again, and the code
     * goes on with its new result. What came before the task stays as it was recorded; what came
     * after it is gone. To run all of it again, use {@link #restart()}.
     *
     * @param taskReferenceName the task's name in the execution: that of its {@code @WorkerTask},
     *     with {@code _2}, {@code _3}... for a later call of the same task
     */
    public void rerunFrom(String taskReferenceName) {
        List<Task> tasks = execution(true).getTasks();
        String taskId = tasks.stream()
                .filter(t -> taskReferenceName.equals(t.getReferenceTaskName()))
                .reduce((first, second) -> second) // the latest attempt
                .map(Task::getTaskId)
                .orElseThrow(() -> new IllegalArgumentException("execution " + workflowId + " has no task "
                        + taskReferenceName + ", only " + tasks.stream().map(Task::getReferenceTaskName).distinct().toList()));
        RerunWorkflowRequest request = new RerunWorkflowRequest();
        request.setReRunFromWorkflowId(workflowId);
        request.setReRunFromTaskId(taskId);
        workflows.rerunWorkflow(workflowId, request); // not retried, as restart
    }

    /** Sends an update and waits for the handler's return value. */
    public <T, A, V> V update(Fn1<T, A, V> handler, A argument) {
        return updateWith(handler, argument);
    }

    /** Sends an update to a handler that takes no argument and waits for its return value. */
    public <T, V> V update(Fn0<T, V> handler) {
        return updateWith(handler, null);
    }

    /**
     * Sends an update to a handler that returns nothing and waits until it has run; a handler that
     * threw throws here.
     */
    public <T, A> void update(Proc1<T, A> handler, A argument) {
        updateWith(handler, argument);
    }

    /** Sends an update to a handler that takes no argument and returns nothing, and waits until it has run. */
    public <T> void update(Proc0<T> handler) {
        updateWith(handler, null);
    }

    @SuppressWarnings("unchecked")
    private <V> V updateWith(Serializable handler, Object argument) {
        Method m = MethodRefs.resolve(handler);
        String id = send("update", name(handler, Update.class), argument);
        Object reply = awaitReply(id);
        return m.getReturnType() == void.class ? null : (V) Json.convert(reply, m.getGenericReturnType());
    }

    /**
     * Runs a query against the execution's current state and returns its value. The query runs
     * here, in the client, on an instance of the workflow class restored from the execution's
     * {@code @Variable} values, which is the state a worker would restore to run it. So a query
     * writes nothing, cannot change the execution, works on a completed execution, and does not
     * wait for the workflow's handler lane. It sees every signal and update the execution has
     * applied; one that was sent but not yet applied is not visible yet. A class this {@code
     * Conductor} hosts with a factory ({@code workflows(Type.class, factory)}) is made by that
     * factory.
     */
    @SuppressWarnings("unchecked")
    public <T, V> V query(Fn0<T, V> handler) {
        Method m = MethodRefs.resolve(handler);
        name(handler, Query.class); // checks the annotation
        Class<?> type = MethodRefs.receiver(handler); // the class queried, which may inherit the handler
        WorkflowSpec spec = conductor.hostedSpec(type).orElseGet(() -> WorkflowSpec.of(type).get(0));
        Map<String, Object> variables = execution(false).getVariables();
        Object instance = spec.newInstance();
        spec.restoreVariables(instance, variables == null ? Map.of() : variables);
        Object value = Replayer.invokeHandler(instance, m, null);
        return (V) Json.convert(Json.plain(value), m.getGenericReturnType());
    }

    /**
     * Waits until a task with this reference name is pending, then completes it with the given
     * output, the way a person answering a human task or an external callback would.
     */
    public void completeTask(String taskReferenceName, Object output, Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        long[] scheduledSince = {0};
        while (true) {
            Workflow execution = execution(true);
            long now = System.currentTimeMillis();
            boolean pending = execution.getTasks().stream().anyMatch(t -> {
                if (!taskReferenceName.equals(t.getReferenceTaskName())) {
                    return false;
                }
                if (t.getStatus() == Task.Status.IN_PROGRESS) {
                    return true;
                }
                if (t.getStatus() != Task.Status.SCHEDULED) {
                    return false;
                }
                if (!startedByTheDecide(t)) {
                    return true;
                }
                // still SCHEDULED well after the decide that scheduled it ended: it was not started
                // there, and is completed as it is
                if (scheduledSince[0] == 0) {
                    scheduledSince[0] = now;
                }
                return now - scheduledSince[0] >= STARTED_WITHIN.toMillis();
            });
            if (pending) {
                sendCompletion(taskReferenceName, output);
                return;
            }
            if (execution.getStatus().isTerminal()) {
                throw new IllegalStateException("execution ended before task " + taskReferenceName + " was pending");
            }
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("task " + taskReferenceName + " was not pending within " + timeout);
            }
            sleep(250);
        }
    }

    /**
     * The human tasks waiting for an answer now, in the order they were asked: the execution's
     * HUMAN tasks that are in progress. Empty when none is.
     */
    public List<HumanTaskHandle> humanTasks() {
        return openHumanTasks(execution(true));
    }

    /**
     * Waits until a human task is waiting for an answer and returns it: the first asked, when
     * several are. Throws {@link IllegalStateException} when the execution ends first, or when
     * none is waiting within {@code timeout}.
     */
    public HumanTaskHandle nextHumanTask(Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (true) {
            Workflow execution = execution(true);
            List<HumanTaskHandle> open = openHumanTasks(execution);
            if (!open.isEmpty()) {
                return open.get(0);
            }
            if (execution.getStatus().isTerminal()) {
                throw new IllegalStateException("execution " + workflowId + " ended (" + execution.getStatus()
                        + ") with no human task waiting");
            }
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("no human task was waiting in " + workflowId + " within " + timeout);
            }
            sleep(250);
        }
    }

    /**
     * Only IN_PROGRESS: the decide that schedules a HUMAN task starts it and writes it again
     * without reading what is stored, so an answer sent while it is SCHEDULED would be lost.
     */
    private List<HumanTaskHandle> openHumanTasks(Workflow execution) {
        return execution.getTasks().stream()
                .filter(t -> "HUMAN".equals(t.getTaskType()) && t.getStatus() == Task.Status.IN_PROGRESS)
                .sorted(Comparator.comparingInt(Task::getSeq))
                .map(t -> new HumanTaskHandle(this, t))
                .toList();
    }

    /** {@link HumanTaskHandle#complete}: refuses a task that has ended, whose answer the server would drop. */
    void completeHumanTask(HumanTaskHandle task, Object answer) {
        Task now = execution(true).getTasks().stream()
                .filter(t -> t.getTaskId().equals(task.taskId()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("human task " + task.ref() + " is not in execution " + workflowId));
        if (now.getStatus() != Task.Status.IN_PROGRESS) {
            throw new IllegalStateException("human task " + task.ref() + " was already answered or closed: " + now.getStatus());
        }
        sendCompletion(task.ref(), answer);
    }

    /**
     * Sent again only when the server did not apply it: the server completes the task of this name
     * that is pending then, which a late repeat can find to be another one.
     */
    private void sendCompletion(String taskReferenceName, Object output) {
        conductor.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.POST)
                .path("/tasks/{workflowId}/{taskRefName}/{status}")
                .addPathParam("workflowId", workflowId)
                .addPathParam("taskRefName", taskReferenceName)
                .addPathParam("status", TaskResult.Status.COMPLETED.name())
                .body(Json.encodeOutput(output)).retry(ConductorClientRequest.Retry.IF_NOT_APPLIED).build());
    }

    /**
     * A HUMAN or WAIT task is started by the decide that schedules it, which writes it once more,
     * IN_PROGRESS, without looking at what is stored: a completion sent while it is still SCHEDULED
     * would be overwritten, and the execution would wait on it forever. It is completed once started,
     * or once it has stayed SCHEDULED for {@link #STARTED_WITHIN}, long after that decide.
     */
    private static final Duration STARTED_WITHIN = Duration.ofSeconds(5);

    private static boolean startedByTheDecide(Task task) {
        return "HUMAN".equals(task.getTaskType()) || "WAIT".equals(task.getTaskType());
    }

    /**
     * Sends a message and returns its id. The id is chosen here and travels in the payload, so a
     * send that is repeated carries the same id: the handler lane applies each id once, and replies
     * are keyed by it. So it is also sent again when it is not known whether the server queued it:
     * the server queues a message each time one arrives, and the second one changes nothing.
     */
    private String send(String kind, String name, Object argument) {
        String id = UUID.randomUUID().toString();
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("kind", kind);
        message.put("name", name);
        message.put("id", id);
        if (argument != null) {
            message.put("args", Json.plain(argument));
        }
        conductor.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.POST)
                .path("/workflow/{workflowId}/messages").addPathParam("workflowId", workflowId)
                .body(message).retry(ConductorClientRequest.Retry.ALSO_IF_UNKNOWN).build());
        return id;
    }

    private Object awaitReply(String messageId) {
        long deadline = System.currentTimeMillis() + Duration.ofMinutes(3).toMillis();
        while (System.currentTimeMillis() < deadline) {
            Workflow execution = execution(false);
            Map<String, Object> replies = execution.getNativeState() == null ? Map.of() : execution.getNativeState().getReplies();
            if (replies.get(messageId) instanceof Map<?, ?> reply) {
                if (reply.containsKey("error")) {
                    throw new IllegalStateException("handler failed: " + reply.get("error"));
                }
                return reply.get("value");
            }
            if (execution.getStatus() == WorkflowStatus.PAUSED) {
                throw new IllegalStateException("workflow " + workflowId + " was paused before it ran the update "
                        + messageId + ": the update runs when the workflow is resumed");
            }
            if (execution.getStatus().isTerminal()) {
                // the handler lane is gone: no reply will ever come
                throw new IllegalStateException("workflow " + workflowId + " ended with status " + execution.getStatus()
                        + " before replying to message " + messageId);
            }
            sleep(200);
        }
        throw new IllegalStateException("no reply to message " + messageId + " within 3 minutes; is the workflow's host running?");
    }

    private Workflow execution(boolean includeTasks) {
        return workflows.getWorkflow(workflowId, includeTasks);
    }

    private static String name(Serializable handler, Class<? extends Annotation> kind) {
        Method m = MethodRefs.resolve(handler);
        Annotation a = m.getAnnotation(kind);
        if (a == null) {
            throw new IllegalArgumentException(m.getName() + " is not annotated with @" + kind.getSimpleName());
        }
        String value = a instanceof Signal s ? s.value() : a instanceof Update u ? u.value() : ((Query) a).value();
        return value.isBlank() ? m.getName() : value;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
