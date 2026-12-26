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
package childdefinition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;

import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.literal;
import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code child(ref, definition, input, R.class)} and {@code child(name, version, input, R.class)}
 * (02-protocol §9, §8 obligations 8 and 9).
 */
class ChildDefinitionTest {

    public record Out(String text, int steps) {}

    /** A definition of one task per step, its first task fed the child's input. */
    static WorkflowDef pipeline(String name, List<String> steps) {
        WorkflowDef def = new WorkflowDef();
        def.setName(name);
        String previous = "${workflow.input.text}";
        for (String step : steps) {
            WorkflowTask task = new WorkflowTask();
            task.setName(step);
            task.setTaskReferenceName(step);
            task.setType("SIMPLE");
            task.setInputParameters(Map.of("text", previous));
            def.getTasks().add(task);
            previous = "${" + step + ".output.result}";
        }
        def.setOutputParameters(Map.of("text", previous, "steps", steps.size()));
        return def;
    }

    public static class Inline {
        /** What the next run builds: a replay may build another definition. */
        static volatile List<String> steps = List.of("trim");

        @Workflow(name = "inline_child")
        public Out run(Map<String, Object> input) {
            return child("pipeline", pipeline("text_" + steps.size(), steps),
                    Map.of("text", String.valueOf(input.get("text"))), Out.class);
        }
    }

    public static class ByName {
        @Workflow(name = "by_name_child")
        public Out run(Map<String, Object> input) {
            return child("legacy_flow", 2, Map.of("text", "x"), Out.class);
        }
    }

    public static class InACase {
        @Workflow(name = "child_in_case")
        public String run(Map<String, Object> input) {
            return switchOn("route", String.valueOf(input.get("route")))
                    .when("built", () -> child("pipeline", pipeline("p", List.of("trim")), Map.of(), Out.class).text())
                    .otherwise(() -> "none")
                    .get();
        }
    }

    public static class NoName {
        @Workflow(name = "child_no_name")
        public Out run(Map<String, Object> input) {
            return child("pipeline", pipeline(null, List.of("trim")), Map.of(), Out.class);
        }
    }

    public static class NoTasks {
        @Workflow(name = "child_no_tasks")
        public Out run(Map<String, Object> input) {
            return child("pipeline", pipeline("empty", List.of()), Map.of(), Out.class);
        }
    }

    public static class Native {
        @Workflow(name = "child_native")
        public Out run(Map<String, Object> input) {
            WorkflowDef def = pipeline("other", List.of("trim"));
            def.setMetadata(Map.of("native", Map.of("class", "x")));
            return child("pipeline", def, Map.of(), Out.class);
        }
    }

    public static class WithLiteral {
        @Workflow(name = "child_literal")
        public Out run(Map<String, Object> input) {
            WorkflowDef def = pipeline("labelled", List.of("trim"));
            Map<String, Object> output = new LinkedHashMap<>(def.getOutputParameters());
            output.put("label", literal(String.valueOf(input.get("label"))));
            output.put("tags", literal(Map.of("source", "${env}", "list", List.of("a ${b}"))));
            def.setOutputParameters(output);
            return child("pipeline", def, Map.of(), Out.class);
        }
    }

    private static WorkflowSpec spec(Class<?> type) {
        return WorkflowSpec.of(type).get(0);
    }

