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
 * Invoice matching: a compiled workflow, with the Java the server cannot run moved into a task.
 *
 * <p>An email says what to pay: a regular expression finds the invoice number and the amount, and
 * {@code Integer.parseInt} reads it. A compiled workflow has neither (the server runs it, and the
 * server has no Java), so that code is a task, {@code read_invoice}: it returns the invoice, and
 * whether it found one. The workflow itself is what is left, and all of it is in the compiled
 * language: calls to tasks, a decision on a boolean, a comparison of two ints, text built from values.
 *
 * <p>Had the regular expression stayed in the workflow method, the host would have refused to start,
 * naming the line and what to do instead. See {@code docs/compiled-workflows.md}.
 */
public class InvoiceMatching {

    private static final Pattern INVOICE = Pattern.compile("invoice (INV-\\d+) for \\$(\\d+)\\.(\\d{2})", Pattern.CASE_INSENSITIVE);

    public record PurchaseOrder(String number, int cents) {}

    /** What an email asks to be paid, if it asks: {@code found} is false for an email with no invoice. */
    public record Invoice(boolean found, String number, int cents) {}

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

        /** The invoice an email names: the regular expression and the parsing are Java, so they are here. */
        @WorkerTask("read_invoice")
        public Invoice readInvoice(String email) {
            Matcher m = INVOICE.matcher(email);
            if (!m.find()) {
                return new Invoice(false, "", 0);
            }
            return new Invoice(true, m.group(1), Integer.parseInt(m.group(2)) * 100 + Integer.parseInt(m.group(3)));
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
        Invoice invoice = tasks.readInvoice(email);
        if (!invoice.found()) {
            return tasks.flag(messageId, "no invoice in the email");
        }
        PurchaseOrder order = tasks.purchaseOrder(invoice.number());
        if (order.cents() != invoice.cents()) {
            return tasks.flag(messageId,
                    invoice.number() + " asks " + invoice.cents() + " cents, " + order.number() + " says " + order.cents());
        }
        return tasks.pay(invoice.number(), invoice.cents());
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
