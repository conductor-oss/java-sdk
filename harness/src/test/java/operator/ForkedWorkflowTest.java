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
package operator;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Two branches joined, then a task. The reruns inside the fork need a server. */
class ForkedWorkflowTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(ForkedWorkflow.class)
            .tasks(new ShipmentTasks());

    @Test
    void joinsBothBranchesThenRunsTheTaskAfterTheJoin() {
        String id = UUID.randomUUID().toString();

        TestRun<String> run = env.start(ForkedWorkflow::run, id);

        assertEquals("L+R joined", run.result());
        assertEquals(List.of("fork_left", "fork_right", "fork", "fork_join", "fork_after"), run.ranTasks());
        assertEquals(Map.of("id", id, "both", "L+R"), run.inputOf("fork_after"));
        assertEquals(1, runs("left", id));
        assertEquals(1, runs("right", id));
        assertEquals(1, runs("after", id));
    }

    @Test
    void aFailedBranchFailsTheRunAtTheJoinAndNothingAfterItRuns() {
        String id = UUID.randomUUID().toString();
        env.task("fork_right").terminal("right branch broke");

        WorkflowFailedException e =
                assertThrows(WorkflowFailedException.class, () -> env.start(ForkedWorkflow::run, id).result());

        assertEquals("task fork_right FAILED_WITH_TERMINAL_ERROR: right branch broke", e.getMessage());
        assertEquals(1, runs("left", id));
        assertEquals(0, runs("after", id));
    }

    private static int runs(String task, String id) {
        AtomicInteger n = ShipmentTasks.forkRuns.get(task + "/" + id);
        return n == null ? 0 : n.get();
    }
}
