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
package teardown;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TeardownWait} on a real server, which must take messages
 * ({@code conductor.workflow-message-queue.enabled}). A handler run reads the conditions of the
 * waits from a copy of the code that it then drops; what the code does as that copy is unwound is
 * not the execution's, so a message that changes nothing leaves every wait waiting.
 */
@Tag("server")
class TeardownWaitServerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);

    private static LiveServer.Hosted hosted;

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        hosted.conductor().host().workflows(TeardownWait.class).startHosting();
        hosted.awaitDefinitions(TeardownWait.class);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    @Test
    void aMessageThatChangesNothingLeavesAWaitWhoseFinallyBlockChangesWhatItsConditionReads() throws Exception {
        assertOnlyAnApprovalEndsTheWait(TeardownWait::waitNotingItLeft);
    }

    @Test
    void aMessageThatChangesNothingLeavesAWaitWhoseCatchChangesWhatItsConditionReads() throws Exception {
        assertOnlyAnApprovalEndsTheWait(TeardownWait::waitCatching);
    }

    private static void assertOnlyAnApprovalEndsTheWait(Fn1<TeardownWait, String, String> wait) throws Exception {
        WorkflowHandle<String> run = hosted.conductor().start(wait, "order-" + UUID.randomUUID());
        try {
            awaitTask(run, "condition");

            assertEquals("nudged", run.update(TeardownWait::nudge));
            // the reply to an update and the waits its handler run ends are applied together
            ServerExecution nudged = ServerExecution.of(hosted.client(), run.workflowId());
            assertEquals("IN_PROGRESS", nudged.task("condition").get("status"), "nothing the condition reads has changed");
            assertEquals("RUNNING", nudged.status());

            run.signal(TeardownWait::approve);
            ServerExecution ended = ServerExecution.ended(hosted.client(), run.workflowId(), WAIT);
            assertEquals("COMPLETED", ended.status(), "tasks: " + ended.refs());
            assertEquals("approved", run.result(WAIT));
            assertEquals(List.of("condition"), ended.refs().stream().filter(ref -> ref.startsWith("condition")).toList());
            ended.assertReplays(TeardownWait.class);
        } finally {
            if ("RUNNING".equals(ServerExecution.of(hosted.client(), run.workflowId()).status())) {
                run.terminate("the test ended");
            }
        }
    }

    /** Until the execution has the task: a message before it would find the code not yet waiting. */
    private static void awaitTask(WorkflowHandle<String> run, String ref) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!ServerExecution.of(hosted.client(), run.workflowId()).refs().contains(ref)) {
            assertTrue(System.nanoTime() < deadline, "no task " + ref + " within " + WAIT);
            Thread.sleep(50);
        }
    }
}
