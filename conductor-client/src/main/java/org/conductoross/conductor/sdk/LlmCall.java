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

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.Entries;

/** A chat completion executed by the server (LLM_CHAT_COMPLETE). Models are {@code provider/model}. */
public final class LlmCall {

    private final Command command;

    LlmCall(String ref) {
        command = new Command(Command.Kind.LLM, ref);
        command.explicitRef = ref;
        command.outputKey = "result"; // the model's answer; the rest of the output is token counts
        retries(3, Duration.ofSeconds(1));
    }

    /**
     * Retries after a failure, with exponential backoff from {@code delay}; default 3 and 1s. The
     * delay is in whole seconds, rounded up. The count must be 1 or more: the server retries a
     * failed AI task at least once, so a count below 1 is refused rather than changed to its 3.
     */
    public LlmCall retries(int count, Duration delay) {
        command.fields.put(
                "taskDefinition",
                Entries.retryingDefinition(
                        command.name, Entries.aiRetryCount(count), Entries.retryDelaySeconds(delay)));
        return this;
    }

    public LlmCall model(String providerAndModel) {
        int slash = providerAndModel.indexOf('/');
        if (slash > 0) {
            command.input.put("llmProvider", providerAndModel.substring(0, slash));
            command.input.put("model", providerAndModel.substring(slash + 1));
        } else {
            command.input.put("model", providerAndModel);
        }
        return this;
    }

    public LlmCall system(String instructions) {
        command.input.put("instructions", instructions);
        return this;
    }

    /**
     * What to ask the model. With {@link #messages}, it is the conversation's last turn, a user
     * message after the others.
     */
    public LlmCall prompt(String prompt) {
        command.input.put("userInput", prompt);
        return this;
    }

    /** A turn of a conversation: who said it, and what. */
    public record Message(Role role, String text) {

        /** Who said it: the user, the model, or the instructions it was given. */
        public enum Role {
            USER,
            ASSISTANT,
            SYSTEM
        }

        public Message {
            Objects.requireNonNull(role, "role");
            Objects.requireNonNull(text, "text");
        }

        public static Message user(String text) {
            return new Message(Role.USER, text);
        }

        public static Message assistant(String text) {
            return new Message(Role.ASSISTANT, text);
        }

        public static Message system(String text) {
            return new Message(Role.SYSTEM, text);
        }
    }

    /**
     * The conversation so far, oldest first, sent to the model as separate turns: {@code
     * messages(List.of(user("Hi"), assistant("Hello! How can I help?")))}. A {@link #prompt} is
     * added as the last turn, a user message; without one, the model answers the last message.
     */
    public LlmCall messages(List<Message> messages) {
        List<Map<String, Object>> turns = new ArrayList<>();
        for (Message m : messages) {
            Objects.requireNonNull(m, "a message of the conversation is null");
            turns.add(turn(m.role().name().toLowerCase(Locale.ROOT), m.text()));
        }
        command.input.put("messages", turns);
        return this;
    }

    /** A turn as the server's {@code ChatMessage} reads it. */
    private static Map<String, Object> turn(String role, String text) {
        Map<String, Object> turn = new LinkedHashMap<>();
        turn.put("role", role);
        turn.put("message", text);
        return turn;
    }

    /**
     * Asks the model and returns its answer as {@code type}: a {@code String} for text, or a record
     * or class for a JSON answer, which the server then requires (an answer that is not JSON fails
     * the call, and is retried). Say in the prompt which fields to answer with.
     */
    @SuppressWarnings("unchecked")
    public <T> T as(Class<T> type) {
        Command c = command.copy();
        if (c.input.get("messages") instanceof List<?> history && c.input.get("userInput") instanceof String prompt) {
            // the server reads userInput only when there are no messages: the prompt is the last turn
            List<Object> turns = new ArrayList<>((List<Object>) history);
            turns.add(turn("user", prompt));
            c.input.remove("userInput");
            c.input.put("messages", turns);
        }
        c.resultType = type;
        if (type != String.class) {
            c.input.put("jsonOutput", true);
        }
        return type.cast(Engine.current().call(c));
    }
}
