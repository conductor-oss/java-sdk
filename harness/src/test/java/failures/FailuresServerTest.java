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
package failures;

import java.time.Duration;
import java.util.List;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What an exception thrown by workflow code does on a real server ({@link Failures}). */
@Tag("server")
class FailuresServerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);

    private static LiveServer.Hosted hosted;

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        hosted.conductor().host().workflows(Failures.class).tasks(new Failures.Tasks()).startHosting();
        hosted.awaitDefinitions(Failures.class);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    @Test
    void anOrderWithItemsIsShipped() {
        assertEquals("shipped 3 of ord-1", hosted.conductor().start(Failures::validate, "ord-1").result(WAIT));
    }

    @Test
    void anExceptionFromTheWorkflowMethodFailsTheWorkflowWithItAsTheReason() throws Exception {
        WorkflowHandle<String> run = hosted.conductor().start(Failures::validate, "ord-0");
        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, () -> run.result(WAIT));
        assertTrue(failure.getMessage().contains("order ord-0 has no items"), failure.getMessage());
        ServerExecution execution = ServerExecution.of(hosted.client(), run.workflowId());
        assertEquals("FAILED", execution.status());
        assertFalse(execution.tasks().stream().anyMatch(t -> "failures_ship".equals(t.get("referenceTaskName"))
                && "COMPLETED".equals(t.get("status"))), "the code threw before it shipped");
        execution.assertReplays(Failures.class);
    }

    @Test
    void anExceptionInALaneNothingWaitsForIsLoggedNotFailed() throws Exception {
        WorkflowHandle<String> run = hosted.conductor().start(Failures::background, "ord-1");
        assertEquals("shipped 3 of ord-1", run.result(WAIT));
        // the log of the task the lane ran last
        String auditId = String.valueOf(ServerExecution.of(hosted.client(), run.workflowId()).task("failures_audit").get("taskId"));
        List<String> logs = List.of();
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (logs.stream().noneMatch(l -> l.contains("audit of ord-1 found a mismatch")) && System.nanoTime() < deadline) {
            Thread.sleep(100);
            logs = ServerExecution.logs(hosted.client(), auditId);
        }
        assertTrue(logs.stream().anyMatch(l -> l.contains("audit of ord-1 found a mismatch")), "audit log: " + logs);
        ServerExecution.of(hosted.client(), run.workflowId()).assertReplays(Failures.class);
    }
}
