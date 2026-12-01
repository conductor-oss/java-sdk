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
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;

import static org.conductoross.conductor.sdk.LlmCall.Message.assistant;
import static org.conductoross.conductor.sdk.LlmCall.Message.system;
import static org.conductoross.conductor.sdk.LlmCall.Message.user;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A conversation sent to the model as separate turns, on both engines. */
class LlmMessagesTest {

    static final List<Message> HISTORY =
            List.of(system("Be brief."), user("Where is order 7?"), assistant("It shipped on Monday."));

    public static class Chat {
        @Workflow(name = "lm_follow_up")
        public String followUp(@InputParam("question") String question) {
            return Conductor.llm("chat").model("openai/gpt-4o-mini").messages(HISTORY).prompt(question).as(String.class);
        }

        @Workflow(name = "lm_history_only")
        public String historyOnly(@InputParam("question") String question) {
            List<Message> turns = new ArrayList<>(HISTORY);
            turns.add(user(question));
            return Conductor.llm("chat").model("openai/gpt-4o-mini").messages(turns).as(String.class);
        }

        @Workflow(name = "lm_prompt_only")
        public String promptOnly(@InputParam("question") String question) {
            return Conductor.llm("chat").model("openai/gpt-4o-mini").prompt(question).as(String.class);
        }

        /** One builder, asked twice: each ask is the history and its own prompt. */
        @Workflow(name = "lm_reused")
        public String reused(@InputParam("question") String question) {
            LlmCall chat = Conductor.llm("chat").model("openai/gpt-4o-mini").messages(HISTORY);
            return chat.prompt(question).as(String.class) + " / " + chat.prompt("And order 8?").as(String.class);
        }
    }

    private static Map<String, Object> turn(String role, String text) {
        return Map.of("role", role, "message", text);
    }

    private static List<Object> history(Object... more) {
        List<Object> turns = new ArrayList<>(List.of(
                turn("system", "Be brief."), turn("user", "Where is order 7?"), turn("assistant", "It shipped on Monday.")));
        turns.addAll(List.of(more));
        return turns;
    }

    private static DurableTestEnvironment[] bothEngines() {
        return new DurableTestEnvironment[] {DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()};
    }

    @Test
    void thePromptIsTheLastTurnAfterTheHistory() {
        for (DurableTestEnvironment env : bothEngines()) {
            try (env) {
                env.workflows(Chat.class);
                env.llm("chat").respond("Tomorrow.");
                TestRun<String> run = env.start(Chat::followUp, "When will it arrive?");
                assertEquals("Tomorrow.", run.result());
                Map<String, Object> input = run.inputOf("chat");
                assertEquals(history(turn("user", "When will it arrive?")), input.get("messages"));
                assertFalse(input.containsKey("userInput"), "the server would ignore it: it is the last turn instead");
            }
        }
    }

    @Test
    void withoutAPromptTheModelAnswersTheLastMessage() {
        for (DurableTestEnvironment env : bothEngines()) {
            try (env) {
                env.workflows(Chat.class);
                env.llm("chat").respond("Tomorrow.");
                TestRun<String> run = env.start(Chat::historyOnly, "When will it arrive?");
                assertEquals("Tomorrow.", run.result());
                assertEquals(history(turn("user", "When will it arrive?")), run.inputOf("chat").get("messages"));
                assertFalse(run.inputOf("chat").containsKey("userInput"));
            }
        }
    }

    @Test
    void aPromptAloneIsSentAsBefore() {
        for (DurableTestEnvironment env : bothEngines()) {
            try (env) {
                env.workflows(Chat.class);
                env.llm("chat").respond("Tomorrow.");
                TestRun<String> run = env.start(Chat::promptOnly, "When will it arrive?");
                assertEquals("Tomorrow.", run.result());
                assertEquals("When will it arrive?", run.inputOf("chat").get("userInput"));
                assertFalse(run.inputOf("chat").containsKey("messages"));
            }
        }
    }

    @Test
    void aBuilderAskedTwiceSendsTheHistoryWithEachPrompt() {
        for (DurableTestEnvironment env : bothEngines()) {
            try (env) {
                env.workflows(Chat.class);
                env.llm("chat").respond("Tomorrow.");
                env.llm("chat_2").respond("Friday.");
                TestRun<String> run = env.start(Chat::reused, "When will it arrive?");
                assertEquals("Tomorrow. / Friday.", run.result());
                assertEquals(history(turn("user", "When will it arrive?")), run.inputOf("chat").get("messages"));
                assertEquals(history(turn("user", "And order 8?")), run.inputOf("chat_2").get("messages"));
            }
        }
    }

    @Test
    void aTurnNeedsARoleAndText() {
        assertThrows(NullPointerException.class, () -> new Message(null, "hi"));
        assertThrows(NullPointerException.class, () -> user(null));
        List<Message> withNull = new ArrayList<>();
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> Conductor.llm("chat").messages(withNull));
    }
}
