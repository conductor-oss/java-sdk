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

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.conductoross.conductor.sdk.*;

import com.netflix.conductor.client.http.ConductorClient;

import static org.conductoross.conductor.sdk.Conductor.*;

public class InvoiceProcessing {


    private final static String STUB_URL = System.getenv().getOrDefault("STUB_URL", "http://localhost:8765");

    private final static String SYSTEM_PROMPT = """
            You extract data from supplier invoices for accounts payable.
            Read the invoice and answer with its fields:
            - supplier: the supplier's name, as printed
            - invoiceNumber and poNumber, as printed
            - currency
            - lineItems: one entry per line, with description, quantity, unitPrice and amount
            - total: the invoice total, as printed
            Use the numbers exactly as they appear on the invoice. Do not calculate or correct them.
            If a field cannot be read, leave it empty instead of guessing.
            """;

    private final static String EXTRACT_PROMPT = "Extract the fields of this invoice: %s";

    private final static String RETRY_PROMPT = """
            Extract the fields of this invoice: %s
            Your previous answer had an error: the line items add up to %s, but the total is %s.
            Read the line items and the total again, carefully.
            """;

    private final LlmCall SYSTEM_LLM_CALL = llm("extract_invoice")
            .model("litellm/invoice-extractor")
            .system(SYSTEM_PROMPT);

    private final record LineItem(String description, long quantity, BigDecimal unitPrice, BigDecimal amount) {
    }

    private final record Invoice(String supplier, String invoiceNumber, String poNumber, String currency,
                                 List<LineItem> lineItems, BigDecimal total) {
    }

    private final record PurchaseOrder(String poNumber, String supplier, BigDecimal amount, String currency,
                                       String status) {
    }

    private final record Payment(String paymentId, String invoiceNumber, String supplier, BigDecimal amount,
                                 String status) {
    }

    private final record Review(boolean approved, String note) {
    }

    private final record ManualFix(boolean resolved, String note) {
    }

