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

import java.util.List;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import examples.agentic.Research.Report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The models' answers are given by the test; each question gets a lane of its own. */
class ResearchTest {

    @Test
    void eachQuestionIsResearchedInALaneAndTheFindingsAreCombined() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Research.class)) {
            env.llm("plan").respond("{\"questions\": [\"What is it?\", \"Who uses it?\"]}");
            env.llm("answer").respond("It records every step.");
            env.llm("answer_2").respond("Payment and travel systems.");
            env.llm("combine").respond("It records every step, so payment and travel systems use it.");

            TestRun<Report> run = env.start(Research::research, "durable execution");
            Report report = run.result();

            assertEquals(List.of("What is it?", "Who uses it?"), report.questions());
            assertEquals(List.of("It records every step.", "Payment and travel systems."), report.findings());
            assertEquals("It records every step, so payment and travel systems use it.", report.summary());
            assertEquals("It records every step.\nPayment and travel systems.", run.inputOf("combine").get("userInput"));
            assertTrue(run.ran("investigate"), "the lanes are a dynamic fork named investigate: " + run.ranTasks());
        }
    }
}
