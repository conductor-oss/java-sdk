/*
 * Copyright 2022 Conductor Authors.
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
package com.netflix.conductor.client.automator;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.apache.commons.lang3.concurrent.BasicThreadFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.client.automator.filters.PollFilter;
import com.netflix.conductor.client.config.PropertyFactory;
import com.netflix.conductor.client.events.dispatcher.EventDispatcher;
import com.netflix.conductor.client.events.taskrunner.ActiveWorkersChanged;
import com.netflix.conductor.client.events.taskrunner.PollCompleted;
import com.netflix.conductor.client.events.taskrunner.PollFailure;
import com.netflix.conductor.client.events.taskrunner.PollStarted;
import com.netflix.conductor.client.events.taskrunner.TaskExecutionCompleted;
import com.netflix.conductor.client.events.taskrunner.TaskExecutionFailure;
import com.netflix.conductor.client.events.taskrunner.TaskExecutionQueueFull;
import com.netflix.conductor.client.events.taskrunner.TaskExecutionStarted;
import com.netflix.conductor.client.events.taskrunner.TaskPaused;
import com.netflix.conductor.client.events.taskrunner.TaskRunnerEvent;
import com.netflix.conductor.client.events.taskrunner.TaskUpdateCompleted;
import com.netflix.conductor.client.events.taskrunner.TaskUpdateFailure;
import com.netflix.conductor.client.events.taskrunner.ThreadUncaughtException;
import com.netflix.conductor.client.http.TaskClient;
import com.netflix.conductor.client.worker.Worker;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;

import io.orkes.conductor.client.http.FatalAuthenticationException;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Stopwatch;
import com.google.common.util.concurrent.Uninterruptibles;

class TaskRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(TaskRunner.class);
    private final TaskClient taskClient;
    private final int updateRetryCount;
    private final ExecutorService executorService;
    private final int taskPollTimeout;
    private final Semaphore permits;
    private final Worker worker;
    private final int pollingIntervalInMillis;
    private final String taskType;
    private final int errorAt;
    private int pollingErrorCount;
    private String domain;
    private volatile boolean pollingAndExecuting = true;
    private final List<PollFilter> pollFilters;
    private final EventDispatcher<TaskRunnerEvent> eventDispatcher;
    private final boolean enableUpdateV2;
    private static final int LEASE_EXTEND_RETRY_COUNT = 3;
    private static final double LEASE_EXTEND_DURATION_FACTOR = 0.8;
    private final ScheduledExecutorService leaseExtendExecutorService;
    private Map<String, ScheduledFuture<?>> leaseExtendMap = new ConcurrentHashMap<>();
    private final AtomicInteger activeWorkerCount = new AtomicInteger(0);
    private Runnable exitAction = () -> System.exit(1);

    TaskRunner(Worker worker,
               TaskClient taskClient,
               int updateRetryCount,
               Map<String, String> taskToDomain,
               String workerNamePrefix,
               int threadCount,
               int taskPollTimeout,
               List<PollFilter> pollFilters,
               EventDispatcher<TaskRunnerEvent> eventDispatcher,
               boolean useVirtualThreads) {
        this(worker, taskClient, updateRetryCount, taskToDomain, workerNamePrefix, threadCount, taskPollTimeout,
                pollFilters, eventDispatcher, useVirtualThreads, false, false, null);
    }

    /**
     * @param updateV2 complete tasks with update-v2, which hands back this worker's next task to run
     *     without a poll; also on when the {@code taskUpdateV2} system property or environment
     *     variable is set
     * @param domainFixed poll {@code fixedDomain}, whatever the properties and {@code taskToDomain}
     *     say, as the native workflow host does for workflow code (see {@link
     *     TaskRunnerConfigurer.Builder#withFixedDomain}); false to take the domain from them
     * @param fixedDomain the task domain to poll when {@code domainFixed}; null for the shared queue
     */
    TaskRunner(Worker worker,
               TaskClient taskClient,
               int updateRetryCount,
               Map<String, String> taskToDomain,
               String workerNamePrefix,
               int threadCount,
               int taskPollTimeout,
               List<PollFilter> pollFilters,
               EventDispatcher<TaskRunnerEvent> eventDispatcher,
               boolean useVirtualThreads,
               boolean updateV2,
               boolean domainFixed,
               String fixedDomain) {
        this.worker = worker;
        this.taskClient = taskClient;
        this.updateRetryCount = updateRetryCount;
        this.taskPollTimeout = taskPollTimeout;
        this.pollingIntervalInMillis = worker.getPollingInterval();
        this.taskType = worker.getTaskDefName();
        this.permits = new Semaphore(threadCount);
        this.pollFilters = pollFilters;
        this.eventDispatcher = eventDispatcher;
        this.enableUpdateV2 = updateV2 || Boolean.parseBoolean(System.getProperty("taskUpdateV2", "false")) || Boolean.parseBoolean(System.getenv("taskUpdateV2"));

        LOGGER.info("taskUpdateV2 is set to {} for {}", this.enableUpdateV2, worker.getTaskDefName());
        //1. Is there a worker level override?
        this.domain = PropertyFactory.getString(taskType, Worker.PROP_DOMAIN, null);
        if (this.domain == null) {
            //2. If not, is there a blanket override?
            this.domain = PropertyFactory.getString(Worker.PROP_ALL_WORKERS, Worker.PROP_DOMAIN, null);
        }
        if (this.domain == null) {
            //3. was it supplied as part of the config?
            this.domain = taskToDomain.get(taskType);
        }
        if (domainFixed) {
            this.domain = fixedDomain;
        }

        int defaultLoggingInterval = 100;
        int errorInterval = PropertyFactory.getInteger(taskType, Worker.PROP_LOG_INTERVAL, 0);
        if (errorInterval == 0) {
            errorInterval = PropertyFactory.getInteger(Worker.PROP_ALL_WORKERS, Worker.PROP_LOG_INTERVAL, 0);
        }
        if (errorInterval == 0) {
            errorInterval = defaultLoggingInterval;
        }
        this.errorAt = errorInterval;
        LOGGER.info("Polling errors will be sampled at every {} error (after the first 100 errors) for taskType {}", this.errorAt, taskType);
        this.uncaughtExceptionHandler = this::onUncaughtException;
        ThreadFactory threadFactory = null;
        if(useVirtualThreads) {
            threadFactory = Thread.ofVirtual().name(workerNamePrefix).uncaughtExceptionHandler(uncaughtExceptionHandler).factory();
        } else {
            threadFactory = new BasicThreadFactory.Builder()
                .namingPattern(workerNamePrefix)
                .uncaughtExceptionHandler(uncaughtExceptionHandler)
                .build();
        }
        this.executorService = Executors.newFixedThreadPool(threadCount, threadFactory);
        LOGGER.info("Starting Worker for taskType '{}' with {} threads, {} ms polling interval and domain {}",
                taskType,
                threadCount,
                pollingIntervalInMillis,
                domain);
        LOGGER.info("Polling errors for taskType {} will be printed at every {} occurrence.", taskType, errorAt);

        LOGGER.info("Initialized the task lease extend executor");
        leaseExtendExecutorService = Executors.newSingleThreadScheduledExecutor(
                new BasicThreadFactory.Builder()
                        .namingPattern("workflow-lease-extend-%d")
                        .daemon(true)
                        .uncaughtExceptionHandler(uncaughtExceptionHandler)
                        .build()
        );
    }

    @VisibleForTesting
    void setExitAction(Runnable exitAction) {
        this.exitAction = exitAction;
    }

    public void pollAndExecute() {
        Stopwatch stopwatch = null;
        while (pollingAndExecuting) {
            if (Thread.currentThread().isInterrupted()) {
                break; // Exit the loop if interrupted
            }

            try {
                List<Task> tasks = pollTasksForWorker();
                if (tasks.isEmpty()) {
                    if (stopwatch == null) {
                        stopwatch = Stopwatch.createStarted();
                    }
                    Uninterruptibles.sleepUninterruptibly(pollingIntervalInMillis, TimeUnit.MILLISECONDS);
                    continue;
                }
                if (stopwatch != null) {
                    stopwatch.stop();
                    LOGGER.trace("Poller for task {} waited for {} ms before getting {} tasks to execute", taskType, stopwatch.elapsed(TimeUnit.MILLISECONDS), tasks.size());
                    stopwatch = null;
                }
                tasks.forEach(task -> {
                    if (!submit(task)) {
                        permits.release();
                    }
                });
            } catch (Throwable t) {
                LOGGER.error(t.getMessage(), t);
            }
        }
    }

    /**
     * Runs a task on the executor, under a permit the caller holds. False when the executor refused
     * it: the permit is then the caller's to release.
     */
    private boolean submit(Task task) {
        Future<Task> taskFuture;
        try {
            taskFuture = this.executorService.submit(() -> this.processTask(task));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            LOGGER.error("Task rejected by executor (likely shutting down); dropping task {} of type {}",
                    task.getTaskId(), taskType, e);
            return false;
        }

        if (task.getResponseTimeoutSeconds() > 0 && worker.leaseExtendEnabled()) {
            ScheduledFuture<?> existingFuture = leaseExtendMap.remove(task.getTaskId());
            if (existingFuture != null) {
                existingFuture.cancel(false);
            }

            long delay = Math.round(task.getResponseTimeoutSeconds() * LEASE_EXTEND_DURATION_FACTOR);
            ScheduledFuture<?> leaseExtendFuture = leaseExtendExecutorService.scheduleWithFixedDelay(
                    extendLease(task, taskFuture),
                    delay,
                    delay,
                    TimeUnit.SECONDS
            );
            leaseExtendMap.put(task.getTaskId(), leaseExtendFuture);
        }
        return true;
    }

    public void shutdown(int timeout) {
        try {
            pollingAndExecuting = false;
            
            leaseExtendMap.values().forEach(future -> future.cancel(false));
            leaseExtendMap.clear();
            
            leaseExtendExecutorService.shutdown();
            if (!leaseExtendExecutorService.awaitTermination(timeout, TimeUnit.SECONDS)) {
                LOGGER.warn("Lease extend executor service did not terminate within {} seconds, forcing shutdown", timeout);
                leaseExtendExecutorService.shutdownNow();
            }
            
            executorService.shutdown();
            if (executorService.awaitTermination(timeout, TimeUnit.SECONDS)) {
                LOGGER.debug("tasks completed, shutting down");
            } else {
                LOGGER.warn(String.format("forcing shutdown after waiting for %s second", timeout));
                executorService.shutdownNow();
            }
        } catch (InterruptedException ie) {
            LOGGER.warn("shutdown interrupted, invoking shutdownNow");
            leaseExtendExecutorService.shutdownNow();
            executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private List<Task> pollTasksForWorker() {
        eventDispatcher.publish(new PollStarted(taskType));

        if (worker.paused()) {
            LOGGER.trace("Worker {} has been paused. Not polling anymore!", worker.getClass());
            eventDispatcher.publish(new TaskPaused(taskType));
            return List.of();
        }

        for (PollFilter filter : pollFilters) {
            if (!filter.filter(taskType, domain)) {
                LOGGER.trace("Filter returned false, not polling.");
                return List.of();
            }
        }

        int pollCount = 0;
        while (permits.tryAcquire()) {
            pollCount++;
        }

        if (pollCount == 0) {
            eventDispatcher.publish(new TaskExecutionQueueFull(taskType));
            return List.of();
        }

        List<Task> tasks = new LinkedList<>();
        Stopwatch stopwatch = Stopwatch.createStarted(); //TODO move this to the top?
        try {
            LOGGER.trace("Polling task of type: {} in domain: '{}' with size {}", taskType, domain, pollCount);
            tasks = pollTask(pollCount);

            // Set client receive time for all polled tasks
            long receiveTime = System.currentTimeMillis();
            for (Task task : tasks) {
                task.getExecutionMetadata().setClientReceiveTime(receiveTime);
            }

            permits.release(pollCount - tasks.size());        //release extra permits
            stopwatch.stop();
            long elapsed = stopwatch.elapsed(TimeUnit.MILLISECONDS);
            LOGGER.trace("Time taken to poll {} task with a batch size of {} is {} ms", taskType, tasks.size(), elapsed);
            eventDispatcher.publish(new PollCompleted(taskType, elapsed));
        } catch (Throwable e) {
            permits.release(pollCount - tasks.size());

            if (hasFatalAuthCause(e)) {
                LOGGER.error("Fatal authentication failure — terminating JVM");
                exitAction.run();
            }

            //For the first 100 errors, just print them as is...
            boolean printError = pollingErrorCount < 100 || pollingErrorCount % errorAt == 0;
            pollingErrorCount++;
            if (pollingErrorCount > 10_000_000) {
                //Reset after 10 million errors
                pollingErrorCount = 0;
            }
            if (printError) {
                LOGGER.error("Error polling for taskType: {}, error = {}", taskType, e.getMessage(), e);
            }

            if (stopwatch.isRunning()) {
                stopwatch.stop();
            }

            long elapsed = stopwatch.elapsed(TimeUnit.MILLISECONDS);
            eventDispatcher.publish(new PollFailure(taskType, elapsed, e));
        }

        return tasks;
    }

    private List<Task> pollTask(int count) {
        if (count < 1) {
            return Collections.emptyList();
        }
        String workerId = worker.getIdentity();
        LOGGER.debug("poll {} in the domain {} with batch size {}", taskType, domain, count);
        return taskClient.batchPollTasksInDomain(
                taskType, domain, workerId, count, this.taskPollTimeout);
    }

    @SuppressWarnings("FieldCanBeLocal")
    private final Thread.UncaughtExceptionHandler uncaughtExceptionHandler;

    private void onUncaughtException(Thread thread, Throwable error) {
        // JVM may be in unstable state, try to send metrics then exit.
        // Use publishSync (not publish) to avoid CompletableFuture.runAsync,
        // which requires heap allocation and ForkJoinPool thread handoff --
        // unsafe when the trigger may be OutOfMemoryError.
        LOGGER.error("Uncaught exception. Thread {} will exit now", thread, error);
        try {
            eventDispatcher.publishSync(new ThreadUncaughtException(taskType, error));
        } catch (Throwable t) {
            LOGGER.warn("Failed to publish ThreadUncaughtException event", t);
        }
    }

    private static boolean hasFatalAuthCause(Throwable t) {
        for (Throwable cause = t; cause != null; cause = cause.getCause()) {
            if (cause instanceof FatalAuthenticationException) {
                return true;
            }
        }
        return false;
    }

    private Task processTask(Task task) {
        Task next = null;
        try {
            next = runTask(task);
        } finally {
            // the next task update-v2 handed back runs now, on this task's permit, rather than
            // waiting for the poll loop, which may be in a long poll or its polling interval
            if (next == null || !submit(next)) {
                permits.release();
            }
        }
        return task;
    }

    /** Runs one task and sends its result; returns the next task update-v2 handed back, or null. */
    private Task runTask(Task task) {
        eventDispatcher.publish(new TaskExecutionStarted(taskType, task.getTaskId(), worker.getIdentity()));
        eventDispatcher.publish(new ActiveWorkersChanged(taskType, activeWorkerCount.incrementAndGet()));

        // record execution start time for a task
        task.getExecutionMetadata().setExecutionStartTime(System.currentTimeMillis());

        LOGGER.trace("Executing task: {} of type: {} in worker: {} at {}", task.getTaskId(), taskType, worker.getClass().getSimpleName(), worker.getIdentity());
        LOGGER.trace("task {} is getting executed after {} ms of getting polled", task.getTaskId(), (System.currentTimeMillis() - task.getStartTime()));
        Stopwatch stopwatch = Stopwatch.createStarted();
        Task next = null;
        try {
            next = executeTask(worker, task);
            stopwatch.stop();
            long elapsed = stopwatch.elapsed(TimeUnit.MILLISECONDS);
            LOGGER.trace(
                    "Took {} ms to execute and update task with id {}",
                    elapsed,
                    task.getTaskId());
        } catch (Throwable t) {
            task.setStatus(Task.Status.FAILED);
            TaskResult result = new TaskResult(task);
            next = handleException(t, result, worker, task);
        } finally {
            cancelLeaseExtension(task.getTaskId());
            eventDispatcher.publish(new ActiveWorkersChanged(taskType, activeWorkerCount.decrementAndGet()));
        }
        return next;
    }

    /** Runs the task and sends its result; returns the next task update-v2 handed back, or null. */
    private Task executeTask(Worker worker, Task task) {
        if (task == null || task.getTaskDefName().isEmpty()) {
            LOGGER.warn("Empty task {}", worker.getTaskDefName());
            return null;
        }

        // Calculate  inbound network latency
        try {
            if(task.getExecutionMetadata().getServerSendTime() != null ){
                long serverSentTime = task.getExecutionMetadata().getServerSendTime();
                long networkLatency = System.currentTimeMillis() - serverSentTime;
                task.getExecutionMetadata().setPollNetworkLatency(networkLatency);
                LOGGER.debug("Task {} inbound network latency: {} ms", task.getTaskId(), networkLatency);
            }
        } catch (Exception e) {
            LOGGER.warn("Error calculating inbound network latency for task {}: {}", task.getTaskId(), e.getMessage());
        }

        Stopwatch stopwatch = Stopwatch.createStarted();
        TaskResult result = null;
        try {
            LOGGER.trace(
                    "Executing task: {} in worker: {} at {}",
                    task.getTaskId(),
                    worker.getClass().getSimpleName(),
                    worker.getIdentity());
            result = worker.execute(task);
            stopwatch.stop();
            eventDispatcher.publish(new TaskExecutionCompleted(taskType, task.getTaskId(), worker.getIdentity(), stopwatch.elapsed(TimeUnit.MILLISECONDS)));
            // record execution end time in task
            task.getExecutionMetadata().setExecutionEndTime(System.currentTimeMillis());
            result.setWorkflowInstanceId(task.getWorkflowInstanceId());
            result.setTaskId(task.getTaskId());
            result.setWorkerId(worker.getIdentity());
        } catch (Exception e) {
            if (stopwatch.isRunning()) {
                stopwatch.stop();
            }
            eventDispatcher.publish(new TaskExecutionFailure(taskType, task.getTaskId(), worker.getIdentity(), e, stopwatch.elapsed(TimeUnit.MILLISECONDS)));

            LOGGER.error(
                    "Unable to execute task: {} of type: {}",
                    task.getTaskId(),
                    task.getTaskDefName(),
                    e);
            if (result == null) {
                task.setStatus(Task.Status.FAILED);
                result = new TaskResult(task);
            }
            // sends the result; sent again below, update-v2 would hand back a second next task
            return handleException(e, result, worker, task);
        }

        LOGGER.trace(
                "Task: {} executed by worker: {} at {} with status: {}",
                task.getTaskId(),
                worker.getClass().getSimpleName(),
                worker.getIdentity(),
                result.getStatus());
        return updateTaskResult(updateRetryCount, task, result, worker);
    }

    /** Sends the result; returns the next task update-v2 handed back, or null. */
    private Task updateTaskResult(int count, Task task, TaskResult result, Worker worker) {
        Stopwatch updateStopwatch = Stopwatch.createStarted();
        Task next = null;
        try {
            // upload if necessary
            Optional<String> optionalExternalStorageLocation =
                    retryOperation(
                            (TaskResult taskResult) -> upload(taskResult, task.getTaskType()),
                            count,
                            result,
                            "evaluateAndUploadLargePayload");

            if (optionalExternalStorageLocation.isPresent()) {
                result.setExternalOutputPayloadStoragePath(optionalExternalStorageLocation.get());
                result.setOutputData(null);
            }

            // Add outbound timing
            long clientSendTime = System.currentTimeMillis();
            result.getExecutionMetadata().setClientSendTime(clientSendTime);
            LOGGER.debug("Task {} outbound send time: {}", task.getTaskId(), clientSendTime);

            if(enableUpdateV2 && pollsNow()) {
                Task nextTask = retryOperation(
                        (TaskResult taskResult) -> taskClient.updateTaskV2(taskResult, taskType),
                        count,
                        result,
                        "updateTaskV2");
                if (nextTask != null) {
                    nextTask.getExecutionMetadata().setClientReceiveTime(System.currentTimeMillis());
                    next = nextTask;
                }
            } else {
                retryOperation(
                        (TaskResult taskResult) -> {
                            taskClient.updateTask(taskResult, taskType);
                            return null;
                        },
                        count,
                        result,
                        "updateTask");
            }

            updateStopwatch.stop();
            eventDispatcher.publish(new TaskUpdateCompleted(
                    taskType,
                    task.getTaskId(),
                    worker.getIdentity(),
                    task.getWorkflowInstanceId(),
                    updateStopwatch.elapsed(TimeUnit.MILLISECONDS)));
        } catch (Exception e) {
            if (updateStopwatch.isRunning()) {
                updateStopwatch.stop();
            }
            eventDispatcher.publish(new TaskUpdateFailure(
                    taskType,
                    task.getTaskId(),
                    worker.getIdentity(),
                    task.getWorkflowInstanceId(),
                    e,
                    updateStopwatch.elapsed(TimeUnit.MILLISECONDS)));
            worker.onErrorUpdate(task);
            if (e instanceof Refused) {
                // expected when a task moved to another worker meanwhile, after a pause or a cut
                LOGGER.warn("The server refused the result of task {} ({}) from worker {}: {}", task.getTaskId(),
                        task.getTaskDefName(), worker.getIdentity(), e.getCause().getMessage());
            } else {
                LOGGER.error(
                        String.format(
                                "Failed to update result: %s for task: %s in worker: %s",
                                result.toString(), task.getTaskDefName(), worker.getIdentity()),
                        e);
            }
        }
        return next;
    }

    /**
     * Whether the poll loop would take a task now: it is running, the worker is not paused and no
     * poll filter holds it back. Only then is a result sent with update-v2, which hands back the
     * next task.
     */
    private boolean pollsNow() {
        return pollingAndExecuting && !worker.paused()
                && pollFilters.stream().allMatch(filter -> filter.filter(taskType, domain));
    }

    private Optional<String> upload(TaskResult result, String taskType) {
        try {
            return taskClient.evaluateAndUploadLargePayload(result.getOutputData(), taskType);
        } catch (IllegalArgumentException iae) {
            result.setReasonForIncompletion(iae.getMessage());
            result.setOutputData(null);
            result.setStatus(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR);
            return Optional.empty();
        }
    }

    private <T, R> R retryOperation(Function<T, R> operation, int count, T input, String opName) {
        int index = 0;
        while (index < count) {
            try {
                return operation.apply(input);
            } catch (Exception e) {
                if (refused(e)) {
                    // the server answered no (a 409 when the task is no longer this worker's, a 404
                    // when it is gone): asking again gets the same answer, and held this thread
                    throw new Refused(opName, e);
                }
                LOGGER.error("Error executing {}", opName, e);
                index++;
                Uninterruptibles.sleepUninterruptibly(500L * (count + 1), TimeUnit.MILLISECONDS);
            }
        }
        throw new RuntimeException("Exhausted retries performing " + opName);
    }

    /**
     * The server refused the request (4xx): repeating it will not help. Not a timeout (408), a
     * request too early (425) or too many requests (429): those are worth another try.
     */
    private static boolean refused(Exception e) {
        if (!(e instanceof io.orkes.conductor.client.http.ApiException api)) {
            return false;
        }
        int status = api.getStatusCode();
        return status >= 400 && status < 500 && status != 408 && status != 425 && status != 429;
    }

    /** A request the server refused, which is not retried. */
    private static final class Refused extends RuntimeException {
        Refused(String opName, Exception cause) {
            super("The server refused " + opName + ": " + cause.getMessage(), cause);
        }
    }

    private Task handleException(Throwable t, TaskResult result, Worker worker, Task task) {
        LOGGER.error(String.format("Error while executing task %s", task.toString()), t);
        result.setStatus(TaskResult.Status.FAILED);
        result.setReasonForIncompletion("Error while executing the task: " + t);
        StringWriter stringWriter = new StringWriter();
        t.printStackTrace(new PrintWriter(stringWriter));
        result.log(stringWriter.toString());
        return updateTaskResult(updateRetryCount, task, result, worker);
    }

    private Runnable extendLease(Task task, Future<Task> taskCompletableFuture) {
        return () -> {
            if (taskCompletableFuture.isDone()) {
                LOGGER.warn(
                    "Task {} has already completed. Skipping lease extension. "
                    + "This is expected and can occasionally occur due to a race condition. "
                    + "Cleaning up the lease extension future.",
                    task.getTaskId()
                );
                cancelLeaseExtension(task.getTaskId());
                return;
            }
            LOGGER.info("Attempting to extend lease for {}", task.getTaskId());
            try {
                TaskResult result = new TaskResult(task);
                result.setExtendLease(true);
                /*
                 // @formatter:off
                 It's safe to call this even after the task is completed.

                 On the server side, if TaskResult.extendLease is true, all other fields in TaskResult are ignored.
                 Example server logic:
                   public void updateTask(TaskResult taskResult) {
                       // some validation logic
                       if (taskResult.isExtendLease()) {
                           extendLease(taskResult);
                           return;
                       }
                       // normal task update logic
                   }

                 The server also checks the task status and will not extend the lease if the task is already completed.

                 // NOTE: The current Conductor API design is not ideal for lease extension.
                 // Ideally, extending a lease should be handled by a dedicated API endpoint,
                 // rather than by overloading the updateTask endpoint with an extendLease flag.
                 // Using a separate endpoint would make the intent clear and avoid confusion
                 // about possible race conditions between task completion and lease extension.
                 // The current approach can be confusing, as it mixes lease extension with task updates.
                 // @formatter:on
                */
                retryOperation(
                        (TaskResult taskResult) -> {
                            taskClient.updateTask(taskResult, task.getTaskDefName());
                            return null;
                        },
                        LEASE_EXTEND_RETRY_COUNT,
                        result,
                        "extend lease");
            } catch (Exception e) {
                LOGGER.error("Failed to extend lease for {}", task.getTaskId(), e);
            }
        };
    }

    private void cancelLeaseExtension(String taskId) {
        ScheduledFuture<?> scheduledFuture = leaseExtendMap.remove(taskId);
        if (scheduledFuture != null) {
            scheduledFuture.cancel(false);
            LOGGER.trace("Cancelled lease extension for task {}", taskId);
        }
    }
}
