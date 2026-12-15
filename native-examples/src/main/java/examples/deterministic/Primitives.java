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
package examples.deterministic;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.forEach;
import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.startWorkflow;
import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.conductoross.conductor.sdk.Conductor.task;

/**
 * Every Conductor primitive, one compiled workflow each.
 *
 * <p>Each method below is a compiled workflow ({@code compiled = true}) a few lines long, and each
 * shows the Java for one Conductor task:
 *
 * <pre>
 *   the Java you write                          the Conductor task it becomes     workflow
 *   tasks.chargeCard(..)                        SIMPLE, run by your worker        workerTask
 *   task("ship_by_" + mode)                     DYNAMIC, a task named as it runs  dynamicTask
 *   http("ref").get(url).as(Type.class)         HTTP                              httpTask
 *   if / else                                   SWITCH                            ifElse
 *   switchOn(value).when(..).otherwise(..)      SWITCH, one case per value        switchCases
 *   async(..) and join(..)                      FORK_JOIN and JOIN                forkJoin
 *   fanOut(items, item -> a task)               FORK_JOIN_DYNAMIC and JOIN        dynamicFork
 *   forEach(items, tasks::aTask)                DO_WHILE                          loop
 *   child(Workflow::method, input)              SUB_WORKFLOW                      subWorkflow
 *   startWorkflow(Workflow::method, input)      START_WORKFLOW                    subWorkflow
 *   sleep(duration)                             WAIT                              waitStep
 *   return in a branch, throw                   TERMINATE                         terminate
 *   text and arithmetic                         INLINE                            (in most of them)
 * </pre>
 *
 * The server runs these tasks on its own: the workflow's Java is read once, when it is registered,
 * and no worker runs it after that. Only the {@code Tasks} below run in your process.
 *
 * <pre>
 *   python3 native-examples/stubs/ai_stub.py 8765 &amp;        (the web API that httpTask calls)
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:primitives
 * </pre>
 */
public class Primitives {

    public record Order(String id, String customer, String country, List<String> skus, int totalCents, boolean express) {}

    /** The parts of the web API's answers that httpTask reads; other fields are ignored. */
    public record RemoteOrder(String id, String customer, String status) {}

    public record Shipment(String shipmentId, String carrier) {}

    public record Paid(String payment, int fraudScore) {}

    public static class Tasks {

        @WorkerTask("charge_card")
        public String chargeCard(String customer, int cents) {
            return "PAY-" + customer + "-" + cents;
        }

        @WorkerTask("send_email")
        public String sendEmail(String customer, String message) {
            return "to " + customer + ": " + message;
        }

        @WorkerTask("fraud_score")
        public int fraudScore(String customer) {
            return customer.length() * 7;
        }

        @WorkerTask("book_courier")
        public String bookCourier(String carrier, String orderId) {
            return carrier + ":" + orderId;
        }

        @WorkerTask("review_order")
        public String reviewOrder(String orderId) {
            return "REVIEW-" + orderId;
        }

        @WorkerTask("reserve_stock")
        public String reserveStock(String orderId, String sku) {
            return sku + " reserved for " + orderId;
        }

        @WorkerTask("pack_item")
        public String packItem(String sku) {
            return "packed " + sku;
        }

        @WorkerTask("ship_by_air")
        public String shipByAir(String orderId) {
            return orderId + " flies tonight";
        }

        @WorkerTask("ship_by_road")
        public String shipByRoad(String orderId) {
            return orderId + " leaves by truck";
        }
    }

    private final Tasks tasks;

    public Primitives(Tasks tasks) {
        this.tasks = tasks;
    }

    /** SIMPLE: a call to a task is a task your worker runs; its result is read by the next one. */
    @Workflow(name = "primitive_worker_task", compiled = true)
    public String workerTask(Order order) {
        String payment = tasks.chargeCard(order.customer(), order.totalCents());
        return tasks.sendEmail(order.customer(), "paid, thank you: " + payment);
    }

    /** DYNAMIC: the task to run is named by a value, here made from the order when the workflow runs. */
    @Workflow(name = "primitive_dynamic_task", compiled = true)
    public String dynamicTask(Order order) {
        String mode = order.express() ? "air" : "road";
        return task("ship_by_" + mode).input("orderId", order.id()).as(String.class);
    }

    /** HTTP: the server calls the web API and decodes the answer; no worker is involved. */
    @Workflow(name = "primitive_http", compiled = true)
    public String httpTask(String apiUrl, String orderId) {
        RemoteOrder order = http("get_order").get(apiUrl + "/orders/" + orderId)
                .retries(2, Duration.ofSeconds(1))
                .as(RemoteOrder.class);
        Shipment shipment = http("create_shipment").post(apiUrl + "/shipments")
                .body(Map.of("orderId", order.id(), "status", order.status()))
                .as(Shipment.class);
        return order.customer() + "'s order " + order.id() + " ships as " + shipment.shipmentId() + " with " + shipment.carrier();
    }

