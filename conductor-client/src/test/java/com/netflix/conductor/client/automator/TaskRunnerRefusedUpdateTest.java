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
package com.netflix.conductor.client.automator;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.events.dispatcher.EventDispatcher;
import com.netflix.conductor.client.events.taskrunner.TaskRunnerEvent;
import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.TaskClient;
import com.netflix.conductor.client.worker.Worker;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A result the server refuses (a 4xx, such as 409 when the task is no longer this worker's) is not
 * sent again: the server would give the same answer, and each retry held the worker's thread.
 */
class TaskRunnerRefusedUpdateTest {

    private TaskRunner runner;

    @AfterEach
    void tearDown() {
        if (runner != null) {
            runner.shutdown(1);
        }
    }

    @Test
    void aRefusedResultIsSentOnce() {
        Task task = new Task();
        task.setTaskId("t1");
        task.setTaskType("refused_task");
        task.setTaskDefName("refused_task");
        task.setWorkflowInstanceId("w1");
        task.setStatus(Task.Status.IN_PROGRESS);

        Worker worker = mock(Worker.class);
        when(worker.getTaskDefName()).thenReturn("refused_task");
        when(worker.getPollingInterval()).thenReturn(100);
        when(worker.getIdentity()).thenReturn("w");
        when(worker.execute(any())).thenAnswer(i -> {
            TaskResult r = new TaskResult(i.getArgument(0));
            r.setStatus(TaskResult.Status.COMPLETED);
            return r;
        });

        TaskClient taskClient = mock(TaskClient.class);
        when(taskClient.batchPollTasksInDomain(anyString(), any(), anyString(), anyInt(), anyInt()))
                .thenReturn(List.of(task))
                .thenReturn(List.of());
        when(taskClient.evaluateAndUploadLargePayload(any(), anyString())).thenReturn(java.util.Optional.empty());
        org.mockito.Mockito.doThrow(new ConductorClientException(409, "the task is not leased to this worker"))
                .when(taskClient).updateTask(any(TaskResult.class), anyString());

        @SuppressWarnings("unchecked")
        EventDispatcher<TaskRunnerEvent> events = (EventDispatcher<TaskRunnerEvent>) mock(EventDispatcher.class);
        runner = new TaskRunner(worker, taskClient, 3, Map.of(), "refused-", 1, 100, List.of(), events, false);
        Thread poll = new Thread(runner::pollAndExecute);
        poll.setDaemon(true);
        poll.start();

        // three attempts two seconds apart before: one now, and no second within the window
        verify(taskClient, after((int) TimeUnit.SECONDS.toMillis(5)).times(1)).updateTask(any(TaskResult.class), anyString());
    }
}
