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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.conductoross.conductor.sdk.internal.Json;

import com.netflix.conductor.common.metadata.tasks.Task;

/**
 * A human task waiting for an answer, from {@link WorkflowHandle#humanTasks()} or {@link
 * WorkflowHandle#nextHumanTask}: what the workflow asked, and {@link #complete} to answer it.
 *
 * <pre>{@code
 * for (HumanTaskHandle task : run.humanTasks()) {
 *     Expense expense = task.input("expense", Expense.class);
 *     task.complete(new Decision(expense.amount() < 1000, "ok"));
 * }
 * }</pre>
 *
 * It is what the task was when it was listed; {@link #complete} checks it is still waiting.
 */
public final class HumanTaskHandle {

    private static final String ASSIGNEE = "assignee";
    private static final String TITLE = "displayName";

    private final WorkflowHandle<?> execution;
    private final String taskId;
    private final String ref;
    private final Map<String, Object> taskInput;

    HumanTaskHandle(WorkflowHandle<?> execution, Task task) {
        this.execution = execution;
        this.taskId = task.getTaskId();
        this.ref = task.getReferenceTaskName();
        this.taskInput = task.getInputData() == null ? Map.of() : task.getInputData();
    }

    /**
     * The task's reference name: the one the workflow gave {@code human(ref)}, or {@code human}
     * when it gave none, with {@code _2}, {@code _3} for the later asks of the same name.
     */
    public String ref() {
        return ref;
    }

    /** The server's id of the task. */
    public String taskId() {
        return taskId;
    }

    /** What {@code human(ref).title(text)} gave. */
    public Optional<String> title() {
        return Optional.ofNullable(taskInput.get(TITLE)).map(String::valueOf);
    }

    /** What {@code human(ref).assignee(who)} gave. */
    public Optional<String> assignee() {
        return Optional.ofNullable(taskInput.get(ASSIGNEE)).map(String::valueOf);
    }

    /** What {@code human(ref).input(map)} gave, as JSON values (maps, lists, strings, numbers). */
    public Map<String, Object> input() {
        Map<String, Object> input = new LinkedHashMap<>(taskInput);
        input.remove(ASSIGNEE);
        input.remove(TITLE);
        return Collections.unmodifiableMap(input);
    }

    /** One entry of {@link #input()} as the given type; null when the workflow gave none. */
    public <T> T input(String name, Class<T> type) {
        Object value = input().get(name);
        return value == null ? null : Json.convert(value, type);
    }

    /**
     * Answers the task: the workflow's {@code await(Type.class, timeout)} gets {@code answer} as
     * that type. Throws {@link IllegalStateException} when the task is no longer waiting: answered
     * already, timed out, or closed by the workflow.
     */
    public void complete(Object answer) {
        execution.completeHumanTask(this, answer);
    }

    @Override
    public String toString() {
        return "human task " + ref + " (" + taskId + ")";
    }
}
