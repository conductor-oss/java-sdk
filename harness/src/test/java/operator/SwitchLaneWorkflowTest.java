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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A lane that ends in a decision, joined. In memory the lanes run one after the other, so when the
 * join ends relative to the chosen task, and how the definition draws the other case, need a server.
 */
class SwitchLaneWorkflowTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(SwitchLaneWorkflow.class)
            .tasks(new ShipmentTasks());

    @Test
    void theJoinedLaneCompletesWithTheChosenCasesResult() {
        String id = UUID.randomUUID().toString();

        TestRun<String> run = env.start(SwitchLaneWorkflow::run, id);

        assertEquals("slow+R", run.result());
        assertEquals(List.of("lane_route", "lane_slow", "fork_right", "fork", "fork_join"), run.ranTasks());
        assertFalse(run.ran("route_y"));
        assertEquals(Map.of("id", id), run.inputOf("lane_slow"));
        assertEquals(1, rightRuns(id));
    }

    @Test
    void aFailedChosenCaseFailsTheRunAtTheJoin() {
        String id = UUID.randomUUID().toString();
        env.task("lane_slow").terminal("slow lane crashed");

        WorkflowFailedException e =
                assertThrows(WorkflowFailedException.class, () -> env.start(SwitchLaneWorkflow::run, id).result());

        assertEquals("task lane_slow FAILED_WITH_TERMINAL_ERROR: slow lane crashed", e.getMessage());
        assertEquals(1, rightRuns(id)); // the other lane still ran
    }

    private static int rightRuns(String id) {
        AtomicInteger n = ShipmentTasks.forkRuns.get("right/" + id);
        return n == null ? 0 : n.get();
    }
}