    private static Execution execution(String name, Map<String, Object> input, List<Map<String, Object>> defTasks,
                                       List<Map<String, Object>> tasks, Map<String, Object> bootstrap) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", input);
        json.put("workflowDefinition", Map.of("name", name, "tasks", defTasks));
        json.put("tasks", tasks);
        json.put("nativeState", Map.of("bootstrap", bootstrap));
        return new Execution(json);
    }

    private static Map<String, Object> marker(int n, String state, long step) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lane", "main");
        m.put("n", n);
        if ("APPLIED".equals(state)) {
            m.put("endTime", step);
        }
        m.put("leased", "LEASED".equals(state));
        m.put("resumedWith", Map.of());
        m.put("recorded", Map.of());
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> fragment(Replayer.Outcome out) {
        return (List<Map<String, Object>>) out.output.get("fragment");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @Test
    void theCallSendsTheDefinitionAsBuiltAndTheInputEscaped() {
        Inline.steps = List.of("trim", "lower");
        WorkflowSpec spec = spec(Inline.class);
        Execution first = execution("inline_child", Map.of("text", "${secret}"), List.of(), List.of(), marker(1, "LEASED", 0));
        List<Map<String, Object>> fragment = fragment(new Replayer(spec, spec.newInstance(), first).process("main", 1));

        assertEquals(1, fragment.size());
        Map<String, Object> entry = fragment.get(0);
        assertEquals("pipeline", entry.get("taskReferenceName"), "the reference is the one the code gave");
        assertEquals("SUB_WORKFLOW", entry.get("type"));
        assertEquals(true, entry.get("optional"));
        assertEquals(2, map(entry.get("metadata")).get("continuation"), "the lane pauses on the child: its next continuation runs when it ends");
        // the child's input is data: escaped, so the server never evaluates it
        assertEquals("$${secret}", map(entry.get("inputParameters")).get("text"));

        Map<String, Object> param = map(entry.get("subWorkflowParam"));
        assertEquals("text_2", param.get("name"), "name and version are set beside the definition");
        assertEquals(1, param.get("version"));
        Map<String, Object> def = map(param.get("workflowDefinition"));
        assertEquals("text_2", def.get("name"));
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) def.get("tasks");
        assertEquals(List.of("trim", "lower"), tasks.stream().map(t -> t.get("taskReferenceName")).toList());
        // the definition's expressions are the child's own: written as built
        assertEquals("${workflow.input.text}", map(tasks.get(0).get("inputParameters")).get("text"));
        assertEquals("${lower.output.result}", map(def.get("outputParameters")).get("text"));
    }

    @Test
    void aReplayThatBuildsAnotherDefinitionGetsTheResultOfTheChildThatRan() {
        WorkflowSpec spec = spec(Inline.class);
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", "pipeline");
        entry.put("taskReferenceName", "pipeline");
        entry.put("type", "SUB_WORKFLOW");
        entry.put("metadata", Map.of("lane", "main", "continuation", 2));
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("taskId", "id-pipeline");
        task.put("referenceTaskName", "pipeline");
        task.put("taskType", "SUB_WORKFLOW");
        task.put("status", "COMPLETED");
        task.put("seq", 1);
        task.put("outputData", Map.of("text", "done", "steps", 1, "subWorkflowId", "child-1"));
        task.put("workflowTask", Map.of("type", "SUB_WORKFLOW", "metadata", Map.of("lane", "main", "continuation", 2)));
        task.put("continuation", marker(2, "LEASED", 0));

        // the code now builds a definition of three steps: the one that ran had one
        Inline.steps = List.of("trim", "lower", "collapse");
        Execution second = execution("inline_child", Map.of("text", "x"), List.of(entry), List.of(task), marker(1, "APPLIED", 1));
        Replayer.Outcome out = new Replayer(spec, spec.newInstance(), second).process("main", 2);

        assertEquals(true, out.output.get("done"));
        assertNull(out.output.get("error"));
        assertEquals(Map.of("text", "done", "steps", 1), Map.copyOf(map(out.output.get("result"))));
    }

    @Test
    void aChildByNameNamesTheRegisteredDefinition() {
        WorkflowSpec spec = spec(ByName.class);
        Execution first = execution("by_name_child", Map.of(), List.of(), List.of(), marker(1, "LEASED", 0));
        Map<String, Object> entry = fragment(new Replayer(spec, spec.newInstance(), first).process("main", 1)).get(0);

        assertEquals("legacy_flow", entry.get("taskReferenceName"));
        assertEquals(Map.of("name", "legacy_flow", "version", 2), entry.get("subWorkflowParam"));
        assertEquals(Map.of("text", "x"), entry.get("inputParameters"));
    }

    @Test
    void aDefinitionWithNoNameNoTasksOrANativeOneIsRefusedAtTheCall() {
        DurableTestEnvironment env = DurableTestEnvironment.inMemory()
                .workflows(NoName.class, NoTasks.class, Native.class);

        assertTrue(assertThrows(WorkflowFailedException.class, () -> env.start(NoName::run, Map.of()).result())
                .getMessage().contains("has no name"));
        assertTrue(assertThrows(WorkflowFailedException.class, () -> env.start(NoTasks::run, Map.of()).result())
                .getMessage().contains("has no tasks"));
        assertTrue(assertThrows(WorkflowFailedException.class, () -> env.start(Native::run, Map.of()).result())
                .getMessage().contains("child(Sub::run, input)"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theRegisteredGraphShowsTheChildWithoutItsDefinition() {
        Map<String, Object> inline = Conductor.definitions(Inline.class).get(0);
        Map<String, Object> entry = ((List<Map<String, Object>>) inline.get("tasks")).get(0);
        assertEquals("pipeline", entry.get("taskReferenceName"));
        assertEquals("SUB_WORKFLOW", entry.get("type"));
        assertEquals(Map.of("name", "pipeline", "version", 1), entry.get("subWorkflowParam"),
                "the definition exists only at run time; version set, so the server looks nothing up");

        Map<String, Object> byName = Conductor.definitions(ByName.class).get(0);
        Map<String, Object> named = ((List<Map<String, Object>>) byName.get("tasks")).get(0);
        assertEquals(Map.of("name", "legacy_flow", "version", 2), named.get("subWorkflowParam"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void anUntakenCasePreviewsTheChildWithoutItsDefinition() {
        WorkflowSpec spec = spec(InACase.class);
        Execution first = execution("child_in_case", Map.of("route", "other"), List.of(), List.of(), marker(1, "LEASED", 0));
        Replayer.Outcome out = new Replayer(spec, spec.newInstance(), first).process("main", 1);

        Map<String, Object> sw = fragment(out).get(0);
        List<Map<String, Object>> built = ((Map<String, List<Map<String, Object>>>) sw.get("decisionCases")).get("built");
        assertEquals(1, built.size());
        Map<String, Object> preview = built.get(0);
        assertEquals("pipeline_if_built", preview.get("taskReferenceName"));
        assertEquals("SUB_WORKFLOW", preview.get("type"));
        assertEquals(true, map(preview.get("metadata")).get("preview"));
        assertEquals(Map.of("name", "pipeline", "version", 1), preview.get("subWorkflowParam"));
        assertEquals(Map.of("result", "none"), out.output.get("result"));
    }

    @Test
    void theTestEnvironmentsAnswerTheChildFromItsStub() {
        for (DurableTestEnvironment env : List.of(DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer())) {
            Inline.steps = List.of("trim");
            env.workflows(Inline.class, ByName.class)
                    .child("pipeline").respond(new Out("cleaned", 1))
                    .child("legacy_flow").respond(Map.of("text", "legacy", "steps", 4));

            assertEquals(new Out("cleaned", 1), env.start(Inline::run, Map.<String, Object>of("text", "x")).result());
            assertEquals(new Out("legacy", 4), env.start(ByName::run, Map.<String, Object>of()).result());
        }
    }

    @Test
    void aChildWithNoStubFailsWithHowToGiveOne() {
        for (DurableTestEnvironment env : List.of(DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer())) {
            env.workflows(Inline.class);
            WorkflowFailedException failed = assertThrows(WorkflowFailedException.class,
                    () -> env.start(Inline::run, Map.<String, Object>of("text", "x")).result());
            assertTrue(failed.getMessage().contains("env.child(\"pipeline\")"), failed.getMessage());
        }
    }

    @Test
    void aFailedChildIsATaskFailureOnItsReference() {
        DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Caught.class);
        env.child("pipeline").fail("step trim failed");
        assertEquals("pipeline: step trim failed", env.start(Caught::run, Map.<String, Object>of()).result());
    }

    public static class Caught {
        @Workflow(name = "child_caught")
        public String run(Map<String, Object> input) {
            try {
                return child("pipeline", pipeline("p", List.of("trim")), Map.of(), Out.class).text();
            } catch (TaskFailure f) {
                return f.getTaskReferenceName() + ": " + f.getReason();
            }
        }
    }

    @Test
    void dataPutInTheDefinitionWithLiteralIsEscapedAndItsMappingsAreNot() {
        assertEquals("a $${x} b", literal("a ${x} b"));
        assertEquals(Map.of("source", "$${env}"), literal(Map.of("source", "${env}")));

        WorkflowSpec spec = spec(WithLiteral.class);
        Execution first = execution("child_literal", Map.of("label", "${workflow.input.text}"), List.of(), List.of(), marker(1, "LEASED", 0));
        Map<String, Object> entry = fragment(new Replayer(spec, spec.newInstance(), first).process("main", 1)).get(0);
        Map<String, Object> output = map(map(map(entry.get("subWorkflowParam")).get("workflowDefinition")).get("outputParameters"));

        assertEquals("${trim.output.result}", output.get("text"), "a mapping is sent as written");
        assertEquals("$${workflow.input.text}", output.get("label"), "data is escaped: the child keeps it as text");
        assertEquals(Map.of("source", "$${env}", "list", List.of("a $${b}")), output.get("tags"));
    }
}
