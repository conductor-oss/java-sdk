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
import java.util.Map;

import org.conductoross.conductor.sdk.LlmCall.ToolCall;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import examples.agentic.SupportAgent.Answer;
import examples.agentic.SupportAgent.Question;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The model's replies are given by the test; the tools are the real workers. */
class SupportAgentTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(SupportAgent.class);

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

    @Test
    void theModelCallsBothToolsThenAnswersFromTheirResults() {
        env.llm("agent").callTools(
                new ToolCall("c1", "order_status", Map.of("orderId", "1042")),
                new ToolCall("c2", "issue_refund", Map.of("orderId", "1042", "reason", "it arrived broken")));
        env.llm("agent_2").respond("Order 1042 arrives Friday, and refund R-1042 is issued.");

        TestRun<Answer> run = env.start(SupportAgent::answer, new Question("ana", "Where is order 1042? I want a refund."));
        Answer answer = run.result();

        assertEquals("Order 1042 arrives Friday, and refund R-1042 is issued.", answer.text());
        assertEquals(List.of("order_status", "issue_refund"), answer.toolsUsed());
        assertEquals(2, answer.steps());
        // each tool ran as its task, with the model's arguments
        assertEquals(Map.of("orderId", "1042"), run.inputOf("order_status"));
        assertEquals(Map.of("orderId", "1042", "reason", "it arrived broken"), run.inputOf("issue_refund"));
    }

    @Test
    void aModelThatNeverAnswersIsStoppedAfterFiveSteps() {
        for (String ref : List.of("agent", "agent_2", "agent_3", "agent_4", "agent_5")) {
            env.llm(ref).callTools(new ToolCall("c", "order_status", Map.of("orderId", "7")));
        }
        Answer answer = env.start(SupportAgent::answer, new Question("kim", "Where is order 7?")).result();

        assertEquals("I could not finish in 5 steps; a person will follow up.", answer.text());
        assertEquals(5, answer.toolsUsed().size());
    }
}