    /** SWITCH: an if is a decision the server makes; each side holds the tasks written in it. */
    @Workflow(name = "primitive_if_else", compiled = true)
    public String ifElse(Order order) {
        String carrier;
        if (order.express()) {
            carrier = "air";
        } else if (order.country().equals("PT")) {
            carrier = "road";
        } else {
            carrier = "sea";
        }
        if (order.totalCents() > 50_000) {
            String review = tasks.reviewOrder(order.id());
            return "held for " + review;
        }
        return tasks.bookCourier(carrier, order.id());
    }

    /** SWITCH: switchOn is one SWITCH with a case per value, named in the definition. */
    @Workflow(name = "primitive_switch", compiled = true)
    public String switchCases(Order order) {
        return switchOn("by_country", order.country())
                .when("PT", () -> tasks.bookCourier("road", order.id()))
                .when("US", () -> tasks.bookCourier("air", order.id()))
                .otherwise(() -> tasks.bookCourier("sea", order.id()))
                .get();
    }

    /** FORK_JOIN and JOIN: each async is a branch, the branches run at once, and join waits for them. */
    @Workflow(name = "primitive_fork_join", compiled = true)
    public Paid forkJoin(Order order) {
        Future<String> payment = async(() -> tasks.chargeCard(order.customer(), order.totalCents()));
        Future<Integer> fraud = async(() -> tasks.fraudScore(order.customer()));
        join(payment, fraud);
        return new Paid(payment.resultNow(), fraud.resultNow());
    }

    /** FORK_JOIN_DYNAMIC: one task per item, all at once, however many items the order has. */
    @Workflow(name = "primitive_dynamic_fork", compiled = true)
    public List<String> dynamicFork(Order order) {
        return fanOut("reserve_each", order.skus(), sku -> tasks.reserveStock(order.id(), sku));
    }

    /** DO_WHILE: one task per item, one after another, in the order of the list. */
    @Workflow(name = "primitive_loop", compiled = true)
    public List<String> loop(Order order) {
        return forEach("pack_each", order.skus(), tasks::packItem);
    }

    /** SUB_WORKFLOW: child runs another workflow and waits for it. START_WORKFLOW: startWorkflow does not wait. */
    @Workflow(name = "primitive_sub_workflow", compiled = true)
    public String subWorkflow(Order order) {
        Paid paid = child(Primitives::forkJoin, order);
        startWorkflow(Primitives::waitStep, order);
        return order.id() + " paid as " + paid.payment() + ", fraud score " + paid.fraudScore();
    }

    /** WAIT: the server holds the execution for the duration; nothing runs meanwhile. */
    @Workflow(name = "primitive_wait", compiled = true)
    public String waitStep(Order order) {
        tasks.sendEmail(order.customer(), "your order is on its way");
        sleep(Duration.ofSeconds(2)); // days, in a real workflow
        return tasks.sendEmail(order.customer(), "how was your order?");
    }

    /** TERMINATE: a return in a branch completes the workflow there, and a throw fails it with the message. */
    @Workflow(name = "primitive_terminate", compiled = true)
    public String terminate(Order order) {
        if (order.skus().isEmpty()) {
            throw new IllegalArgumentException("order " + order.id() + " has no items");
        }
        if (order.totalCents() == 0) {
            return "nothing to charge";
        }
        return tasks.chargeCard(order.customer(), order.totalCents());
    }

    public static void main(String[] args) throws InterruptedException {
        ConductorClient client = ConductorClient.fromEnvironment();
        String apiUrl = System.getenv().getOrDefault("STUB_URL", "http://localhost:8765");
        Duration wait = Duration.ofSeconds(60);
        Order order = new Order("o-1", "ana", "PT", List.of("mug", "tea", "pot"), 4_250, false);
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(Primitives.class).tasks(new Tasks()).start();

            System.out.println("SIMPLE             " + conductor.start(Primitives::workerTask, order).result(wait));
            System.out.println("DYNAMIC            " + conductor.start(Primitives::dynamicTask, order).result(wait));
            System.out.println("HTTP               " + conductor.start(Primitives::httpTask, apiUrl, "1042").result(wait));
            System.out.println("SWITCH (if)        " + conductor.start(Primitives::ifElse, order).result(wait));
            System.out.println("SWITCH (switchOn)  " + conductor.start(Primitives::switchCases, order).result(wait));
            System.out.println("FORK_JOIN          " + conductor.start(Primitives::forkJoin, order).result(wait));
            System.out.println("FORK_JOIN_DYNAMIC  " + conductor.start(Primitives::dynamicFork, order).result(wait));
            System.out.println("DO_WHILE           " + conductor.start(Primitives::loop, order).result(wait));
            System.out.println("SUB_WORKFLOW       " + conductor.start(Primitives::subWorkflow, order).result(wait));
            System.out.println("WAIT               " + conductor.start(Primitives::waitStep, order).result(wait));
            System.out.println("TERMINATE          " + conductor.start(Primitives::terminate, order).result(wait));
            try {
                conductor.start(Primitives::terminate, new Order("o-2", "bo", "US", List.of(), 100, true)).result(wait);
            } catch (WorkflowFailedException e) {
                System.out.println("TERMINATE (throw)  " + e.getMessage());
            }
            // subWorkflow started a workflow it did not wait for: keep the workers up while it runs
            Thread.sleep(4_000);
        }
        client.shutdown();
    }
}
