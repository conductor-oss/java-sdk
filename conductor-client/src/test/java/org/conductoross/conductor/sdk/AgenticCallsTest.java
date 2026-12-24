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
package org.conductoross.conductor.sdk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.LlmCall.Message;
import org.conductoross.conductor.sdk.LlmCall.Reply;
import org.conductoross.conductor.sdk.LlmCall.Tool;
import org.conductoross.conductor.sdk.LlmCall.ToolCall;
import org.conductoross.conductor.sdk.SearchCall.Hit;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tool calling, model options and vector search, on both engines. */
class AgenticCallsTest {

    public static class Orders {
        @WorkerTask("ac_order_status")
        public String status(@InputParam("orderId") String orderId) {
            return "order " + orderId + " shipped";
        }
    }

    static final VectorIndex DOCS = VectorIndex.of("docs", "faq").namespace("help").embeddings("ollama/nomic").dimensions(64);

    public static class Agent {
        /** Asks, runs the tools the model asks for, and asks again until it answers. */
        @Workflow(name = "ac_agent")
        public String run(@InputParam("question") String question) {
            List<Message> conversation = new ArrayList<>(List.of(Message.user(question)));
            for (int step = 0; step < 5; step++) {
                Reply reply = Conductor.llm("agent").model("litellm/tool-caller").messages(conversation)
                        .tools(Tool.of(Orders::status, "The status of an order")).temperature(0.2).maxTokens(200).send();
                if (!reply.wantsTools()) {
                    return reply.text();
                }
                conversation.add(Message.toolCalls(reply));
                for (ToolCall call : reply.toolCalls()) {
                    conversation.add(Message.toolResult(call, call.run()));
                }
            }
            return "gave up";
        }

        /** The calls name no ref: the SDK names them. */
        @Workflow(name = "ac_unnamed")
        public String unnamed(@InputParam("question") String question) {
            String found = Conductor.mcp().server("http://tools.example.com/mcp").call("lookup", Map.of("q", question)).text();
            String draft = Conductor.llm().model("litellm/writer").prompt("Draft: " + found).as(String.class);
            String polished = Conductor.llm().model("litellm/writer").prompt("Polish: " + draft).as(String.class);
            return Conductor.human().await(String.class, java.time.Duration.ofHours(1)).orElse(polished);
        }

        @Workflow(name = "ac_rag")
        public String rag(@InputParam("question") String question) {
            Conductor.index("add", DOCS).metadata(Map.of("source", "faq")).add("faq-1", "Refunds take five days.");
            List<Hit> hits = Conductor.search("find", DOCS).maxResults(2).query(question);
            return hits.get(0).docId() + ": " + hits.get(0).text();
        }
    }

    private static DurableTestEnvironment[] bothEngines() {
        return new DurableTestEnvironment[] {DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()};
    }

    @Test
    @SuppressWarnings("unchecked")
    void theModelAsksForAToolTheCodeRunsItAndTheModelAnswers() {
        for (DurableTestEnvironment env : bothEngines()) {
            try (env) {
                env.workflows(Agent.class).tasks(new Orders());
                env.llm("agent").callTools(new ToolCall("call-1", "ac_order_status", Map.of("orderId", "7")));
                env.llm("agent_2").respond("Order 7 has shipped.");
                TestRun<String> run = env.start(Agent::run, "Where is order 7?");
                assertEquals("Order 7 has shipped.", run.result());

                Map<String, Object> first = run.inputOf("agent");
                assertEquals(0.2, first.get("temperature"));
                assertEquals(200, first.get("maxTokens"));
                Map<String, Object> tool = ((List<Map<String, Object>>) first.get("tools")).get(0);
                assertEquals("ac_order_status", tool.get("name"));
                assertEquals("The status of an order", tool.get("description"));
                Map<String, Object> schema = (Map<String, Object>) tool.get("inputSchema");
                assertEquals(Map.of("orderId", Map.of("type", "string")), schema.get("properties"));

                // the tool ran as its task, with the model's arguments
                assertEquals(Map.of("orderId", "7"), run.inputOf("ac_order_status"));

                // the second ask sends the question, the model's request and the tool's answer
                List<Map<String, Object>> turns = (List<Map<String, Object>>) run.inputOf("agent_2").get("messages");
                assertEquals(List.of("user", "tool_call", "tool"), turns.stream().map(t -> t.get("role")).toList());
                Map<String, Object> call = ((List<Map<String, Object>>) turns.get(1).get("toolCalls")).get(0);
                assertEquals("call-1", call.get("taskReferenceName"));
                assertEquals(Map.of("orderId", "7"), call.get("inputParameters"));
                Map<String, Object> answered = ((List<Map<String, Object>>) turns.get(2).get("toolCalls")).get(0);
                assertEquals(Map.of("result", "order 7 shipped"), answered.get("output"));
            }
        }
    }

