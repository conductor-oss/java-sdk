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
import java.util.Locale;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.LlmCall.Message;
import org.conductoross.conductor.sdk.Query;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;

import static org.conductoross.conductor.sdk.Conductor.awaitCondition;
import static org.conductoross.conductor.sdk.Conductor.llm;

/**
 * Chat: a conversation that is a workflow.
 *
 * <p>Each conversation is one execution, which lives as long as the conversation does: for days if
 * it must, holding no thread while it waits. A message arrives as an {@code @Update}; the code wakes,
 * sends the model the whole conversation as separate turns, and keeps the answer. The history is a
 * {@code @Variable}, so it survives restarts and shows on the execution, and every answer is a step
 * you can read back. No database of chat sessions to keep: the workflow is the session.
 *
 * <pre>
 *   @Update say(text)               a message in; the code answers it when it wakes
 *   @Query transcript()             the conversation so far
 *   @Signal close()                 the end of the conversation
 *   llm(ref).messages(history)      the model gets the turns, oldest first, not one long prompt
 * </pre>
 *
 * <p>Runs against the stand-in model {@code chat} of {@code native-examples/stubs/ai_stub.py}, which
 * remembers a name it was told; see LlmCalls.
 */
public class Chat {

    static final String MODEL = "anthropic/claude-sonnet-5-5";

    public record Summary(String customer, int answered, String ended) {}

    @Variable private List<Message> history = new ArrayList<>();
    @Variable private List<String> inbox = new ArrayList<>();
    @Variable private boolean closed;

    /** A message from the customer; returns how many are waiting to be answered, this one included. */
    @Update
    public int say(String text) {
        inbox.add(text);
        return inbox.size();
    }

    @Signal
    public void close() {
        closed = true;
    }

    @Query
    public List<String> transcript() {
        List<String> lines = new ArrayList<>();
        for (Message m : history) {
            lines.add(m.role().name().toLowerCase(Locale.ROOT) + ": " + m.text());
        }
        return lines;
    }

    @Workflow(name = "chat")
    public Summary chat(String customer) {
        int answered = 0;
        while (true) {
            // waits for a message, the end, or a day of silence; no thread is held meanwhile
            boolean woke = awaitCondition(() -> !inbox.isEmpty() || closed, Duration.ofDays(1));
            if (!woke || inbox.isEmpty()) {
                return new Summary(customer, answered, woke ? "closed" : "idle");
            }
            history.add(Message.user(inbox.remove(0)));
            String reply = llm("reply").model(MODEL)
                    .system("You are a friendly assistant talking with " + customer + ". Keep answers short.")
                    .messages(history)
                    .as(String.class);
            history.add(Message.assistant(reply));
            answered++;
        }
    }

    public static void main(String[] args) throws InterruptedException {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(Chat.class).init();

            // a stub: a call of its method runs the workflow on Conductor, not here
            Chat chats = conductor.workflowStub(Chat.class);
            WorkflowHandle<Summary> chat = conductor.start(() -> chats.chat("ana"));
            System.out.println("execution: " + chat.workflowId());
            for (String text : List.of("Hi, I'm Ana", "What's my name?")) {
                int lines = chat.query(Chat::transcript).size();
                chat.update(Chat::say, text);
                while (chat.query(Chat::transcript).size() < lines + 2) {
                    Thread.sleep(200); // the answer: the code woke, asked the model and kept its reply
                }
                List<String> transcript = chat.query(Chat::transcript);
                System.out.println(transcript.get(transcript.size() - 2));
                System.out.println(transcript.get(transcript.size() - 1));
            }
            chat.signal(Chat::close);
            System.out.println("result:    " + chat.result(Duration.ofSeconds(30)));
        } finally {
            client.shutdown();
        }
    }
}
