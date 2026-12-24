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
package humanwait;

import java.time.Duration;

import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link HumanWait} on a real server: a signal ends the human task's wait, and the code then calls
 * a task. The server closes the human task as SKIPPED and schedules that task.
 */
@Tag("server")
class HumanWaitServerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);

    private static LiveServer.Hosted hosted;

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        hosted.conductor().host().workflows(HumanWait.class).tasks(new HumanWait.Tasks()).startHosting();
        hosted.awaitDefinitions(HumanWait.class);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    @Test
    void theCodeCallsATaskAfterTheConditionEndsTheHumanTasksWait() throws Exception {
        WorkflowHandle<String> run = hosted.conductor().start(HumanWait::run, "laptop");
        awaitTask(run.workflowId(), "approve");

        run.signal(HumanWait::withdraw);

        ServerExecution ended = ServerExecution.ended(hosted.client(), run.workflowId(), WAIT);
        assertEquals("COMPLETED", ended.status(), "tasks: " + ended.refs());
        assertEquals("SKIPPED", ended.task("approve").get("status"));
        assertEquals("COMPLETED", ended.task("hw_notify").get("status"));
        assertEquals("notified(laptop:CONDITION)", run.result(WAIT));
        ended.assertReplays(HumanWait.class);
    }

    /** Until the execution has the task: a signal before it would find the condition true at the call. */
    private static void awaitTask(String workflowId, String ref) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!ServerExecution.of(hosted.client(), workflowId).refs().contains(ref)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("no task " + ref + " within " + WAIT);
            }
            Thread.sleep(100);
        }
    }
}
