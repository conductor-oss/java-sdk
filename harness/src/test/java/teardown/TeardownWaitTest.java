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
import java.util.UUID;

import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TeardownWait} through the worker and the replay, with the server in the test's process:
 * what {@code TeardownWaitServerTest} checks on a real server.
 */
@Timeout(120)
class TeardownWaitTest {

    private DurableTestEnvironment env;

    @BeforeEach
    void host() {
        env = DurableTestEnvironment.inMemoryServer().workflows(TeardownWait.class);
    }

    @AfterEach
    void stop() {
        env.close();
    }

    @Test
    void aMessageThatChangesNothingLeavesAWaitWhoseFinallyBlockChangesWhatItsConditionReads() throws Exception {
        assertOnlyAnApprovalEndsTheWait(TeardownWait::waitNotingItLeft);
    }

    @Test
    void aMessageThatChangesNothingLeavesAWaitWhoseCatchChangesWhatItsConditionReads() throws Exception {
        assertOnlyAnApprovalEndsTheWait(TeardownWait::waitCatching);
    }

    private void assertOnlyAnApprovalEndsTheWait(Fn1<TeardownWait, String, String> wait) throws Exception {
        TestRun<String> run = env.start(wait, "order-" + UUID.randomUUID());
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!execution(run).refs().contains("condition")) {
            assertTrue(System.nanoTime() < deadline, "the code never waited");
            Thread.sleep(20);
        }

        assertEquals("nudged", run.update(TeardownWait::nudge));
        // the reply to an update and the waits its handler run ends are applied together
        assertEquals("IN_PROGRESS", execution(run).task("condition").get("status"), "nothing the condition reads has changed");

        run.signal(TeardownWait::approve);
        assertEquals("approved", run.result());
    }

    private ServerExecution execution(TestRun<String> run) {
        return ServerExecution.of(env.conductor().client(), run.workflowId());
    }
}
