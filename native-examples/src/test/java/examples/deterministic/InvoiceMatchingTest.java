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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InvoiceMatchingTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(InvoiceMatching.class).tasks(new InvoiceMatching.Tasks());

    @Test
    void anInvoiceThatMatchesItsOrderIsPaid() {
        assertEquals("paid INV-1001: 45000 cents", env.start(InvoiceMatching::match, "m1").result());
    }

    @Test
    void anAmountTheOrderDoesNotSayIsFlagged() {
        assertEquals("flagged m2: INV-1002 asks 9950 cents, PO-1002 says 12000",
                env.start(InvoiceMatching::match, "m2").result());
    }

    @Test
    void anEmailWithNoInvoiceIsFlagged() {
        assertEquals("flagged m3: no invoice in the email", env.start(InvoiceMatching::match, "m3").result());
    }

    @Test
    @SuppressWarnings("unchecked")
    void itCompilesToAGraphWithNoTaskThatRunsTheWorkflowsJava() {
        Map<String, Object> def = Conductor.definitions(InvoiceMatching.class).get(0);
        List<String> workerTasks = new java.util.ArrayList<>();
        Entries.forEachEntry((List<Map<String, Object>>) def.get("tasks"), t -> {
            String type = String.valueOf(t.get("type"));
            if (type.equals("SIMPLE")) {
                workerTasks.add(String.valueOf(t.get("name")));
            } else {
                // the server's own steps: decisions, checks, values
                assertTrue(List.of("SWITCH", "SET_VARIABLE", "TERMINATE", "INLINE", "JSON_JQ_TRANSFORM").contains(type), t.toString());
            }
        });
        // every other task is one of the code's own: the regular expression runs in read_invoice
        assertEquals(java.util.Set.of("fetch_email", "read_invoice", "find_purchase_order", "pay_invoice", "flag_invoice"),
                new java.util.HashSet<>(workerTasks));
    }
}
