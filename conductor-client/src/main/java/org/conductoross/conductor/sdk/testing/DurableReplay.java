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
package org.conductoross.conductor.sdk.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.NonDeterminismException;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.StartedDefinition;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;

import tools.jackson.core.JacksonException;

/**
 * Checks that the current code still matches a recorded execution: re-runs the workflow method
 * against the execution's tasks, exactly as a worker does when it processes a continuation, and
 * fails where that re-run would hold the execution. Record executions with
 * {@code GET /api/workflow/{id}?includeTasks=true} (or {@code conductor workflow get <id>}) and
 * keep a few in the test resources.
 *
 * <p>It fails when the code calls a task the recording does not have at that point, takes another
 * arm of a plain {@code if}, drops a {@code switchOn} case with no {@code otherwise} that the
 * execution took, or renames a task or a {@code once} the execution already recorded.
 *
 * <p>The code is first compared with the definition the execution started with, as a worker does:
 * other calls fail it, wherever they are. An execution exported without that definition, or with
 * {@code conductor.workflow.<name>.strictDefinition=false} as a system property, is only replayed.
 *
 * <p>Replay matches a call by its task and by how many calls of that task came before, never by
 * its input. So some changes before the point an execution has reached pass the check and give a
 * call the result recorded for another: two calls of the same task swapped, a call's input
 * changed, some calls added or removed, and the iteration order of a loop that calls tasks
 * changed. The table under rule 7 of
 * {@code design/native-workflows/determinism.md} lists each change and what replay does with it.
 */
public final class DurableReplay {

    private DurableReplay() {}

    public static void assertCompatible(Class<?> workflowClass, Path recordedExecution) {
        assertCompatible(workflowClass, null, recordedExecution);
    }

    @SuppressWarnings("unchecked")
    public static void assertCompatible(Class<?> workflowClass, Supplier<?> factory, Path recordedExecution) {
        Map<String, Object> json;
        try {
            json = Json.MAPPER.readValue(Files.readString(recordedExecution), Map.class);
        } catch (IOException | JacksonException e) {
            throw new AssertionError("cannot read recorded execution " + recordedExecution + ": " + e.getMessage(), e);
        }
        Execution exec = new Execution(json);
        String name = String.valueOf(exec.definition.get("name"));
        List<WorkflowSpec> named =
                WorkflowSpec.of(workflowClass).stream().filter(s -> s.name.equals(name)).toList();
        if (named.isEmpty()) {
            throw new AssertionError(workflowClass.getSimpleName() + " has no @Workflow named " + name);
        }
        // an execution runs only on a host of the version it started on, so a class that dropped
        // that version leaves it with no host, however alike the code is
        WorkflowSpec spec = named.get(0);
        if (exec.definition.get("version") instanceof Number recorded) {
            int version = recorded.intValue();
            spec = named.stream()
                    .filter(s -> s.version == version)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError(workflowClass.getSimpleName() + " has no @Workflow " + name
                            + " version " + version + ": executions recorded on version " + version
                            + " need a host of that version"));
        }
        String setting = System.getProperty("conductor.workflow." + spec.name + ".strictDefinition",
                System.getProperty("conductor.workflow.all.strictDefinition"));
        String difference = "false".equalsIgnoreCase(setting) ? null : StartedDefinition.difference(spec, exec);
        if (difference != null) {
            throw new AssertionError("the code no longer matches execution " + exec.workflowId + ": " + difference);
        }
        Object instance = factory != null ? factory.get() : spec.newInstance();
        try {
            new Replayer(spec, instance, exec).process(null, 0);
        } catch (NonDeterminismException e) {
            throw new AssertionError("the code no longer matches execution " + exec.workflowId + ": " + e.getMessage(), e);
        }
    }
}