    @Test
    void callsThatNameNoRefAreNamedByTheSdk() {
        for (DurableTestEnvironment env : bothEngines()) {
            try (env) {
                env.workflows(Agent.class);
                env.mcp("mcp").respond(new McpCall.McpResult(List.of(Map.of("type", "text", "text", "found")), false));
                env.llm("llm").respond("a draft");
                env.llm("llm_2").respond("a polished draft");
                env.human("human").answer("approved");
                TestRun<String> run = env.start(Agent::unnamed, "q");
                assertEquals("approved", run.result());
                assertEquals("Draft: found", run.inputOf("llm").get("userInput"));
                assertEquals("Polish: a draft", run.inputOf("llm_2").get("userInput"));
            }
        }
        // the definition draws them under the names the run gives them
        String all = Conductor.definitions(Agent.class).toString();
        assertTrue(all.contains("taskReferenceName=mcp,") && all.contains("taskReferenceName=llm,")
                && all.contains("taskReferenceName=llm_2,") && all.contains("taskReferenceName=human,"), all);
    }

    @Test
    void aReplyCarriesWhyTheModelStoppedAndTheTokensItTook() {
        Reply reply = LlmCall.replyOf(Map.of("result", "fine", "finishReason", "STOP", "promptTokens", 12, "completionTokens", 3));
        assertEquals("fine", reply.text());
        assertEquals("STOP", reply.finishReason());
        assertEquals(15, reply.totalTokens());
        assertTrue(!reply.wantsTools());
    }

    @Test
    void aToolCallKeepsANullArgumentAndLosesTheNameTheServerAdds() {
        Map<String, Object> args = new java.util.LinkedHashMap<>();
        args.put("orderId", "7");
        args.put("note", null); // a model leaves an optional argument out this way
        args.put("method", "ac_order_status");
        Reply reply = LlmCall.replyOf(Map.of("toolCalls",
                List.of(Map.of("taskReferenceName", "c1", "name", "ac_order_status", "inputParameters", args))),
                java.util.Set.of("ac_order_status"));
        ToolCall call = reply.toolCalls().get(0);
        Map<String, Object> expected = new java.util.LinkedHashMap<>();
        expected.put("orderId", "7");
        expected.put("note", null);
        assertEquals(expected, call.arguments());
        assertTrue(call.offered());
    }

    @Test
    void aToolTheModelNamesButWasNotOfferedIsNotRun() {
        Reply reply = LlmCall.replyOf(Map.of("toolCalls",
                List.of(Map.of("taskReferenceName", "c1", "name", "refund_order", "inputParameters", Map.of("orderId", "7")))),
                java.util.Set.of("ac_order_status"));
        ToolCall call = reply.toolCalls().get(0);
        assertFalse(call.offered());
        IllegalStateException e = assertThrows(IllegalStateException.class, call::run);
        assertTrue(e.getMessage().contains("refund_order, which is not one of the tools offered"), e.getMessage());
    }

    @Test
    void aToolWithAnArgumentNamedMethodIsRefused() {
        // the server writes the tool's name over it: the tool would never receive it
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new Tool("pay", "Charges an order", Map.of("type", "object", "properties", Map.of("method", Map.of()))));
        assertTrue(e.getMessage().contains("argument named method"), e.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void documentsAreAddedToAndFoundInAVectorIndex() {
        for (DurableTestEnvironment env : bothEngines()) {
            try (env) {
                env.workflows(Agent.class);
                env.search("find").respond(List.of(new Hit("faq-1", "Refunds take five days.", 0.1, Map.of("source", "faq"))));
                TestRun<String> run = env.start(Agent::rag, "How long do refunds take?");
                assertEquals("faq-1: Refunds take five days.", run.result());
                Map<String, Object> added = run.inputOf("add");
                assertEquals("docs", added.get("vectorDB"));
                assertEquals("faq", added.get("index"));
                assertEquals("help", added.get("namespace"));
                assertEquals("ollama", added.get("embeddingModelProvider"));
                assertEquals("nomic", added.get("embeddingModel"));
                assertEquals(64, added.get("dimensions"));
                assertEquals("faq-1", added.get("docId"));
                assertEquals("Refunds take five days.", added.get("text"));
                assertEquals(Map.of("source", "faq"), added.get("metadata"));
                Map<String, Object> found = run.inputOf("find");
                assertEquals("How long do refunds take?", found.get("query"));
                assertEquals(2, found.get("maxResults"));
            }
        }
    }

    @Test
    void theDefinitionDrawsTheIndexAndTheSearch() {
        List<Map<String, Object>> defs = Conductor.definitions(Agent.class);
        String all = defs.toString();
        assertTrue(all.contains("type=LLM_INDEX_TEXT") && all.contains("taskReferenceName=add"), all);
        assertTrue(all.contains("type=LLM_SEARCH_INDEX") && all.contains("taskReferenceName=find"), all);
    }

    @Test
    void badOptionsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> Conductor.llm("x").temperature(-1));
        assertThrows(IllegalArgumentException.class, () -> Conductor.llm("x").maxTokens(0));
        assertThrows(IllegalArgumentException.class, () -> VectorIndex.of("docs", "faq").embeddings("no-provider"));
        assertThrows(IllegalArgumentException.class, () -> Conductor.search("x", DOCS).maxResults(0));
        assertThrows(IllegalArgumentException.class, () -> new Message(Message.Role.TOOL_CALL, "", List.of(), null));
        assertThrows(IllegalArgumentException.class, () -> Tool.of(AgenticCallsTest::notATask, "nope"));
    }

    static String notATask(Object self) {
        return "";
    }
}
