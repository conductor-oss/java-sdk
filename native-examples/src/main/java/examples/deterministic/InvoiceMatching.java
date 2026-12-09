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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Invoice matching: a deterministic workflow with Java the server cannot run.
 *
 * <p>An email says what to pay: a regular expression finds the invoice number and the amount, and
 * {@code Integer.parseInt} reads it. The server has neither, so where the workflow needs them, a
 * <b>glue</b> task runs this Java on a host: the method from the top, every task it already ran
 * answered from the execution (none runs again), up to the next task, whose input it hands over. A
 * SWITCH on where it stopped takes the arm: pay, or flag the email. Everything else is the graph the
 * server runs on its own.
 *
 * <p>Glue is exact, since it is the Java itself, and it is the price: a host with this code must be
 * up for the run to go on, and the code before each glue point runs again there. Compile a workflow
 * and the host logs each place a glue task decides (the regex, the comparison with the order).
 */
public class InvoiceMatching {

    private static final Pattern INVOICE = Pattern.compile("invoice (INV-\\d+) for \\$(\\d+)\\.(\\d{2})", Pattern.CASE_INSENSITIVE);

    public record PurchaseOrder(String number, int cents) {}

    public static class Tasks {
        /** A mailbox stand-in. */
        @WorkerTask("fetch_email")
        public String fetchEmail(String messageId) {
            return switch (messageId) {
                case "m1" -> "Hello, please pay invoice INV-1001 for $450.00 by Friday.";
                case "m2" -> "Reminder: Invoice INV-1002 for $99.50 is due.";
                default -> "Thanks for the quick delivery!";
            };
        }

        @WorkerTask("find_purchase_order")
        public PurchaseOrder purchaseOrder(String invoice) {
            return new PurchaseOrder("PO-" + invoice.substring(4), invoice.equals("INV-1001") ? 45_000 : 12_000);
        }

        @WorkerTask("pay_invoice")
        public String pay(String invoice, int cents) {
            return "paid " + invoice + ": " + cents + " cents";
        }

        @WorkerTask("flag_invoice")
        public String flag(String messageId, String why) {
            return "flagged " + messageId + ": " + why;
        }
    }

    private final Tasks tasks;

    public InvoiceMatching(Tasks tasks) {
        this.tasks = tasks;
    }

    @Workflow(name = "invoice_matching", version = 1, compiled = true)
    public String match(String messageId) {
        String email = tasks.fetchEmail(messageId);
        Matcher m = INVOICE.matcher(email);
        if (!m.find()) {
            return tasks.flag(messageId, "no invoice in the email");
        }
        String invoice = m.group(1);
        int cents = Integer.parseInt(m.group(2)) * 100 + Integer.parseInt(m.group(3));
        PurchaseOrder order = tasks.purchaseOrder(invoice);
        if (order.cents() != cents) {
            return tasks.flag(messageId, invoice + " asks " + cents + " cents, " + order.number() + " says " + order.cents());
        }
        return tasks.pay(invoice, cents);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(InvoiceMatching.class).tasks(new Tasks()).start();
            for (String messageId : List.of("m1", "m2", "m3")) {
                WorkflowHandle<String> run = conductor.start(InvoiceMatching::match, messageId);
                System.out.println(messageId + ": " + run.result(Duration.ofSeconds(30)) + "  (" + run.workflowId() + ")");
            }
        }
        client.shutdown();
    }
}
