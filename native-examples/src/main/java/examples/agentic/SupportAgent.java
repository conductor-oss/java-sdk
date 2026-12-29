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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.LlmCall.Message;
import org.conductoross.conductor.sdk.LlmCall.Reply;
import org.conductoross.conductor.sdk.LlmCall.Tool;
import org.conductoross.conductor.sdk.LlmCall.ToolCall;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.llm;

/**
 * Tool calling: an agent whose tools are your workers.
 *
 * <p>The model is offered tools, each a {@code @WorkerTask} method described in a sentence. When it
 * asks for some, the code runs them, each a task of the execution, retried and recorded like any
 * other, and sends their results back as turns of the conversation; then it asks again, until the
 * model answers. The loop is plain Java, so a cap on its steps and on the tokens it spends is an
 * {@code if}. A crash mid-loop loses nothing: the replay reads each answer and tool result back.
 *
 * <pre>
 *   Tool.of(SupportAgent::orderStatus, "...")   a @WorkerTask method as a tool: its name, and the
 *                                        JSON Schema of its parameters, read from the method
 *   llm(ref)...tools(TOOLS).send()       the model's reply: its text, or the tools it asks for
 *   reply.wantsTools(), toolCalls()      what it asks for; call.run() runs one, as its task
 *   Message.toolCalls(reply)             the turn of the model's request, and
 *   Message.toolResult(call, output)     a turn per answer, sent back with the conversation
 *   reply.totalTokens()                  what the call cost, to keep to a budget
 * </pre>
 *
 * <p>Runs against the stand-in model {@code tool-caller} of {@code native-examples/stubs/ai_stub.py},
 * through the server's LiteLLM provider; see LlmCalls.
 */
public class SupportAgent {

    static final String MODEL = "litellm/tool-caller";
    static final int MAX_STEPS = 5;
    static final int TOKEN_BUDGET = 2_000;

    public record Question(String customer, String text) {}

    public record Answer(String text, List<String> toolsUsed, int steps, int tokens) {}

    static final List<Tool> TOOLS = List.of(
            Tool.of(SupportAgent::orderStatus, "Where an order is and when it arrives. Takes the order's id."),
            Tool.of(SupportAgent::refund, "Refunds an order. Takes the order's id and why the customer wants a refund."));

    // the tools: ordinary tasks of this class; the model sees their names, descriptions and parameters
    @WorkerTask("order_status")
    public String orderStatus(@InputParam("orderId") String orderId) {
        return "order " + orderId + " shipped on Monday, arriving Friday";
    }

    @WorkerTask("issue_refund")
    public String refund(@InputParam("orderId") String orderId, @InputParam("reason") String reason) {
        return "refund R-" + orderId + " issued";
    }

    @Workflow(name = "support_assistant")
    public Answer answer(Question question) {
        List<Message> conversation = new ArrayList<>(List.of(Message.user(question.text())));
        List<String> used = new ArrayList<>();
        int tokens = 0;
        for (int step = 1; step <= MAX_STEPS; step++) {
            Reply reply = llm("agent").model(MODEL)
                    .system("You help " + question.customer() + " with their orders. Use the tools; never guess.")
                    .messages(conversation)
                    .tools(TOOLS)
                    .maxTokens(500)
                    .send();
            tokens += reply.totalTokens();
            if (!reply.wantsTools()) {
                return new Answer(reply.text(), used, step, tokens);
            }
            if (tokens > TOKEN_BUDGET) {
                return new Answer("I could not finish within my budget; a person will follow up.", used, step, tokens);
            }
            conversation.add(Message.toolCalls(reply));
            for (ToolCall call : reply.toolCalls()) {
                conversation.add(Message.toolResult(call, call.run()));
                used.add(call.name());
            }
        }
        return new Answer("I could not finish in " + MAX_STEPS + " steps; a person will follow up.", used, MAX_STEPS, tokens);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(SupportAgent.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            SupportAgent supportAgent = conductor.proxy(SupportAgent.class);
            Question question = new Question("ana", "Where is order 1042? It arrived broken, I want a refund.");
            WorkflowHandle<Answer> run = conductor.start(() -> supportAgent.answer(question));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(60)));
        } finally {
            client.shutdown();
        }
    }
}
