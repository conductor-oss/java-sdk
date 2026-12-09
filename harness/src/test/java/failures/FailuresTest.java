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
package failures;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import failures.Failures.Order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What an unchecked exception thrown by workflow code does, as {@link FailuresServerTest} checks it
 * against a server: thrown by the workflow method it fails the workflow; thrown in an {@code async}
 * lane nothing waits for, it does not.
 */
class FailuresTest {

    /** The real tasks, recording each call, to show which ran. */
    static class RecordingTasks extends Failures.Tasks {
        final List<String> calls = new ArrayList<>();

        @Override
        public Order lookup(String orderId) {
            calls.add("lookup " + orderId);
            return super.lookup(orderId);
        }

        @Override
        public String ship(Order order) {
            calls.add("ship " + order.id());
            return super.ship(order);
        }

        @Override
        public String audit(String orderId) {
            calls.add("audit " + orderId);
            return super.audit(orderId);
        }
    }

    private final RecordingTasks tasks = new RecordingTasks();
    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(Failures.class).tasks(tasks);

    @Test
    void anOrderWithItemsIsLookedUpAndShipped() {
        TestRun<String> run = env.start(Failures::validate, "ord-1");

        assertEquals("shipped 3 of ord-1", run.result());
        assertEquals(List.of("failures_lookup", "failures_ship"), run.ranTasks());
        assertEquals(Map.of("orderId", "ord-1"), run.inputOf("failures_lookup"));
        assertEquals(Map.of("order", Map.of("id", "ord-1", "quantity", 3)), run.inputOf("failures_ship"));
    }

    @Test
    void anOrderWithNoItemsFailsTheWorkflowWithTheExceptionAsItsReason() {
        WorkflowFailedException failure =
                assertThrows(WorkflowFailedException.class, () -> env.start(Failures::validate, "ord-0").result());

        assertEquals("IllegalArgumentException: order ord-0 has no items", failure.getMessage());
        assertEquals(List.of("lookup ord-0"), tasks.calls); // the code threw before ship
    }

    @Test
    void aLaneNothingWaitsForDoesNotFailTheWorkflow() {
        TestRun<String> run = env.start(Failures::background, "ord-1");

        assertEquals("shipped 3 of ord-1", run.result());
        assertEquals(List.of("audit ord-1", "lookup ord-1", "ship ord-1"), tasks.calls);
        assertEquals(
                List.of("failures_audit", "fork", "fork_join", "failures_lookup", "failures_ship"), run.ranTasks());
    }

    @Test
    void aLaneNothingWaitsForDoesNotFailTheWorkflowEvenWhenTheOrderHasNoItems() {
        // background ships without validating: an order with no items ships 0
        assertEquals("shipped 0 of ord-0", env.start(Failures::background, "ord-0").result());
    }
}
