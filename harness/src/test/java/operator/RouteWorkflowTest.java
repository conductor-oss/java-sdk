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

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A decision in code between two tasks. route_decide answers "x" the first time for an id and "y"
 * after that, so a second execution for the same id takes the other case. The reruns of the
 * decision need a server.
 */
class RouteWorkflowTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(RouteWorkflow.class)
            .tasks(new ShipmentTasks());

    @Test
    void theFirstRunTakesCaseX() {
        TestRun<String> run = env.start(RouteWorkflow::route, UUID.randomUUID().toString());

        assertEquals("x/ran-x/after-ran-x", run.result());
        assertEquals(List.of("route_decide", "route", "route_x", "route_after"), run.ranTasks());
        assertEquals(Map.of("ran", "ran-x"), run.inputOf("route_after"));
    }

    @Test
    void aDecisionThatAnswersYTakesCaseY() {
        String id = UUID.randomUUID().toString();
        assertEquals("x/ran-x/after-ran-x", env.start(RouteWorkflow::route, id).result());

        TestRun<String> again = env.start(RouteWorkflow::route, id);

        assertEquals("y/ran-y/after-ran-y", again.result());
        assertEquals(List.of("route_decide", "route", "route_y", "route_after"), again.ranTasks());
        assertEquals(Map.of("ran", "ran-y"), again.inputOf("route_after"));
    }

    @Test
    void aDecisionWithNoCaseFailsTheRun() {
        env.task("route_decide").respond("z");

        WorkflowFailedException e = assertThrows(
                WorkflowFailedException.class,
                () -> env.start(RouteWorkflow::route, UUID.randomUUID().toString()).result());

        assertEquals("switch route has no case for z", e.getMessage());
    }
}
