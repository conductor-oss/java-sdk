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
package examples;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import examples.SideEffects.Limits;
import examples.SideEffects.Refund;
import examples.SideEffects.Request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SideEffectsTest {

    @BeforeEach
    void reset() {
        Limits.autoApproveCents = 10_000;
        SideEffects.CODE_RUNS.set(0);
        SideEffects.IDS_MADE.set(0);
    }

    @AfterEach
    void restore() {
        Limits.autoApproveCents = 10_000;
    }

    /** The tasks a refund runs: a review over the limit, the payment, an audit for one in ten, the receipt. */
    private static List<String> expectedTasks(Refund refund, boolean reviewed) {
        List<String> tasks = new ArrayList<>();
        if (reviewed) {
            tasks.add("review_refund");
        }
        tasks.add("refund_payment");
        if (refund.audited()) {
            tasks.add("queue_audit");
        }
        tasks.add("send_refund_receipt");
        return tasks;
    }

    /** What the in-memory run lists: the values recorded first, by name, then the tasks. */
    private static List<String> expectedSteps(Refund refund, boolean reviewed) {
        List<String> steps = new ArrayList<>(List.of("refund_id", "auto_approve_limit", "random", "now"));
        steps.addAll(expectedTasks(refund, reviewed));
        return steps;
    }

    /** The refund id is the idempotency key: the payment and the receipt carry the one recorded. */
    @Test
    void aRefundOverTheLimitIsReviewedAndPaidWithItsRecordedId() {
        DurableTestEnvironment env = DurableTestEnvironment.inMemory()
                .workflows(SideEffects.class)
                .tasks(new SideEffects.Tasks());

        TestRun<Refund> run = env.start(SideEffects::refund, new Request("order-7", "ada", 25_000));
        Refund refund = run.result();

        assertTrue(refund.refundId().startsWith("RF-"), refund.refundId());
        assertEquals("PAY-" + refund.refundId(), refund.payment());
        assertEquals("receipt for " + refund.refundId() + " sent to ada", refund.receipt());
        assertTrue(refund.reviewed());
        assertNotNull(refund.issuedAt());
        assertEquals(expectedSteps(refund, true), run.ranTasks());
    }

    @Test
    void aRefundUnderTheLimitIsNotReviewed() {
        DurableTestEnvironment env = DurableTestEnvironment.inMemory()
                .workflows(SideEffects.class)
                .tasks(new SideEffects.Tasks());

        TestRun<Refund> run = env.start(SideEffects::refund, new Request("order-8", "bo", 2_500));
        Refund refund = run.result();

        assertFalse(refund.reviewed());
        assertEquals(expectedSteps(refund, false), run.ranTasks());
    }

    /** A reviewer who raises the limit while the refund waits: the refund keeps the one it started with. */
    public static class RaisingTasks extends SideEffects.Tasks {
        @Override
        @WorkerTask("review_refund")
        public boolean reviewRefund(String refundId, int amountCents) {
            Limits.autoApproveCents = 1_000_000;
            return true;
        }
    }

    /**
     * Through the real worker path, with no execution kept in memory: the code runs again from the
     * top for every task it waits on. The once lambda ran the first time only, and the limit read
     * with once is the one recorded, though it was raised while the refund ran: the code takes the
     * same arm on every run.
     */
    @Test
    void theCodeRunsAgainForEachTaskButTheRecordedValuesDoNot() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer()
                .setting("conductor.workflow.refund_order.parkTimeout", "0")
                .workflows(SideEffects.class)
                .tasks(new RaisingTasks())) {
            WorkflowHandle<Refund> handle =
                    server.conductor().start(SideEffects::refund, new Request("order-9", "cy", 25_000));
            Refund refund = handle.result(Duration.ofSeconds(30));

            assertTrue(refund.reviewed());
            assertEquals(1_000_000, Limits.autoApproveCents);
            assertEquals("PAY-" + refund.refundId(), refund.payment());
            assertEquals(handle.workflowId(), refund.workflowId());
            int tasks = expectedTasks(refund, true).size();
            assertTrue(SideEffects.CODE_RUNS.get() > tasks,
                    "the code ran " + SideEffects.CODE_RUNS.get() + " times for " + tasks + " tasks");
            assertEquals(1, SideEffects.IDS_MADE.get());
        }
    }
}
