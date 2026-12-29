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

import examples.agentic.Reflection.Result;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The writer's drafts and the judge's verdicts are given by the test. */
class ReflectionTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Reflection.class);

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

    @Test
    void theRevisionWithTheFeedbackIsApproved() {
        env.llm("draft").respond("Durable workflows survive crashes.");
        env.llm("review").respond("{\"approved\": false, \"feedback\": \"Cite your sources.\"}");
        env.llm("revise").respond("Durable workflows survive crashes. Sources: the docs.");
        env.llm("review_2").respond("{\"approved\": true, \"feedback\": \"\"}");

        TestRun<Result> run = env.start(Reflection::write, "Explain durable workflows.");

        assertEquals(new Result("Durable workflows survive crashes. Sources: the docs.", 2, true), run.result());
        assertTrue(String.valueOf(run.inputOf("revise").get("userInput")).endsWith("Feedback: Cite your sources."));
    }

    @Test
    void aDraftThatNeverPassesEndsAfterThreeRounds() {
        env.llm("draft").respond("A draft.");
        env.llm("review").respond("{\"approved\": false, \"feedback\": \"Shorter.\"}");
        env.llm("revise").respond("A shorter draft.");

        Result result = env.start(Reflection::write, "Explain durable workflows.").result();

        assertEquals(new Result("A shorter draft.", 3, false), result);
    }
}
