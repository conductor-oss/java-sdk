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

import java.io.Serializable;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.conductoross.conductor.sdk.Functions.Fn0;
import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.Functions.Fn2;
import org.conductoross.conductor.sdk.Functions.Fn3;
import org.conductoross.conductor.sdk.Functions.Proc0;
import org.conductoross.conductor.sdk.Functions.Proc1;
import org.conductoross.conductor.sdk.Functions.Proc2;
import org.conductoross.conductor.sdk.Functions.Proc3;
import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.JsonSchemas;
import org.conductoross.conductor.sdk.internal.MethodRefs;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * A chat completion executed by the server (LLM_CHAT_COMPLETE). Models are {@code provider/model}.
 *
 * <pre>
 *   .as(Type.class)        the answer: text, or a record read from a JSON answer
 *   .reply()               the whole reply: the text, the tools the model asks to call, token counts
 *   .messages(history)     a conversation, as separate turns
 *   .tools(Tool.of(...))   tools the model may ask for; the code runs them (ToolCall.run) and
 *                          sends the results back as turns
 * </pre>
 */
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

    /** How random the answer is: 0 for the most likely answer, higher for more varied ones. */
    public LlmCall temperature(double temperature) {
        if (temperature < 0) {
            throw new IllegalArgumentException("temperature must be 0 or more, not " + temperature);
        }
        command.input.put("temperature", temperature);
        return this;
    }

    /** The most tokens the answer may take: a cap on its length, and on its cost. */
    public LlmCall maxTokens(int maxTokens) {
        if (maxTokens < 1) {
            throw new IllegalArgumentException("maxTokens must be 1 or more, not " + maxTokens);
        }
        command.input.put("maxTokens", maxTokens);
        return this;
    }

    /** A turn of a conversation: who said it, and what. */
    public record Message(Role role, String text, List<ToolCall> toolCalls, Map<String, Object> toolOutput) {

        /**
         * Who said it: the user, the model, the instructions it was given; or, for tools, the
         * model's request to call them ({@code TOOL_CALL}) and a tool's answer ({@code TOOL}).
         */
        public enum Role {
            USER,
            ASSISTANT,
            SYSTEM,
            TOOL_CALL,
            TOOL
        }

        public Message {
            Objects.requireNonNull(role, "role");
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
            switch (role) {
                case TOOL_CALL -> {
                    if (toolCalls.isEmpty()) {
                        throw new IllegalArgumentException("a TOOL_CALL turn names the tools the model asked for");
                    }
                }
                case TOOL -> {
                    if (toolCalls.size() != 1 || toolOutput == null) {
                        throw new IllegalArgumentException("a TOOL turn is one tool call and its output");
                    }
                }
                default -> Objects.requireNonNull(text, "text");
            }
        }

        public Message(Role role, String text) {
            this(role, text, List.of(), null);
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

        /** The model's request to call tools, as its reply made it: the turn its answers follow. */
        public static Message toolCalls(Reply reply) {
            return new Message(Role.TOOL_CALL, reply.text() == null ? "" : reply.text(), reply.toolCalls(), null);
        }

        /**
         * A tool's answer to one call. An output that is not an object is sent as {@code
         * {"result": output}}.
         */
        @SuppressWarnings("unchecked")
        public static Message toolResult(ToolCall call, Object output) {
            Object plain = Json.plain(output);
            Map<String, Object> asObject = plain instanceof Map<?, ?> map
                    ? new LinkedHashMap<>((Map<String, Object>) map)
                    : new LinkedHashMap<>(Map.of("result", plain == null ? "" : plain));
            return new Message(Role.TOOL, "", List.of(call), asObject);
        }
    }

    /**
     * A tool the model may ask to call: its name, what it does (the model reads this to decide),
     * and the JSON Schema of its arguments.
     */
    public record Tool(String name, String description, Map<String, Object> inputSchema) {

        public Tool {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("a tool needs a name");
            }
            Objects.requireNonNull(description, "description");
            // a schema may hold nulls ("default": null), which Map.copyOf refuses
            inputSchema = inputSchema == null ? Map.of("type", "object") : unmodifiable(inputSchema);
            if (inputSchema.get("properties") instanceof Map<?, ?> props && props.containsKey("method")) {
                // the server writes the tool's name over an argument named "method": it never arrives
                throw new IllegalArgumentException("tool " + name + " has an argument named method, which the server"
                        + " replaces with the tool's name; give the argument another name");
            }
        }

        /** A {@code @WorkerTask} method as a tool: {@code Tool.of(OrderTasks::status, "...")}. */
        public static <T, R> Tool of(Fn0<T, R> task, String description) {
            return ofMethod(task, description);
        }

        public static <T, A, R> Tool of(Fn1<T, A, R> task, String description) {
            return ofMethod(task, description);
        }

        public static <T, A, B, R> Tool of(Fn2<T, A, B, R> task, String description) {
            return ofMethod(task, description);
        }

        public static <T, A, B, C, R> Tool of(Fn3<T, A, B, C, R> task, String description) {
            return ofMethod(task, description);
        }

        public static <T> Tool of(Proc0<T> task, String description) {
            return ofMethod(task, description);
        }

        public static <T, A> Tool of(Proc1<T, A> task, String description) {
            return ofMethod(task, description);
        }

        public static <T, A, B> Tool of(Proc2<T, A, B> task, String description) {
            return ofMethod(task, description);
        }

        public static <T, A, B, C> Tool of(Proc3<T, A, B, C> task, String description) {
            return ofMethod(task, description);
        }

        private static Tool ofMethod(Serializable task, String description) {
            Method method = MethodRefs.resolve(task);
            WorkerTask worker = method.getAnnotation(WorkerTask.class);
            if (worker == null) {
                throw new IllegalArgumentException(method.getName() + " is not a @WorkerTask method");
            }
            Map<String, Object> schema = JsonSchemas.taskInput(method);
            if (schema == null) {
                throw new IllegalArgumentException("the parameter names of " + method.getName()
                        + " are not known: name them with @InputParam, or compile with -parameters");
            }
            Map<String, Object> arguments = new LinkedHashMap<>(schema);
            arguments.remove("$schema"); // the model reads the arguments' shape, not the dialect
            return new Tool(worker.value(), description, arguments);
        }
    }

    /**
     * A tool the model asked to call: the id the model gave the call, the tool's name, the
     * arguments, and whether that tool was among those offered ({@link LlmCall#tools}). {@link
     * #run()} runs it, as the task of that name.
     */
    public record ToolCall(String id, String name, Map<String, Object> arguments, boolean offered) {

        public ToolCall {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            // a model sends null for an optional argument it leaves out, which Map.copyOf refuses
            arguments = arguments == null ? Map.of() : unmodifiable(arguments);
        }

        /** A call of a tool that was offered. */
        public ToolCall(String id, String name, Map<String, Object> arguments) {
            this(id, name, arguments, true);
        }

        /**
         * Runs the tool: the task named {@link #name}, with the arguments as its input; its output.
         * A tool that was not offered is not run: the name is the model's, and a prompt can put any
         * name there. Check {@link #offered()} to answer such a call with an error instead.
         */
        public Map<String, Object> run() {
            if (!offered) {
                throw new IllegalStateException("the model asked to call " + name + ", which is not one of the tools"
                        + " offered; it is not run");
            }
            return Conductor.task(name).input(arguments).asMap();
        }
    }

    /** An unmodifiable copy that keeps its order and its null values. */
    private static Map<String, Object> unmodifiable(Map<String, Object> map) {
        return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(map));
    }

    /**
     * The model's reply: its text, the tools it asks to call (empty when it answered), why it
     * stopped ({@code STOP}, {@code TOOL_CALLS}, {@code LENGTH}...), and the tokens it took.
     */
    public record Reply(String text, List<ToolCall> toolCalls, String finishReason, int promptTokens,
            int completionTokens) {

        public Reply {
            toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        }

        /** Whether the model asks for tools rather than answering. */
        public boolean wantsTools() {
            return !toolCalls.isEmpty();
        }

        public int totalTokens() {
            return promptTokens + completionTokens;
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
            turns.add(turn(m));
        }
        command.input.put("messages", turns);
        return this;
    }

    /** Tools the model may ask to call; the reply names them ({@link #reply()}) and the code runs them. */
    public LlmCall tools(List<Tool> tools) {
        List<Map<String, Object>> specs = new ArrayList<>();
        for (Tool t : tools) {
            Map<String, Object> spec = new LinkedHashMap<>();
            spec.put("name", t.name());
            spec.put("type", "SIMPLE");
            spec.put("description", t.description());
            spec.put("inputSchema", t.inputSchema());
            specs.add(spec);
        }
        command.input.put("tools", specs);
        return this;
    }

    public LlmCall tools(Tool... tools) {
        return tools(List.of(tools));
    }

    /** A turn as the server's {@code ChatMessage} reads it. */
    private static Map<String, Object> turn(Message m) {
        Map<String, Object> turn = new LinkedHashMap<>();
        turn.put("role", m.role().name().toLowerCase(Locale.ROOT));
        turn.put("message", m.text() == null ? "" : m.text());
        if (!m.toolCalls().isEmpty()) {
            List<Map<String, Object>> calls = new ArrayList<>();
            for (ToolCall c : m.toolCalls()) {
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("taskReferenceName", c.id());
                call.put("name", c.name());
                call.put("type", "SIMPLE");
                call.put("inputParameters", Json.plain(c.arguments()));
                if (m.toolOutput() != null) {
                    call.put("output", Json.plain(m.toolOutput()));
                }
                calls.add(call);
            }
            turn.put("toolCalls", calls);
        }
        return turn;
    }

    /** The command to send: a prompt given with messages becomes their last turn. */
    @SuppressWarnings("unchecked")
    private Command prepared() {
        Command c = command.copy();
        if (c.input.get("messages") instanceof List<?> history && c.input.get("userInput") instanceof String prompt) {
            // the server reads userInput only when there are no messages: the prompt is the last turn
            List<Object> turns = new ArrayList<>((List<Object>) history);
            turns.add(turn(Message.user(prompt)));
            c.input.remove("userInput");
            c.input.put("messages", turns);
        }
        return c;
    }

    /**
     * Asks the model and returns its answer as {@code type}: a {@code String} for text, or a record
     * or class for a JSON answer, which the server then requires (an answer that is not JSON fails
     * the call, and is retried). Say in the prompt which fields to answer with.
     */
    public <T> T as(Class<T> type) {
        Command c = prepared();
        c.resultType = type;
        if (type != String.class) {
            c.input.put("jsonOutput", true);
        }
        return type.cast(Engine.current().call(c));
    }

    /**
     * Asks the model and returns its whole reply: with {@link #tools}, the model may ask for tools
     * instead of answering ({@link Reply#wantsTools()}). Run each ({@link ToolCall#run()}), add
     * {@link Message#toolCalls(Reply)} and a {@link Message#toolResult} per call to the
     * conversation, and ask again.
     */
    @SuppressWarnings("unchecked")
    public Reply reply() {
        Command c = prepared();
        c.outputKey = null;
        c.resultType = Map.class;
        Map<String, Object> output = (Map<String, Object>) Engine.current().call(c);
        Set<String> offered = new java.util.HashSet<>();
        if (c.input.get("tools") instanceof List<?> tools) {
            for (Object t : tools) {
                if (t instanceof Map<?, ?> spec) {
                    offered.add(String.valueOf(spec.get("name")));
                }
            }
        }
        return replyOf(output == null ? Map.of() : output, offered);
    }

    static Reply replyOf(Map<String, Object> output) {
        return replyOf(output, Set.of());
    }

    /** @param offered the names of the tools offered */
    @SuppressWarnings("unchecked")
    static Reply replyOf(Map<String, Object> output, Set<String> offered) {
        List<ToolCall> calls = new ArrayList<>();
        if (output.get("toolCalls") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    String name = String.valueOf(m.get("name"));
                    Map<String, Object> args = m.get("inputParameters") instanceof Map<?, ?> in
                            ? new LinkedHashMap<>((Map<String, Object>) in) : new LinkedHashMap<>();
                    // the server adds the tool's name to the arguments; no tool has an argument of
                    // that name (Tool refuses one)
                    args.remove("method");
                    calls.add(new ToolCall(String.valueOf(m.get("taskReferenceName")), name, args,
                            offered.contains(name)));
                }
            }
        }
        Object result = output.get("result");
        String text = result == null ? null : result instanceof String s ? s : String.valueOf(Json.plain(result));
        return new Reply(text, calls, output.get("finishReason") == null ? null : String.valueOf(output.get("finishReason")),
                number(output.get("promptTokens")), number(output.get("completionTokens")));
    }

    private static int number(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }
}
