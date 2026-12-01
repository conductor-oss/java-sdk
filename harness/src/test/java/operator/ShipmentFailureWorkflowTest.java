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

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The failure workflow, started here with the input the server gives it: the failed execution's
 * id, status and reason. That the server starts it for a failed shipment needs a server.
 */
class ShipmentFailureWorkflowTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(ShipmentFailureWorkflow.class)
            .tasks(new ShipmentTasks());

    @Test
    void recordsTheFailedExecutionAndWhyItFailed() {
        String failedId = "wf-" + UUID.randomUUID();
        String reason = "task shipment_label FAILED_WITH_TERMINAL_ERROR: carrier unavailable";

        TestRun<String> run = env.start(
                ShipmentFailureWorkflow::handle,
                Map.of("workflowId", failedId, "failureStatus", "FAILED", "reason", reason));

        assertEquals("recorded failure of " + failedId + ": " + reason, run.result());
        assertTrue(ShipmentTasks.failedShipments.contains(failedId));
        assertEquals(List.of("shipment_record_failure"), run.ranTasks());
        assertEquals(Map.of("workflowId", failedId, "reason", reason), run.inputOf("shipment_record_failure"));
    }
}