    private BigDecimal sumLineItems(List<LineItem> lineItems) {
        return lineItems.stream()
                .map(lineItem -> lineItem.amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private boolean validateInvoice(final Invoice invoice) {
        return sumLineItems(invoice.lineItems).compareTo(invoice.total) == 0;
    }

    private boolean matchesPurchaseOrder(final Invoice invoice, final PurchaseOrder po) {
        return invoice.supplier().equals(po.supplier())
                && invoice.total().compareTo(po.amount()) == 0;
    }

    @Workflow(name = "process_invoice")
    public String process(final String invoiceUrl) {
        Invoice extractedInvoice = null;
        boolean hasValidationFailedBefore = false;
        boolean validationResult = false;
        for (int i = 0; i < 3; i++) {
            if (!hasValidationFailedBefore) {
                extractedInvoice = SYSTEM_LLM_CALL
                        .prompt(String.format(EXTRACT_PROMPT, invoiceUrl))
                        .as(Invoice.class);
            } else {
                extractedInvoice = SYSTEM_LLM_CALL
                        .prompt(String.format(RETRY_PROMPT, invoiceUrl, sumLineItems(extractedInvoice.lineItems), extractedInvoice.total))
                        .as(Invoice.class);
            }
            validationResult = validateInvoice(extractedInvoice);
            if (validationResult) {
                System.out.println("Validation succeeded for " + invoiceUrl + " on trial #" + (i + 1));
                break;
            } else {
                System.out.println("Validation failed for " + invoiceUrl + " on trial #" + (i + 1));
                hasValidationFailedBefore = true;
            }
        }

        final Invoice invoice = extractedInvoice;

        if (!validationResult) {
            final Optional<ManualFix> fix = human("manual_fix")
                    .title("Invoice " + invoiceUrl + " could not be read: line items add up to "
                            + sumLineItems(invoice.lineItems) + ", total is " + invoice.total)
                    .assignee("data-entry")
                    .input(Map.of(
                            "invoiceUrl", invoiceUrl,
                            "lineItemsTotal", sumLineItems(invoice.lineItems),
                            "total", invoice.total))
                    .await(ManualFix.class, Duration.ofDays(2));
            final String fixOutcome = fix.map(f -> f.resolved() ? "resolved" : "rejected").orElse("no_answer");
            return switchOn("manual_fix_decision", fixOutcome)
                    .when("resolved", () -> "MANUAL_FIX: " + fix.get().note())
                    .when("rejected", () -> "REJECTED: " + fix.get().note())
                    .when("no_answer", () -> "NO_ANSWER")
                    .get();
        }

        final PurchaseOrder po = http("get_po")
                .get(STUB_URL + "/erp/po/" + invoice.poNumber())
                .retries(2, Duration.ofSeconds(5))
                .as(PurchaseOrder.class);

        if (matchesPurchaseOrder(invoice, po)) {
            return pay(invoice);
        }

        final Optional<Review> review = human("ap_review")
                .title("Invoice " + invoice.invoiceNumber() + " is " + invoice.total()
                        + " but purchase order " + po.poNumber() + " is " + po.amount())
                .assignee("accounts-payable")
                .input(Map.of(
                        "invoiceNumber", invoice.invoiceNumber(),
                        "supplier", invoice.supplier(),
                        "invoiceTotal", invoice.total(),
                        "poAmount", po.amount()))
                .await(Review.class, Duration.ofDays(2));
        final String reviewOutcome = review.map(r -> r.approved() ? "approved" : "rejected").orElse("no_answer");
        return switchOn("ap_decision", reviewOutcome)
                .when("approved", () -> pay(invoice))
                .when("rejected", () -> "REJECTED: " + review.get().note())
                .when("no_answer", () -> "NO_ANSWER")
                .get();
    }

    private String pay(final Invoice invoice) {
        final Payment payment = http("pay")
                .header("Idempotency-Key", invoice.supplier() + "-" + invoice.invoiceNumber())
                .post(STUB_URL + "/erp/payments")
                .body(Map.of(
                        "invoiceNumber", invoice.invoiceNumber(),
                        "supplier", invoice.supplier(),
                        "amount", invoice.total()))
                .retries(5, Duration.ofSeconds(5))
                .as(Payment.class);
        return "PAID: " + payment.paymentId();
    }

    public static void main(String[] args) {
        final ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host()
                    .workflows(InvoiceProcessing.class)
                    .startHosting();
            final InvoiceProcessing invoiceProcessing = conductor.proxy(InvoiceProcessing.class);

            final String validInvoiceUrl = "https://invoices.example.com/good.pdf";
            final WorkflowHandle<String> validRun = conductor.start(() -> invoiceProcessing.process(validInvoiceUrl));
            System.out.println("good:     " + validRun.workflowId());
            System.out.println("result:   " + validRun.result(Duration.ofSeconds(60L)));

            final String smudgedInvoiceUrl = "https://invoices.example.com/smudged.pdf";
            final WorkflowHandle<String> smudgedRun = conductor.start(() -> invoiceProcessing.process(smudgedInvoiceUrl));
            System.out.println("smudged:  " + smudgedRun.workflowId());
            System.out.println("result:   " + smudgedRun.result(Duration.ofSeconds(60L)));

            final String mismatchInvoiceUrl = "https://invoices.example.com/mismatch.pdf";
            final WorkflowHandle<String> mismatchRun = conductor.start(() -> invoiceProcessing.process(mismatchInvoiceUrl));
            System.out.println("mismatch: " + mismatchRun.workflowId());
            final HumanTaskHandle apReview = mismatchRun.nextHumanTask(Duration.ofSeconds(60L));
            System.out.println("asked:    " + apReview.title().orElse(apReview.ref()));
            apReview.complete(new Review(true, "price increase agreed with Globex"));
            System.out.println("result:   " + mismatchRun.result(Duration.ofSeconds(60L)));

            final String blurryInvoiceUrl = "https://invoices.example.com/blurry.pdf";
            final WorkflowHandle<String> blurryRun = conductor.start(() -> invoiceProcessing.process(blurryInvoiceUrl));
            System.out.println("blurry:   " + blurryRun.workflowId());
            final HumanTaskHandle manualFix = blurryRun.nextHumanTask(Duration.ofSeconds(60L));
            System.out.println("asked:    " + manualFix.title().orElse(manualFix.ref()));
            manualFix.complete(new ManualFix(true, "keyed in from the paper copy"));
            System.out.println("result:   " + blurryRun.result(Duration.ofSeconds(60L)));
        } finally {
            client.shutdown();
        }
    }
}
