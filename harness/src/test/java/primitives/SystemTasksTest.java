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
package primitives;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.AgentCall.AgentResult;
import org.conductoross.conductor.sdk.McpCall.McpResult;
import org.conductoross.conductor.sdk.McpCall.McpTool;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import primitives.SystemTasks.Ai;
import primitives.SystemTasks.Answer;
import primitives.SystemTasks.Delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The AI stub's MCP server and A2A agent, the reviewer and the delivery system, all answered by the test. */
class SystemTasksTest {

    private static final Ai AI = new Ai("http://ai.test");

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(SystemTasks.class);

    @BeforeEach
    void stubTheAiServer() {
        env.http("agent_card").respond("{\"name\": \"kitchensink-agent\", \"url\": \"http://ai.test/a2a\"}");
        env.mcp("tools").respond(List.of(new McpTool("get_weather", "weather for a city", Map.of()),
                new McpTool("get_time", "time in a city", Map.of())));
        env.mcp("weather").respond(new McpResult(List.of(Map.of("type", "text", "text", "Sunny and 18C in Paris")), false));
        env.agent("helper").respond(
                new AgentResult("Agent reply: Check order 7 has been reviewed.", "completed", List.of(), "task-1", "ctx-1"));
    }

    @Test
    void eachStepIsAnswered() {
        env.human("review").answer(new Answer("ops-bot", true));
        env.external("delivered").complete(new Delivery("at the door"));
        env.llm("summary").fail("no model provider configured");

        TestRun<List<String>> run = env.start(SystemTasks::run, AI);

        assertEquals(List.of("http: kitchensink-agent", "human: ops-bot", "external: at the door", "llm: unavailable",
                "mcp tools: 2", "mcp call: Sunny and 18C in Paris", "agent: Agent reply: Check order 7 has been reviewed."),
                run.result());
        // the event was published
        assertEquals(List.of("agent_card", "announce", "review", "delivered", "summary", "tools", "weather", "helper"),
                run.ranTasks());
    }

    @Test
    void nobodyAnswersTheWaitsAndTheModelReplies() {
        env.human("review").timeout();
        env.external("delivered").timeout();
        env.llm("summary").respond("hi");

        List<String> out = env.start(SystemTasks::run, AI).result();

        assertEquals(List.of("http: kitchensink-agent", "human: nobody", "external: none", "llm: hi"), out.subList(0, 4));
    }

    @Test
    void aFailedHttpCallFailsTheRun() {
        env.http("agent_card").fail("connection refused");

        TestRun<List<String>> run = env.start(SystemTasks::run, AI);

        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, run::result);
        assertEquals("task agent_card FAILED: connection refused", failure.getMessage());
    }
}
