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
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import operator.ShipmentWorkflow.Order;
import operator.ShipmentWorkflow.Shipment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shipment, in memory: the packing station drops the first request and the retry recovers it;
 * the label task fails while the carrier is down and the code does not catch it. Retry, rerun from
 * a task, restart and the failure workflow the server starts need a server: see {@link
 * OperatorServerTest}.
 */
class ShipmentWorkflowTest {

    // created here, not by the environment, so the test can read its @Variable after the run
    private final ShipmentWorkflow workflow = new ShipmentWorkflow(Conductor.stub(ShipmentTasks.class));

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(ShipmentWorkflow.class, () -> workflow)
            .tasks(new ShipmentTasks());

    @BeforeEach
    @AfterEach
    void resetTheStation() {
        ShipmentTasks.packCalls.set(0);
        ShipmentTasks.carrierDown.set(true);
    }

    @Test
    void failsWithTheLabelTaskWhileTheCarrierIsDown() {
        WorkflowFailedException e = assertThrows(
                WorkflowFailedException.class, () -> env.start(ShipmentWorkflow::ship, new Order("o-1", 25)).result());

        assertEquals("task shipment_label FAILED_WITH_TERMINAL_ERROR: carrier unavailable", e.getMessage());
        // a transient task failure is retried, not raised: the dropped request and its retry
        assertEquals(2, ShipmentTasks.packCalls.get());
    }

    @Test
    void shipsWithALabelForTheRecordedTrackingIdOnceTheCarrierIsUp() throws Exception {
        ShipmentTasks.carrierDown.set(false);

        TestRun<Shipment> run = env.start(ShipmentWorkflow::ship, new Order("o-1", 25));
        Shipment shipment = run.result();

        assertEquals("o-1", shipment.orderId());
        assertTrue(shipment.trackingId().matches("trk-[0-9a-f]{8}"), shipment.trackingId());
        assertEquals("LABEL-" + shipment.trackingId() + "-x2", shipment.label());
        assertEquals(List.of("trackingId", "shipment_pack", "shipment_label"), run.ranTasks());
        assertEquals(Map.of("orderId", "o-1", "weight", 25), run.inputOf("shipment_pack"));
        assertEquals(Map.of("trackingId", shipment.trackingId(), "boxes", 2), run.inputOf("shipment_label"));
        assertEquals(2, ShipmentTasks.packCalls.get());
        assertEquals(Map.of("stage", "shipped"), variables());
    }

    @Test
    void packingThatKeepsFailingFailsTheRunBeforeAnyLabel() {
        AtomicInteger packAttempts = new AtomicInteger();
        AtomicInteger labels = new AtomicInteger();
        env.task("shipment_pack").answer(input -> {
            packAttempts.incrementAndGet();
            throw new IllegalStateException("packing station offline");
        });
        env.task("shipment_label").answer(input -> {
            labels.incrementAndGet();
            return "LABEL";
        });

        WorkflowFailedException e = assertThrows(
                WorkflowFailedException.class, () -> env.start(ShipmentWorkflow::ship, new Order("o-2", 25)).result());

        assertEquals("task shipment_pack FAILED: packing station offline", e.getMessage());
        assertEquals(4, packAttempts.get()); // the first attempt and the 3 retries a task gets by default
        assertEquals(0, labels.get());
    }

    @Test
    void aFailedShipmentNamesTheShipmentFailureWorkflow() throws Exception {
        Workflow shipment = ShipmentWorkflow.class.getMethod("ship", Order.class).getAnnotation(Workflow.class);
        Workflow failure = ShipmentFailureWorkflow.class.getMethod("handle", Map.class).getAnnotation(Workflow.class);

        assertEquals(failure.name(), shipment.failureWorkflow());
    }

    /** The workflow's variables, as the host records them on the execution. */
    private Map<String, Object> variables() throws NoSuchMethodException {
        return WorkflowSpec.forMethod(ShipmentWorkflow.class.getMethod("ship", Order.class)).captureVariables(workflow);
    }
}
