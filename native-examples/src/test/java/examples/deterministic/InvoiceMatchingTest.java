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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InvoiceMatchingTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(InvoiceMatching.class);

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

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
    void theRegexAndTheComparisonAreDecidedByGlue() {
        Map<String, Object> def = Conductor.definitions(InvoiceMatching.class).get(0);
        String glue = String.valueOf(((Map<String, Object>) ((Map<String, Object>) def.get("metadata")).get("compiled")).get("glueTask"));
        int[] glueTasks = {0};
        Entries.forEachEntry((List<Map<String, Object>>) def.get("tasks"), t -> {
            if (glue.equals(t.get("name")) && String.valueOf(t.get("taskReferenceName")).matches("glue_\\d+.*")) {
                glueTasks[0]++;
            }
        });
        assertEquals(2, glueTasks[0], def.toString());
        assertTrue(def.toString().contains("pay_invoice"));
    }
}
