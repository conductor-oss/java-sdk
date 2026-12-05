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

import java.time.Duration;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.sleep;

/**
 * 16 Unit testing, every worker in this process: an order is reserved, charged and shipped, and the
 * customer hears about it a day later.
 *
 * <p>The tests are in {@code src/test/java/examples/ex16_unit_testing/OrderFulfilmentTest.java}.
 * They need no server and run each test twice:
 * <ul>
 *   <li>{@code DurableTestEnvironment.inMemory()}: the workflow code runs in the test, and each task
 *       call runs the method on the {@link Tasks} object given to it. Milliseconds.
 *   <li>{@code DurableTestEnvironment.inMemoryServer()}: the real path. A Conductor server runs
 *       inside the test, the workflow and tasks are hosted by real workers that poll it, and each
 *       step goes through it as it would in production: tasks queued and polled, the code
 *       continued or replayed, failed tasks retried. Tens of milliseconds.
 * </ul>
 * In both, the day's {@code sleep} takes no time: timers are skipped.
 *
 * <pre>
 *   ./gradlew :native-examples:test --tests 'examples.ex16_unit_testing.*'
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:ex16_unit_testing
 * </pre>
 */
public class OrderFulfilment {

    public record Order(String id, String sku, int quantity, boolean express) {}

    public record Shipment(String orderId, String carrier, String tracking, int charged) {}

    /** The workers: plain methods, hosted in this process. */
    public static class Tasks {

        /** Reserves the stock and returns the price, 25 a unit; there are 10 of each. */
        @WorkerTask("ff_reserve")
        public int reserve(String sku, int quantity) {
            if (quantity > 10) {
                throw new NonRetryableException("only 10 of " + sku + " in stock");
            }
            return quantity * 25;
        }

        @WorkerTask("ff_charge")
        public String charge(String orderId, int amount) {
            return "pay-" + orderId;
        }

        @WorkerTask("ff_ship")
        public String ship(String orderId, String carrier) {
            return carrier.toUpperCase() + "-" + orderId;
        }

        @WorkerTask("ff_notify")
        public String notifyCustomer(String orderId, String tracking) {
            return "told " + orderId + " about " + tracking;
        }
    }

    private final Tasks tasks;

    public OrderFulfilment(Tasks tasks) {
        this.tasks = tasks;
    }

    @Workflow(name = "ex16_fulfil", version = 1)
    public Shipment fulfil(Order order) {
        int amount;
        try {
            amount = tasks.reserve(order.sku(), order.quantity());
        } catch (TaskFailure e) {
            throw new WorkflowFailedException("out of stock: " + e.getReason());
        }
        tasks.charge(order.id(), amount);
        String carrier = order.express() ? "express" : "ground";
        String tracking = tasks.ship(order.id(), carrier);
        sleep(Duration.ofDays(1)); // a durable timer: no worker waits for it
        tasks.notifyCustomer(order.id(), tracking);
        return new Shipment(order.id(), carrier, tracking, amount);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(OrderFulfilment.class).tasks(new Tasks()).start();
            WorkflowHandle<Shipment> run = conductor.start(OrderFulfilment::fulfil, new Order("o-1", "mug", 2, true));
            System.out.println("execution: " + run.workflowId() + " (it sleeps a day before it ends)");
        }
    }
}
