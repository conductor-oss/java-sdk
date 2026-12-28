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

import java.util.Map;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InvoiceProcessingTest {

    private static final String URL = "https://invoices.example.com/invoice.pdf";

    private static final String VALID = """
            {"supplier": "Acme Supplies", "invoiceNumber": "INV-1001", "poNumber": "PO-501", "currency": "USD",
             "lineItems": [{"description": "Office chairs", "quantity": 2, "unitPrice": 120, "amount": 240},
                           {"description": "Delivery", "quantity": 1, "unitPrice": 60, "amount": 60}],
             "total": 300}
            """;

    private static final String MISREAD = """
            {"supplier": "Acme Supplies", "invoiceNumber": "INV-1001", "poNumber": "PO-501", "currency": "USD",
             "lineItems": [{"description": "Office chairs", "quantity": 2, "unitPrice": 120, "amount": 240},
                           {"description": "Delivery", "quantity": 1, "unitPrice": 60, "amount": 60}],
             "total": 800}
            """;

    private static final String MATCHING_PO = """
            {"poNumber": "PO-501", "supplier": "Acme Supplies", "amount": 300, "currency": "USD", "status": "OPEN"}
            """;

    private static final String SMALLER_PO = """
            {"poNumber": "PO-501", "supplier": "Acme Supplies", "amount": 250, "currency": "USD", "status": "OPEN"}
            """;

    private static final String OTHER_SUPPLIER_PO = """
            {"poNumber": "PO-501", "supplier": "Globex", "amount": 300, "currency": "USD", "status": "OPEN"}
            """;

    private static final String PAYMENT = """
            {"paymentId": "PAY-1", "invoiceNumber": "INV-1001", "supplier": "Acme Supplies", "amount": 300, "status": "PAID"}
            """;

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(InvoiceProcessing.class);

    @Test
    void aValidInvoiceThatMatchesItsPurchaseOrderIsPaid() {
        env.llm("extract_invoice").respond(VALID);
        env.http("get_po").respond(MATCHING_PO);
        env.http("pay").respond(PAYMENT);

        var run = env.start(InvoiceProcessing::process, URL);
        assertEquals("PAID: PAY-1", run.result());
        assertFalse(run.ran("extract_invoice_2"));
        assertFalse(run.ran("ap_review"));
    }

    @Test
    void aMisreadTotalIsCorrectedOnTheNextAttempt() {
        env.llm("extract_invoice").respond(MISREAD);
        env.llm("extract_invoice_2").respond(VALID);
        env.http("get_po").respond(MATCHING_PO);
        env.http("pay").respond(PAYMENT);

        var run = env.start(InvoiceProcessing::process, URL);
        assertEquals("PAID: PAY-1", run.result());
        String retryPrompt = String.valueOf(run.inputOf("extract_invoice_2").get("userInput"));
        assertTrue(retryPrompt.contains("error"), retryPrompt);
        assertTrue(retryPrompt.contains("300") && retryPrompt.contains("800"), retryPrompt);
        assertFalse(run.ran("extract_invoice_3"));
    }

    @Test
    void anInvoiceThatNeverAddsUpGoesToManualFixAfterThreeAttempts() {
        env.llm("extract_invoice").respond(MISREAD);
        env.human("manual_fix").answer(Map.of("resolved", true, "note", "keyed in by hand"));

        var run = env.start(InvoiceProcessing::process, URL);
        assertEquals("MANUAL_FIX: keyed in by hand", run.result());
        assertTrue(run.ran("extract_invoice_3"));
        assertFalse(run.ran("get_po"));
        assertFalse(run.ran("pay"));
    }

    @Test
    void aManualFixThatIsRejectedIsNotPaid() {
        env.llm("extract_invoice").respond(MISREAD);
        env.human("manual_fix").answer(Map.of("resolved", false, "note", "unreadable"));

        var run = env.start(InvoiceProcessing::process, URL);
        assertEquals("REJECTED: unreadable", run.result());
        assertFalse(run.ran("pay"));
    }

    @Test
    void aManualFixNobodyAnswersEndsWithNoAnswer() {
        env.llm("extract_invoice").respond(MISREAD);
        env.human("manual_fix").timeout();

        assertEquals("NO_ANSWER", env.start(InvoiceProcessing::process, URL).result());
    }

    @Test
    void aMismatchApprovedByAccountsPayableIsPaid() {
        env.llm("extract_invoice").respond(VALID);
        env.http("get_po").respond(SMALLER_PO);
        env.human("ap_review").answer(Map.of("approved", true, "note", "price increase agreed"));
        env.http("pay").respond(PAYMENT);

        var run = env.start(InvoiceProcessing::process, URL);
        assertEquals("PAID: PAY-1", run.result());
        assertTrue(run.ran("ap_review"));
    }

    @Test
    void aMismatchRejectedByAccountsPayableIsNotPaid() {
        env.llm("extract_invoice").respond(VALID);
        env.http("get_po").respond(SMALLER_PO);
        env.human("ap_review").answer(Map.of("approved", false, "note", "not what we ordered"));

        var run = env.start(InvoiceProcessing::process, URL);
        assertEquals("REJECTED: not what we ordered", run.result());
        assertFalse(run.ran("pay"));
    }

    @Test
    void aMismatchNobodyReviewsEndsWithNoAnswer() {
        env.llm("extract_invoice").respond(VALID);
        env.http("get_po").respond(SMALLER_PO);
        env.human("ap_review").timeout();

        var run = env.start(InvoiceProcessing::process, URL);
        assertEquals("NO_ANSWER", run.result());
        assertFalse(run.ran("pay"));
    }

    @Test
    void aPurchaseOrderFromAnotherSupplierGoesToReview() {
        env.llm("extract_invoice").respond(VALID);
        env.http("get_po").respond(OTHER_SUPPLIER_PO);
        env.human("ap_review").answer(Map.of("approved", false, "note", "wrong supplier"));

        assertEquals("REJECTED: wrong supplier", env.start(InvoiceProcessing::process, URL).result());
    }

    @Test
    void anUnknownPurchaseOrderFailsTheWorkflow() {
        env.llm("extract_invoice").respond(VALID);
        env.http("get_po").fail("404: no purchase order PO-501");

        var run = env.start(InvoiceProcessing::process, URL);
        assertThrows(WorkflowFailedException.class, run::result);
        assertFalse(run.ran("pay"));
    }
}