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
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import examples.deterministic.LoanDecision.Application;
import examples.deterministic.LoanDecision.Decision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoanDecisionTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(LoanDecision.class);

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

    @Test
    void aGoodScoreThatCanPayIsApproved() {
        assertEquals(new Decision("approved", "score 780, 1000 a month", "letter-ana-approved"),
                env.start(LoanDecision::decide, new Application("ana", 12_000, 12, 5_000)).result());
    }

    @Test
    void aScoreOnTheLineGoesToAnUnderwriter() {
        assertEquals(new Decision("approved", "score 680, 1000 a month", "letter-bo-approved"),
                env.start(LoanDecision::decide, new Application("bo", 6_000, 6, 4_000)).result());
    }

    @Test
    void aBankruptcyEndsItEarly() {
        assertEquals(new Decision("declined", "a bankruptcy is on file", "letter-cy-declined"),
                env.start(LoanDecision::decide, new Application("cy", 1_000, 10, 9_000)).result());
    }

    @Test
    void noMonthsFailsAsJavaDoes() {
        WorkflowFailedException e = assertThrows(WorkflowFailedException.class,
                () -> env.start(LoanDecision::decide, new Application("ana", 1_000, 0, 9_000)).result());
        assertTrue(e.getMessage().contains("ArithmeticException: / by zero"), e.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void itCompilesToAGraphTheServerRunsWithNoGlueOfItsOwn() {
        Map<String, Object> def = Conductor.definitions(LoanDecision.class).get(0);
        assertTrue(((Map<String, Object>) def.get("metadata")).containsKey("compiled"), def.toString());
        List<String> types = new ArrayList<>();
        Entries.forEachEntry((List<Map<String, Object>>) def.get("tasks"), t -> types.add(t.get("type") + " " + t.get("taskReferenceName")));
        assertTrue(types.contains("SIMPLE credit_report"), types.toString());
        assertTrue(types.stream().anyMatch(t -> t.startsWith("SWITCH if_bankrupt")), types.toString());
        assertTrue(types.contains("SIMPLE underwriter_review"), types.toString());
    }
}
