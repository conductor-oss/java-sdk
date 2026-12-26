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

import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Workers that run elsewhere: a checkout that calls three kinds of worker.
 * <ul>
 *   <li>{@code reserve} and {@code release}: this service's own tasks, methods of this class,
 *       hosted here.
 *   <li>{@link PaymentService}: the payments team's workers, in another service and maybe another
 *       language. Only their contract is here, as a Java interface: the workflow calls it like any
 *       task class, and no implementation of it is in this process.
 *   <li>{@code fraud_score}: the risk team's worker, called by name with {@code Conductor.task},
 *       with no Java type at all.
 * </ul>
 * In production each runs wherever its team hosts it; the server routes each task to whoever polls
 * its name.
 *
 * <p>The tests, in {@code src/test/java/examples/CheckoutTest.java}, mock the
 * remote workers with Mockito ({@code mock(PaymentService.class)}) and stub the by-name worker with
 * {@code env.task("fraud_score")}. They check what the workflow does with each answer, including
 * failures, and what it sent each worker.
 *
 * <pre>
 *   ./gradlew :native-examples:test --tests 'examples.*'
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:checkout
 * </pre>
 * Against a server, the run waits until a payments worker and a {@code fraud_score} worker poll.
 */
public class Checkout {

    public record Cart(String customer, List<String> items, int total) {}

    public record Receipt(String status, String paymentId, String reason) {}

    public record Authorization(String id, boolean approved, String reason) {}

    public record FraudScore(double score) {}

    /** The payments team's workers: their contract only; they run in their own service. */
    public interface PaymentService {

        @WorkerTask("payment_authorize")
        Authorization authorize(@InputParam("customer") String customer, @InputParam("amount") int amount);

        @WorkerTask("payment_capture")
        String capture(@InputParam("authorization") String authorization);
    }

    private final PaymentService payments;

    /** Conductor supplies the payment service: each call schedules the task for the payments team's workers. */
    public Checkout(PaymentService payments) {
        this.payments = payments;
    }

    // this service's own tasks: the workflow calls them directly
    @WorkerTask("reserve_cart")
    public String reserve(String customer, List<String> items) {
        return "res-" + customer + "-" + items.size();
    }

    @WorkerTask("release_cart")
    public String release(String reservation) {
        return "released " + reservation;
    }

    @Workflow(name = "cart_checkout", version = 1)
    public Receipt checkout(Cart order) {
        String reservation = reserve(order.customer(), order.items());
        // the risk team's worker, by name
        FraudScore risk = Conductor.task("fraud_score")
                .input("customer", order.customer())
                .input("total", order.total())
                .as(FraudScore.class);
        if (risk.score() > 0.8) {
            release(reservation);
            return new Receipt("REJECTED", null, "fraud score " + risk.score());
        }
        Authorization auth;
        try {
            auth = payments.authorize(order.customer(), order.total());
        } catch (TaskFailure e) { // the payment service failed: retried by the server first, then this
            release(reservation);
            return new Receipt("FAILED", null, e.getReason());
        }
        if (!auth.approved()) {
            release(reservation);
            return new Receipt("DECLINED", null, auth.reason());
        }
        return new Receipt("PAID", payments.capture(auth.id()), null);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            // only this service's own workers are hosted here
            conductor.host().workflows(Checkout.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            Checkout checkout = conductor.proxy(Checkout.class);
            WorkflowHandle<Receipt> run =
                    conductor.start(() -> checkout.checkout(new Cart("ana", List.of("mug", "tea"), 30)));
            System.out.println("execution: " + run.workflowId()
                    + " (it waits for the payment_authorize and fraud_score workers to poll)");
        } finally {
            client.shutdown();
        }
    }
}
