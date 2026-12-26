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
import java.util.Set;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import examples.LoanPrequalification.Application;
import examples.LoanPrequalification.Decision;
import examples.LoanPrequalification.Prequalification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoanPrequalificationTest {

    private static final String VENDORS = "http://vendors";
    private static final Application ANA = new Application("app-1", "Ana", "000-00-0712", "Initech", 25_000);

    private static DurableTestEnvironment withCleanChecks(DurableTestEnvironment env) {
        env.workflows(LoanPrequalification.class);
        env.http("credit_check").respond("{\"score\": 712}");
        env.http("fraud_check").respond("{\"risk\": \"low\"}");
        env.http("sanctions_check").respond("{\"hit\": false}");
        env.http("income_check").respond("{\"employer\": \"Initech\", \"verified\": true, \"annualIncome\": 84000}");
        env.llm("underwriting_memo").respond("Ana's checks are clean.");
        return env;
    }

    @Test
    void cleanApplicationIsReferredWithMemo() {
        try (DurableTestEnvironment env = withCleanChecks(DurableTestEnvironment.inMemory())) {
            TestRun<Prequalification> run = env.start(LoanPrequalification::prequalify, ANA, VENDORS);

            assertEquals(new Prequalification(Decision.REFER, "for an underwriter to decide", "Ana's checks are clean."),
                    run.result());
            assertEquals("""
                    Ana asks for a loan of 25000.
                    Credit score: 712.
                    Fraud risk: low.
                    Sanctions hit: no.
                    Income: 84000 a year at Initech, confirmed by the employer.""",
                    String.valueOf(run.inputOf("underwriting_memo").get("userInput")));
        }
    }

    @Test
    void sanctionsHitIsDeclinedWithoutMemo() {
        try (DurableTestEnvironment env = withCleanChecks(DurableTestEnvironment.inMemory())) {
            env.http("sanctions_check").respond("{\"hit\": true}");

            TestRun<Prequalification> run = env.start(LoanPrequalification::prequalify, ANA, VENDORS);

            assertEquals(new Prequalification(Decision.DECLINE, "sanctions hit", null), run.result());
            assertFalse(run.ran("underwriting_memo"));
        }
    }

    @Test
    void lowScoreIsDeclinedWithoutMemo() {
        try (DurableTestEnvironment env = withCleanChecks(DurableTestEnvironment.inMemory())) {
            env.http("credit_check").respond("{\"score\": 540}");

            TestRun<Prequalification> run = env.start(LoanPrequalification::prequalify, ANA, VENDORS);

            assertEquals(new Prequalification(Decision.DECLINE, "credit score 540 is under 600", null), run.result());
            assertFalse(run.ran("underwriting_memo"));
        }
    }

    @Test
    void failedCheckFailsTheWorkflow() {
        try (DurableTestEnvironment env = withCleanChecks(DurableTestEnvironment.inMemory())) {
            env.http("credit_check").fail("credit bureau failed");

            TestRun<Prequalification> run = env.start(LoanPrequalification::prequalify, ANA, VENDORS);

            WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, run::result);
            assertTrue(failure.getMessage().contains("credit_check"), failure.getMessage());
            assertTrue(failure.getMessage().contains("credit bureau failed"), failure.getMessage());
            assertFalse(run.ran("underwriting_memo"));
        }
    }

    @Test
    void checksRunAsBranchesOfOneFork() {
        try (DurableTestEnvironment server = withCleanChecks(DurableTestEnvironment.inMemoryServer())) {
            TestRun<Prequalification> run = server.start(LoanPrequalification::prequalify, ANA, VENDORS);

            assertEquals(Decision.REFER, run.result().decision());
            List<String> ran = run.ranTasks();
            assertEquals("fork", ran.get(0));
            assertEquals(Set.of("credit_check", "fraud_check", "sanctions_check", "income_check"), Set.copyOf(ran.subList(1, 5)));
            assertEquals(List.of("fork_join", "underwriting_memo"), ran.subList(5, ran.size()));
        }
    }
}
