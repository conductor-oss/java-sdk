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
package examples.agentic;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import examples.agentic.Guardrails.Outcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The models' answers are given by the test; the redaction is the real worker. */
class GuardrailsTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(Guardrails.class);

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

    @Test
    void aRefusedRequestNeverReachesTheMainModel() {
        env.llm("screen").respond("{\"allowed\": false, \"reason\": \"it asks to break into a network\"}");

        TestRun<Outcome> run = env.start(Guardrails::answer, "Can you hack my neighbour's wifi?");

        assertEquals(new Outcome("refused", "I can't help with that: it asks to break into a network.", null), run.result());
        assertFalse(run.ran("answer"));
    }

    @Test
    void whenTheMainModelFailsTheFallbackAnswersAndTheAnswerIsRedacted() {
        env.llm("screen").respond("{\"allowed\": true, \"reason\": \"\"}");
        env.llm("answer").fail("the provider is down");
        env.llm("fallback").respond("Mail help@example.com or call +1 555 0100.");

        Outcome outcome = env.start(Guardrails::answer, "How do I reach support?").result();

        assertEquals(new Outcome("answered", "Mail [email] or call [phone].", Guardrails.FALLBACK), outcome);
    }

    @Test
    void theMainModelAnswersWhenItCan() {
        env.llm("screen").respond("{\"allowed\": true, \"reason\": \"\"}");
        env.llm("answer").respond("We are open every weekday.");

        TestRun<Outcome> run = env.start(Guardrails::answer, "When are you open?");

        assertEquals(new Outcome("answered", "We are open every weekday.", Guardrails.MAIN), run.result());
        assertEquals(300, run.inputOf("answer").get("maxTokens"));
        assertFalse(run.ran("fallback"));
    }
}
