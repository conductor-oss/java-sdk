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

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Two lanes joined without get(): an uncaught failure in the label lane fails the workflow. */
class LaneFailureWorkflowTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(LaneFailureWorkflow.class)
            .tasks(new ShipmentTasks());

    @BeforeEach
    @AfterEach
    void resetTheStation() {
        ShipmentTasks.packCalls.set(0);
        ShipmentTasks.carrierDown.set(true);
    }

    @Test
    void anUncaughtFailureInAJoinedLaneFailsTheWorkflow() {
        WorkflowFailedException e = assertThrows(
                WorkflowFailedException.class, () -> env.start(LaneFailureWorkflow::run, "trk-lane").result());

        assertEquals("task shipment_label FAILED_WITH_TERMINAL_ERROR: carrier unavailable", e.getMessage());
        // the pack lane ran too, its dropped request retried
        assertEquals(2, ShipmentTasks.packCalls.get());
    }

    @Test
    void bothLanesJoinOnceTheCarrierIsUp() {
        ShipmentTasks.carrierDown.set(false);

        TestRun<String> run = env.start(LaneFailureWorkflow::run, "trk-lane");

        assertEquals("unreachable while the carrier is down", run.result());
        assertEquals(List.of("shipment_pack", "shipment_label", "fork", "fork_join"), run.ranTasks());
        assertEquals(Map.of("orderId", "trk-lane", "weight", 20), run.inputOf("shipment_pack"));
        assertEquals(Map.of("trackingId", "trk-lane", "boxes", 1), run.inputOf("shipment_label"));
    }
}
