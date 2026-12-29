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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.Json;

/**
 * A HUMAN task: it waits until a person, or any system, answers it. A client answers it through
 * {@link WorkflowHandle#humanTasks()} and {@link HumanTaskHandle#complete}, or with {@code POST
 * /api/tasks/{workflowId}/{ref}/COMPLETED} and the answer as the JSON body. The reference name is
 * the one given here the first time; asked again with the same name in one execution it is {@code
 * <ref>_2}, then {@code <ref>_3}, as the execution's tasks show. {@code assignee} and {@code title}
 * are part of the task's input, for whatever shows or routes the task: the server does not act on
 * them.
 */
public final class HumanCall {

    private final Command command;

    HumanCall(String ref) {
        command = new Command(Command.Kind.HUMAN, ref);
        command.explicitRef = ref;
    }

    public HumanCall assignee(String assignee) {
        command.input.put("assignee", assignee);
        return this;
    }

    /** What the person is asked, in a line: the task's {@code displayName} input. */
    public HumanCall title(String title) {
        command.input.put("displayName", title);
        return this;
    }

    public HumanCall input(Map<String, ?> input) {
        input.forEach((k, v) -> command.input.put(k, Json.plain(v)));
        return this;
    }

    /** Waits for the answer; empty when nobody answers within the timeout. */
    @SuppressWarnings("unchecked")
    public <T> Optional<T> await(Class<T> type, Duration timeout) {
        return (Optional<T>) Engine.current().call(waitFor(type, timeout));
    }

    /**
     * Waits for the answer unless {@code condition} holds first, as {@link Conductor#awaitCondition}
     * waits: the condition is checked now and after every signal or update. When it holds, the
     * human task is closed unanswered, so a late answer is refused, and the outcome is {@link
     * HumanOutcome.Ended#CONDITION}. A condition that already holds creates no task. A condition
     * that throws behaves as {@link Conductor#awaitCondition}'s does.
     *
     * <p>The output key {@code conductor.endedBy} is reserved: the SDK writes it when the condition
     * ends the wait, so an answer must not carry it.
     */
    @SuppressWarnings("unchecked")
    public <T> HumanOutcome<T> awaitUnless(Class<T> type, Duration timeout, BooleanSupplier condition) {
        Command c = waitFor(type, timeout);
        c.until = condition;
        return (HumanOutcome<T>) Engine.current().call(c);
    }

    private Command waitFor(Class<?> type, Duration timeout) {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("name", command.name);
        def.put("timeoutSeconds", Math.max(1, timeout.toSeconds()));
        def.put("responseTimeoutSeconds", Math.max(1, timeout.toSeconds()));
        // A timeout policy of RETRY with no retries makes a timeout a TIMED_OUT task the code
        // sees as an empty result; TIME_OUT_WF would end the workflow instead.
        def.put("timeoutPolicy", "RETRY");
        def.put("retryCount", 0);
        def.put("ownerEmail", "native@conductor.local");
        Command c = command.copy();
        c.fields.put("taskDefinition", def);
        c.resultType = type;
        c.optional = true;
        c.timeoutIsEmpty = true;
        return c;
    }
}
