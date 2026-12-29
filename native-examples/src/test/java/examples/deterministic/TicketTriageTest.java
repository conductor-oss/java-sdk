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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import examples.deterministic.TicketTriage.Handled;
import examples.deterministic.TicketTriage.Ticket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TicketTriageTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(TicketTriage.class);

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

    @Test
    void aBillingTicketOpensABillingCase() {
        env.llm("classify").respond("{\"team\": \"billing\", \"reason\": \"a double charge\", \"urgent\": false}");
        assertEquals(new Handled("billing", "BILL-T-1-ana", false),
                env.start(TicketTriage::triage, new Ticket("T-1", "ana", "charged twice")).result());
    }

    @Test
    void anUrgentTechnicalTicketPagesTheOnCall() {
        env.llm("classify").respond("{\"team\": \"technical\", \"reason\": \"a crash\", \"urgent\": true}");
        var run = env.start(TicketTriage::triage, new Ticket("T-2", "bo", "the app crashes, URGENT"));
        assertEquals(new Handled("technical", "BUG-T-2", true), run.result());
        assertEquals(Map.of("team", "technical", "ticketId", "T-2"), run.inputOf("page_on_call"));
    }

    @Test
    void aTicketNoTeamTakesGoesToAPerson() {
        env.llm("classify").respond("{\"team\": \"human\", \"reason\": \"no team fits\", \"urgent\": false}");
        assertEquals(new Handled("human", "QUEUE-T-3", false),
                env.start(TicketTriage::triage, new Ticket("T-3", "cy", "a store in Lisbon?")).result());
    }

    @Test
    @SuppressWarnings("unchecked")
    void itCompilesToTheModelCallACheckAndASwitchOnTheTeam() {
        Map<String, Object> def = Conductor.definitions(TicketTriage.class).get(0);
        List<String> refs = new ArrayList<>();
        Entries.forEachEntry((List<Map<String, Object>>) def.get("tasks"), t -> refs.add(String.valueOf(t.get("taskReferenceName"))));
        // the model's answer is decoded as Java decodes it, by a check, before anything reads it
        assertTrue(refs.indexOf("classify") < refs.indexOf("check_classify"), refs.toString());
        assertTrue(refs.contains("open_billing_case") && refs.contains("trace_shipment") && refs.contains("page_on_call"),
                refs.toString());
    }
}
