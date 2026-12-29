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

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import examples.agentic.Chat.Summary;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** In memory the messages are given before the run, which answers them in order. */
class ChatTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Chat.class);

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

    @Test
    void eachAnswerIsAskedWithTheWholeConversation() {
        env.llm("reply").respond("Nice to meet you, Ana.");
        env.llm("reply_2").respond("Your name is Ana.");
        TestRun<Summary> chat = env.start(Chat::chat, "ana");
        chat.update(Chat::say, "Hi, I'm Ana");
        chat.update(Chat::say, "What's my name?");
        chat.signal(Chat::close);

        assertEquals(new Summary("ana", 2, "closed"), chat.result());
        assertEquals(List.of("user: Hi, I'm Ana", "assistant: Nice to meet you, Ana.",
                "user: What's my name?", "assistant: Your name is Ana."), chat.query(Chat::transcript));
        // the second answer was asked with the first exchange before it
        assertEquals(List.of(
                Map.of("role", "user", "message", "Hi, I'm Ana"),
                Map.of("role", "assistant", "message", "Nice to meet you, Ana."),
                Map.of("role", "user", "message", "What's my name?")), chat.inputOf("reply_2").get("messages"));
    }

    @Test
    void aConversationNobodyWritesToEndsIdle() {
        assertEquals(new Summary("kim", 0, "idle"), env.start(Chat::chat, "kim").result());
    }
}
