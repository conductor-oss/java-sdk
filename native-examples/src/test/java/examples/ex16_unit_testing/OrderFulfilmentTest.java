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
package examples.ex16_unit_testing;

import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import examples.ex16_unit_testing.OrderFulfilment.Order;
import examples.ex16_unit_testing.OrderFulfilment.Shipment;
import examples.ex16_unit_testing.OrderFulfilment.Tasks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Unit tests of a workflow whose workers are all in this process, with no server: each test runs
 * in memory, then again through the real worker path against a server inside the test.
 */
class OrderFulfilmentTest {

    /** Each test, in memory and through the real path. */
    private static Stream<DynamicTest> onBothEngines(Consumer<Supplier<DurableTestEnvironment>> test) {
        return Stream.of(
                DynamicTest.dynamicTest("in memory", () -> test.accept(DurableTestEnvironment::inMemory)),
                DynamicTest.dynamicTest("real path", () -> test.accept(DurableTestEnvironment::inMemoryServer)));
    }

    @TestFactory
    Stream<DynamicTest> anExpressOrderShipsExpressAndTheCustomerHearsADayLater() {
        return onBothEngines(this::anExpressOrderShipsExpressAndTheCustomerHearsADayLater);
    }

    @TestFactory
    Stream<DynamicTest> anOrderBeyondTheStockFailsAndChargesNothing() {
        return onBothEngines(this::anOrderBeyondTheStockFailsAndChargesNothing);
    }

    @TestFactory
    Stream<DynamicTest> aWorkerThatFailsOnceIsRetriedAndTheOrderShips() {
        return onBothEngines(this::aWorkerThatFailsOnceIsRetriedAndTheOrderShips);
    }

    void anExpressOrderShipsExpressAndTheCustomerHearsADayLater(Supplier<DurableTestEnvironment> engine) {
        try (DurableTestEnvironment env = engine.get()) {
            env.workflows(OrderFulfilment.class).tasks(new Tasks());

            TestRun<Shipment> run = env.start(OrderFulfilment::fulfil, new Order("o-1", "mug", 2, true));

            // the workflow sleeps a day: the timer is skipped, not waited for
            assertEquals(new Shipment("o-1", "express", "EXPRESS-o-1", 50), run.result());
            assertTrue(run.ran("ff_notify"));
            // what each worker was sent
            assertEquals(Map.of("orderId", "o-1", "amount", 50), run.inputOf("ff_charge"));
            assertEquals(Map.of("orderId", "o-1", "tracking", "EXPRESS-o-1"), run.inputOf("ff_notify"));
        }
    }

    void anOrderBeyondTheStockFailsAndChargesNothing(Supplier<DurableTestEnvironment> engine) {
        try (DurableTestEnvironment env = engine.get()) {
            env.workflows(OrderFulfilment.class).tasks(new Tasks());

            TestRun<Shipment> run = env.start(OrderFulfilment::fulfil, new Order("o-2", "mug", 12, false));

            WorkflowFailedException failed = assertThrows(WorkflowFailedException.class, run::result);
            assertEquals("out of stock: only 10 of mug in stock", failed.getMessage());
            assertFalse(run.ran("ff_charge"));
        }
    }

    void aWorkerThatFailsOnceIsRetriedAndTheOrderShips(Supplier<DurableTestEnvironment> engine) {
        // a Mockito spy of the real workers: the carrier is busy the first time only
        Tasks tasks = spy(new Tasks());
        doThrow(new IllegalStateException("carrier busy")).doCallRealMethod().when(tasks).ship(anyString(), anyString());
        try (DurableTestEnvironment env = engine.get()) {
            env.workflows(OrderFulfilment.class).tasks(tasks);

            Shipment shipment = env.start(OrderFulfilment::fulfil, new Order("o-3", "mug", 1, false)).result();

            assertEquals(new Shipment("o-3", "ground", "GROUND-o-3", 25), shipment);
            verify(tasks, times(2)).ship("o-3", "ground"); // the failed attempt and the retry
        }
    }
}
