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
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.now;
import static org.conductoross.conductor.sdk.Conductor.once;
import static org.conductoross.conductor.sdk.Conductor.random;
import static org.conductoross.conductor.sdk.Conductor.workflowId;

/**
 * Side effects, and values recorded once: where code that does something, or reads something that
 * changes, goes in a workflow.
 *
 * <p>Workflow code runs again from the top whenever its execution is not in memory: after a worker
 * restarts, on another worker, on a retry or a rerun. The results of the tasks it already ran are
 * given back to it, so it takes the same path. Two kinds of code would break that:
 *
 * <ul>
 *   <li><b>A value that can differ from one run to the next</b> (a new id, the time, a random draw, a
 *       setting someone may change): read it through {@code once}, {@code now()} or {@code random()}.
 *       The first run records it; every run after gets the recorded value back, and the lambda given
 *       to {@code once} does not run again.
 *   <li><b>Something done to the world</b> (a payment, an email, a row written): make it a task. A task
 *       runs at least once, is retried when it fails and shows in the execution. Done from plain
 *       workflow code, it would happen again on every run of the code.
 * </ul>
 *
 * <pre>
 *   once(name, () -> ...)   runs the lambda here, once; its value is recorded on the execution
 *   now()                   the time, recorded              (not Instant.now())
 *   random()                a number in [0, 1), recorded    (not Math.random())
 *   workflowId()            this execution's id
 * </pre>
 *
 * <p>A refund, below. Its id is the idempotency key the payment provider deduplicates on: made with
 * {@code once}, it is the same on every run and every retry of the payment, so the customer is never
 * refunded twice. The auto-approve limit is a setting read with {@code once}: a refund keeps the limit
 * it started with even if an operator changes it while the refund runs. One refund in ten is
 * audited, drawn with {@code random()}. The receipt email is a task.
 *
 * <p>{@code main} keeps no execution in memory between continuations ({@code parkTimeout} zero), so
 * the code runs again for each one, and prints how many times the workflow method ran against how
 * many times the {@code once} lambda did.
 *
 * <pre>
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:sideEffects
 * </pre>
 */
public class SideEffects {

    public record Request(String orderId, String customer, int amountCents) {}

    public record Refund(String refundId, String payment, boolean reviewed, boolean audited, Instant issuedAt,
            String receipt, String workflowId) {}

    /** A setting read from outside the workflow: an operator may change it at any time. */
    public static final class Limits {
        public static volatile int autoApproveCents = 10_000;

        private Limits() {}
    }

    /** How often the workflow method ran, and how often its {@code once} lambda did: for the demo only. */
    public static final AtomicInteger CODE_RUNS = new AtomicInteger();
    public static final AtomicInteger IDS_MADE = new AtomicInteger();

    public static class Tasks {

        /** The provider refunds a key once: a retry with the same key is not a second refund. */
        @WorkerTask("refund_payment")
        public String refundPayment(String orderId, int amountCents, String idempotencyKey) {
            return "PAY-" + idempotencyKey;
        }

        @WorkerTask("review_refund")
        public boolean reviewRefund(String refundId, int amountCents) {
            return true;
        }

        @WorkerTask("queue_audit")
        public String queueAudit(String refundId) {
            return "audit queued for " + refundId;
        }

        @WorkerTask("send_refund_receipt")
        public String sendReceipt(String customer, String refundId) {
            return "receipt for " + refundId + " sent to " + customer;
        }
    }

    private final Tasks tasks;

    public SideEffects(Tasks tasks) {
        this.tasks = tasks;
    }

    @Workflow(name = "refund_order")
    public Refund refund(Request request) {
        // counted here only to show how often plain code runs; a real side effect never goes here
        CODE_RUNS.incrementAndGet();

        // values that differ between runs, recorded the first time
        String refundId = once("refund_id", () -> {
            IDS_MADE.incrementAndGet();
            return "RF-" + UUID.randomUUID();
        });
        int limit = once("auto_approve_limit", () -> Limits.autoApproveCents);
        boolean audited = random() < 0.1;
        Instant issuedAt = now();

        // a refund over the limit is reviewed by a person first: the same decision on every run,
        // since the limit is the one recorded
        boolean reviewed = false;
        if (request.amountCents() > limit) {
            reviewed = tasks.reviewRefund(refundId, request.amountCents());
        }

        // things done to the world: tasks, each run once
        String payment = tasks.refundPayment(request.orderId(), request.amountCents(), refundId);
        if (audited) {
            tasks.queueAudit(refundId);
        }
        String receipt = tasks.sendReceipt(request.customer(), refundId);
        return new Refund(refundId, payment, reviewed, audited, issuedAt, receipt, workflowId());
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            // keep no execution in memory: the code runs again from the top for every continuation
            conductor.workflows(SideEffects.class).tasks(new Tasks()).parkTimeout(Duration.ZERO).start();
            WorkflowHandle<Refund> run = conductor.start(SideEffects::refund, new Request("order-7", "ada", 25_000));
            Refund refund = run.result(Duration.ofSeconds(30));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + refund);
            System.out.println("the workflow method ran " + CODE_RUNS.get() + " times; the once lambda that makes the"
                    + " refund id ran " + IDS_MADE.get() + " time, and every run got " + refund.refundId());
        }
        client.shutdown();
    }
}
