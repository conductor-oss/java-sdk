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
package sagafailure;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.common.run.Workflow.WorkflowStatus;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.doWhile;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A task failure the code catches, compensates for and throws again is marked where the run
 * ended, after the compensations; one it lets go at once shows on its own task. Each step in a
 * Java loop says which pass of the loop it ran in, also when each pass calls a different lambda.
 */
class SagaFailureTest {

    public static class Tasks {
        @WorkerTask("sf_book")
        public String book(@InputParam("what") String what) {
            if (what.equals("flight")) {
                throw new NonRetryableException("no flight");
            }
            return what + " booked";
        }

        @WorkerTask("sf_cancel")
        public String cancel(@InputParam("what") String what) {
            return what + " cancelled";
        }

        @WorkerTask("sf_note")
        public String note(@InputParam("what") String what) {
            return "noted " + what;
        }
    }

    public static class Saga {
        private final Tasks tasks;

        public Saga(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "sf_saga")
        public String run(@InputParam("trip") String trip) {
            List<Runnable> compensations = new ArrayList<>();
            try {
                compensations.add(() -> tasks.cancel("car"));
                tasks.book("car");
                compensations.add(() -> tasks.cancel("hotel"));
                tasks.book("hotel");
                compensations.add(() -> tasks.cancel("flight"));
                tasks.book("flight");
            } catch (TaskFailure e) {
                for (int i = compensations.size() - 1; i >= 0; i--) {
                    compensations.get(i).run();
                }
                throw e;
            }
            return "booked";
        }
    }

    public static class LetGo {
        private final Tasks tasks;

        public LetGo(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "sf_let_go")
        public String run(@InputParam("trip") String trip) {
            tasks.book("car");
            return tasks.book("flight");
        }
    }

    /** Two calls in each pass, through a helper: one pass each, not one per call. */
    public static class Helper {
        private final Tasks tasks;

        public Helper(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "sf_helper")
        public String run(@InputParam("trip") String trip) {
            for (String what : List.of("car", "hotel")) {
                both(what);
            }
            int[] pass = {0};
            doWhile("sf_again", () -> both("bike" + pass[0]++), () -> pass[0] < 2);
            return "done";
        }

        private void both(String what) {
            tasks.book(what);
            tasks.note(what);
        }
    }

    private static List<WorkflowTask> entries(DurableTestEnvironment server, String workflowId) {
        WorkflowClient workflows = new WorkflowClient(server.conductor().client());
        return workflows.getWorkflow(workflowId, true).getWorkflowDefinition().getTasks();
    }

    /** Each entry's reference name with its loops and passes, in the order the definition has them. */
    private static Map<String, String> loops(List<WorkflowTask> entries) {
        Map<String, String> out = new LinkedHashMap<>();
        for (WorkflowTask e : entries) {
            Object loops = e.getMetadata().get("loops");
            Object passes = e.getMetadata().get("passes");
            out.put(e.getTaskReferenceName(), loops == null ? "-" : loops + " " + passes);
        }
        return out;
    }

    @Test
    void aFailureCaughtCompensatedAndThrownAgainIsMarkedAfterTheCompensations() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer().workflows(Saga.class)
                .tasks(new Tasks())) {
            var handle = server.conductor().start(Saga::run, "trip");
            WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, () -> handle.result(Duration.ofSeconds(30)));
            assertTrue(failure.getMessage().contains("no flight"), failure.getMessage());
            List<WorkflowTask> entries = entries(server, handle.workflowId());
            List<String> refs = entries.stream().map(WorkflowTask::getTaskReferenceName).toList();
            assertEquals(List.of("sf_book", "sf_book_2", "sf_book_3", "sf_cancel", "sf_cancel_2", "sf_cancel_3", "throw"),
                    refs);
            WorkflowTask thrown = entries.get(entries.size() - 1);
            assertEquals("TERMINATE", thrown.getType());
            assertEquals("TaskFailure", thrown.getName());
            // after the loop, not in it
            assertFalse(thrown.getMetadata().containsKey("loops"), thrown.getMetadata().toString());
            // the compensations ran in three passes of the loop, one lambda each
            Map<String, String> loops = loops(entries);
            assertEquals("[Saga_loop_85] [1]", loops.get("sf_cancel"), loops.toString());
            assertEquals("[Saga_loop_85] [2]", loops.get("sf_cancel_2"), loops.toString());
            assertEquals("[Saga_loop_85] [3]", loops.get("sf_cancel_3"), loops.toString());
        }
    }

    @Test
    void aFailureLetGoAtOnceShowsOnItsOwnTask() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer().workflows(LetGo.class)
                .tasks(new Tasks())) {
            var handle = server.conductor().start(LetGo::run, "trip");
            assertThrows(WorkflowFailedException.class, () -> handle.result(Duration.ofSeconds(30)));
            List<String> refs = entries(server, handle.workflowId()).stream().map(WorkflowTask::getTaskReferenceName).toList();
            assertEquals(List.of("sf_book", "sf_book_2"), refs);
            WorkflowClient workflows = new WorkflowClient(server.conductor().client());
            assertEquals(WorkflowStatus.FAILED, workflows.getWorkflow(handle.workflowId(), false).getStatus());
        }
    }

    @Test
    void twoCallsOfOnePassThroughAHelperAreOnePass() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer().workflows(Helper.class)
                .tasks(new Tasks())) {
            var handle = server.conductor().start(Helper::run, "trip");
            assertEquals("done", handle.result(Duration.ofSeconds(30)));
            Map<String, String> loops = loops(entries(server, handle.workflowId()));
            String loop = "[Helper_loop_118]";
            assertEquals(loop + " [1]", loops.get("sf_book"), loops.toString());
            assertEquals(loop + " [1]", loops.get("sf_note"), loops.toString());
            assertEquals(loop + " [2]", loops.get("sf_book_2"), loops.toString());
            assertEquals(loop + " [2]", loops.get("sf_note_2"), loops.toString());
            assertEquals("[sf_again] [1]", loops.get("sf_book_3"), loops.toString());
            assertEquals("[sf_again] [1]", loops.get("sf_note_3"), loops.toString());
            assertEquals("[sf_again] [2]", loops.get("sf_book_4"), loops.toString());
            assertEquals("[sf_again] [2]", loops.get("sf_note_4"), loops.toString());
        }
    }
}
