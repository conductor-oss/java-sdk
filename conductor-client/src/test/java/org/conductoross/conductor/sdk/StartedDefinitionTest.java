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
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An execution keeps the definition its code had when it started, whatever is registered later, and
 * is held by a build whose code no longer is that definition. Each test runs two builds of a
 * workflow one after the other: the first starts an execution, which waits at {@code gate} while
 * the second takes over.
 */
class StartedDefinitionTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    public static class Steps {
        @WorkerTask("sd_a")
        public String a(@InputParam("x") String x) {
            return "a:" + x;
        }

        @WorkerTask("sd_b")
        public String b(@InputParam("x") String x) {
            return "b";
        }

        @WorkerTask("sd_c")
        public String c(@InputParam("x") String x) {
            return "c";
        }
    }

    /** What the executions start on. */
    public static class V1 {
        private final Steps steps;

        public V1(Steps steps) {
            this.steps = steps;
        }

        @Workflow(name = "sd_wf", version = 1)
        public String run(@InputParam("x") String x) {
            String a = steps.a(x);
            Conductor.external("gate").await(String.class, Duration.ofHours(1));
            return a + steps.b(a);
        }
    }

    /** The same calls: other names, lines and inputs, and a helper. */
    public static class SameCalls {
        private final Steps steps;

        public SameCalls(Steps steps) {
            this.steps = steps;
        }

        @Workflow(name = "sd_wf", version = 1)
        public String run(@InputParam("x") String x) {
            // a comment moves the lines

            String renamed = first(x.trim());
            Conductor.external("gate").await(String.class, Duration.ofHours(1));
            return renamed + steps.b(renamed);
        }

        private String first(String in) {
            return steps.a(in);
        }
    }

    /** A call added after the point the execution has reached, which replay alone lets pass. */
    public static class AddedLater {
        private final Steps steps;

        public AddedLater(Steps steps) {
            this.steps = steps;
        }

        @Workflow(name = "sd_wf", version = 1)
        public String run(@InputParam("x") String x) {
            String a = steps.a(x);
            Conductor.external("gate").await(String.class, Duration.ofHours(1));
            steps.c(a);
            return a + steps.b(a);
        }
    }

    /** An if that calls a task. */
    public static class IfV1 {
        private final Steps steps;

        public IfV1(Steps steps) {
            this.steps = steps;
        }

        @Workflow(name = "sd_if", version = 1)
        public String run(@InputParam("x") String x) {
            String region = steps.a(x);
            Conductor.external("gate").await(String.class, Duration.ofHours(1));
            if (region.equals("a:eu")) {
                steps.b(region);
            }
            return region;
        }
    }

    /** The same if, on a renamed variable. */
    public static class IfRenamed {
        private final Steps steps;

        public IfRenamed(Steps steps) {
            this.steps = steps;
        }

        @Workflow(name = "sd_if", version = 1)
        public String run(@InputParam("x") String x) {
            String area = steps.a(x);
            Conductor.external("gate").await(String.class, Duration.ofHours(1));
            if (area.equals("a:eu")) {
                steps.b(area);
            }
            return area;
        }
    }

    /** Another task in the if. */
    public static class IfOtherTask {
        private final Steps steps;

        public IfOtherTask(Steps steps) {
            this.steps = steps;
        }

        @Workflow(name = "sd_if", version = 1)
        public String run(@InputParam("x") String x) {
            String region = steps.a(x);
            Conductor.external("gate").await(String.class, Duration.ofHours(1));
            if (region.equals("a:eu")) {
                steps.c(region);
            }
            return region;
        }
    }

    public static class Unrelated {
        @Workflow(name = "sd_unrelated", version = 1)
        public void run() {}
    }

    private DurableTestEnvironment env;
    private Conductor conductor;

    @BeforeEach
    void start() {
        env = DurableTestEnvironment.inMemoryServer().workflows(Unrelated.class);
        conductor = env.conductor();
    }

    @AfterEach
    void stop() {
        env.close();
    }

    private Workers build(Class<?> type, Map<String, String> settings) {
        return conductor.workflows(type)
                .tasks(new Steps())
                .settings(key -> settings.getOrDefault(key, key.endsWith(".all.pollingInterval") ? "10" : null))
                .init();
    }

    private Workers build(Class<?> type) {
        return build(type, Map.of());
    }

    /** An execution of {@code type} waiting at the gate, with the build that started it stopped. */
    private <T> WorkflowHandle<String> startedOn(Class<T> type, Functions.Fn1<T, String, String> method, String input) {
        try (Workers first = build(type)) {
            WorkflowHandle<String> handle = conductor.start(method, input);
            await(() -> execution(handle).getTasks().stream().anyMatch(t -> "gate".equals(t.getReferenceTaskName())));
            return handle;
        }
    }

    private com.netflix.conductor.common.run.Workflow execution(WorkflowHandle<?> handle) {
        return new WorkflowClient(conductor.client()).getWorkflow(handle.workflowId(), true);
    }

    private static void await(java.util.function.BooleanSupplier condition) {
        long until = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "timed out");
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private String heldReason(WorkflowHandle<?> handle) {
        await(() -> execution(handle).getReasonForIncompletion() != null);
        assertFalse(handle.status().isTerminal());
        return execution(handle).getReasonForIncompletion();
    }

    private Object graphOf(WorkflowHandle<?> handle) {
        Map<?, ?> meta = (Map<?, ?>) execution(handle).getWorkflowDefinition().getMetadata().get("native");
        return meta.get("graph");
    }

    @Test
    void anExecutionKeepsTheDefinitionItStartedWith() {
        WorkflowHandle<String> old = startedOn(V1.class, V1::run, "x");
        Object started = graphOf(old);
        assertEquals(List.of("sd_a", "gate", "sd_b"), refs(started));
        try (Workers second = build(AddedLater.class)) {
            WorkflowHandle<String> fresh = conductor.start(AddedLater::run, "x");
            assertEquals(List.of("sd_a", "gate", "sd_c", "sd_b"), refs(graphOf(fresh)));
            assertEquals(started, graphOf(old));
            assertNotEquals(graphOf(fresh), graphOf(old));
        }
    }

    private static List<Object> refs(Object graph) {
        return ((List<?>) graph).stream().<Object>map(e -> ((Map<?, ?>) e).get("taskReferenceName")).toList();
    }

    @Test
    void changedCodeHoldsTheExecutionUntilTheBuildItStartedOnIsBack() {
        WorkflowHandle<String> handle = startedOn(V1.class, V1::run, "x");
        try (Workers second = build(AddedLater.class)) {
            handle.completeTask("gate", "go", WAIT);
            String reason = heldReason(handle);
            assertTrue(reason.contains("differs from the definition this execution started with"), reason);
            assertTrue(reason.contains("the definition has sd_b [SIMPLE]"), reason);
            assertTrue(reason.contains("the code has sd_c [SIMPLE]"), reason);
            assertTrue(reason.contains("AddedLater.run:"), reason);
        }
        try (Workers first = build(V1.class)) {
            assertEquals("a:xb", handle.result(WAIT));
        }
    }

    @Test
    void codeWithTheSameCallsContinues() {
        WorkflowHandle<String> handle = startedOn(V1.class, V1::run, "x");
        try (Workers second = build(SameCalls.class)) {
            handle.completeTask("gate", "go", WAIT);
            assertEquals("a:xb", handle.result(WAIT));
        }
    }

    @Test
    void aRenamedVariableInAnIfContinues() {
        WorkflowHandle<String> handle = startedOn(IfV1.class, IfV1::run, "eu");
        try (Workers second = build(IfRenamed.class)) {
            handle.completeTask("gate", "go", WAIT);
            assertEquals("a:eu", handle.result(WAIT));
        }
    }

    @Test
    void aChangeInAnArmTheExecutionDoesNotTakeIsFoundToo() {
        WorkflowHandle<String> handle = startedOn(IfV1.class, IfV1::run, "us");
        try (Workers second = build(IfOtherTask.class)) {
            handle.completeTask("gate", "go", WAIT);
            String reason = heldReason(handle);
            assertTrue(reason.contains("sd_b") && reason.contains("sd_c") && reason.contains("in case"), reason);
        }
    }

    @Test
    void withStrictDefinitionOffReplayDecides() {
        WorkflowHandle<String> handle = startedOn(V1.class, V1::run, "x");
        try (Workers second = build(AddedLater.class, Map.of("conductor.workflow.sd_wf.strictDefinition", "false"))) {
            handle.completeTask("gate", "go", WAIT);
            assertEquals("a:xb", handle.result(WAIT));
            assertTrue(execution(handle).getTasks().stream().anyMatch(t -> "sd_c".equals(t.getReferenceTaskName())));
        }
    }
}
