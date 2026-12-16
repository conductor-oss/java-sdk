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
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Json;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.ConductorClientRequest;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;
import com.netflix.conductor.sdk.workflow.task.WorkflowInstanceIdInputParam;

import tools.jackson.core.type.TypeReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test environment behaves as a server does, on both engines. */
class TestEnvironmentTest {

    public static class Kid {
        @Workflow(name = "te_kid")
        public String run(@InputParam("x") String x) {
            if (x.isEmpty()) {
                throw new IllegalArgumentException("empty");
            }
            return "kid(" + x + ")";
        }
    }

    public static class Parent {
        @Workflow(name = "te_parent")
        public String run(@InputParam("x") String x) {
            try {
                return Conductor.child(Kid::run, x);
            } catch (TaskFailure e) {
                return "fallback: " + e.getReason();
            }
        }
    }

    public static class Charges {
        @Workflow(name = "te_charges")
        public String run(@InputParam("x") String x) {
            String a = Conductor.task("te_charge").ref("charge_eu").input("x", x).as(String.class);
            String b = Conductor.task("te_charge").ref("charge_eu").input("x", x).as(String.class);
            return a + "+" + b;
        }
    }

    public static class Slow {
        static volatile java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(0);

        @WorkerTask(value = "te_slow", responseTimeoutSeconds = 60)
        public String slow(@InputParam("x") String x) {
            try {
                held.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "slow(" + x + ")";
        }
    }

    public static class UsesSlow {
        private final Slow slow;

        public UsesSlow(Slow slow) {
            this.slow = slow;
        }

        @Workflow(name = "te_uses_slow")
        public String run(@InputParam("x") String x) {
            return slow.slow(x);
        }
    }

    public static class Gate {
        private boolean open;

        @Signal
        public void open() {
            open = true;
        }

        @Workflow(name = "te_gate")
        public String run(@InputParam("x") String x) {
            return Conductor.awaitCondition(() -> open, java.time.Duration.ofMinutes(1)) ? "opened" : "timed out";
        }
    }

    public static class Whose {
        @WorkerTask("te_whose")
        public String whose(@WorkflowInstanceIdInputParam String workflowId, @InputParam("x") String x) {
            return x + "@" + workflowId;
        }

        @Workflow(name = "te_whose_run")
        public String run(@InputParam("x") String x) {
            return Conductor.task("te_whose").input("x", x).as(String.class);
        }
    }

    public static class CallsWhose {
        private final Whose whose;

        public CallsWhose(Whose whose) {
            this.whose = whose;
        }

        @Workflow(name = "te_calls_whose")
        public String run(@InputParam("x") String x) {
            return whose.whose(null, x);
        }
    }

    @Test
    void aTaskParameterMarkedForTheWorkflowIdGetsTheExecutionsIdOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Whose.class, CallsWhose.class).tasks(new Whose());
                TestRun<String> byName = env.start(Whose::run, "a");
                assertEquals("a@" + byName.workflowId(), byName.result());

                // called on the task's stub: the id is not sent as input, the worker fills it
                TestRun<String> byStub = env.start(CallsWhose::run, "b");
                assertEquals("b@" + byStub.workflowId(), byStub.result());
                assertEquals(java.util.Map.of("x", "b"), byStub.inputOf("te_whose"));
            }
        }
    }

    @Test
    void aChildThatFailsReachesTheParentAsATaskFailureOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Parent.class, Kid.class);
                assertEquals("kid(a)", env.start(Parent::run, "a").result());
                assertEquals("fallback: IllegalArgumentException: empty", env.start(Parent::run, "").result());
            }
        }
    }

    @Test
    void aStubForTheReferenceNameInTheCodeAnswersEveryCallOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Charges.class);
                env.task("charge_eu").answer(input -> "eu-" + input.get("x"));
                assertEquals("eu-1+eu-1", env.start(Charges::run, "1").result());
            }
        }
    }

    @Test
    void inMemoryASignalAfterTheRunHasRunIsRefusedNotDropped() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(Gate.class);
            TestRun<String> run = env.start(Gate::run, "x");
            assertEquals("timed out", run.result());
            assertThrows(IllegalStateException.class, () -> run.signal(Gate::open));

            TestRun<String> signalled = env.start(Gate::run, "x");
            String id = signalled.workflowId(); // does not run it
            signalled.signal(Gate::open);
            assertEquals("opened", signalled.result());
            assertEquals(id, signalled.workflowId());
        }
    }

    // ── DurableReplay breaking-change detection ───────────────────────────────

    public static class ReplayTasks {
        @WorkerTask("rp_a")
        public String a(@InputParam("x") String x) { return "a:" + x; }

        @WorkerTask("rp_b")
        public String b(@InputParam("x") String x) { return "b:" + x; }

        @WorkerTask("rp_c")
        public String c(@InputParam("x") String x) { return "c:" + x; }
    }

    public static class ReplayV1 {
        private final ReplayTasks tasks;
        public ReplayV1(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_wf", version = 1)
        public String run(@InputParam("x") String x) {
            return tasks.b(tasks.a(x));
        }
    }

    /** Breaking: new task inserted before the recorded sequence. */
    public static class ReplayV2Insert {
        private final ReplayTasks tasks;
        public ReplayV2Insert(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_wf", version = 1)
        public String run(@InputParam("x") String x) {
            tasks.c(x);
            return tasks.b(tasks.a(x));
        }
    }

    /** Breaking: first task removed. */
    public static class ReplayV2Remove {
        private final ReplayTasks tasks;
        public ReplayV2Remove(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_wf", version = 1)
        public String run(@InputParam("x") String x) {
            return tasks.b(x);
        }
    }

    /** Safe: local variable renamed — replay must still pass. */
    public static class ReplayV2Rename {
        private final ReplayTasks tasks;
        public ReplayV2Rename(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_wf", version = 1)
        public String run(@InputParam("x") String x) {
            String resultOfA = tasks.a(x);   // was 'a', now 'resultOfA'
            return tasks.b(resultOfA);
        }
    }

    /** Breaking: version bumped, same code; no host of version 1 is left for executions recorded on it. */
    public static class ReplayV2Bumped {
        private final ReplayTasks tasks;
        public ReplayV2Bumped(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_wf", version = 2)
        public String run(@InputParam("x") String x) {
            return tasks.b(tasks.a(x));
        }
    }

    private static void replayAlone(Class<?> type, Path exec) {
        System.setProperty("conductor.workflow.all.strictDefinition", "false");
        try {
            DurableReplay.assertCompatible(type, exec);
        } finally {
            System.clearProperty("conductor.workflow.all.strictDefinition");
        }
    }

    @Test
    void aClassWithoutTheRecordedVersionIsDetectedAsABreakingChange() throws IOException {
        Path exec = recordV1Execution();
        AssertionError e = assertThrows(AssertionError.class,
            () -> DurableReplay.assertCompatible(ReplayV2Bumped.class, exec));
        assertTrue(e.getMessage().contains("ReplayV2Bumped has no @Workflow rp_wf version 1"), e.getMessage());
    }

    @Test
    void theRecordedVersionReplaysAgainstTheClassThatRecordedIt() throws IOException {
        Path exec = recordV1Execution();
        assertDoesNotThrow(() -> DurableReplay.assertCompatible(ReplayV1.class, exec));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aRecordingWithoutAVersionIsMatchedByNameAlone() throws IOException {
        Path exec = recordV1Execution();
        Map<String, Object> json = Json.MAPPER.readValue(Files.readString(exec), Map.class);
        ((Map<String, Object>) json.get("workflowDefinition")).remove("version");
        Files.writeString(exec, Json.MAPPER.writeValueAsString(json));
        assertDoesNotThrow(() -> DurableReplay.assertCompatible(ReplayV1.class, exec));
    }

    @Test
    void insertingATaskBeforeExistingOnesIsDetectedAsABreakingChange() throws IOException {
        Path exec = recordV1Execution();
        assertThrows(AssertionError.class,
            () -> DurableReplay.assertCompatible(ReplayV2Insert.class, exec));
    }

    @Test
    void removingATaskIsDetectedAsABreakingChange() throws IOException {
        Path exec = recordV1Execution();
        AssertionError e = assertThrows(AssertionError.class,
            () -> replayAlone(ReplayV2Remove.class, exec));
        assertTrue(e.getMessage().contains("which already returned"), e.getMessage());
    }

    @Test
    void renamingALocalVariableIsCompatibleAndDoesNotBreakReplay() throws IOException {
        Path exec = recordV1Execution();
        assertDoesNotThrow(() -> DurableReplay.assertCompatible(ReplayV2Rename.class, exec));
    }

    // These are about replay alone, as it is for an execution with no definition to compare the code
    // with, or with strictDefinition=false: StartedDefinitionTest has the comparison.
    // Replay matches a call by lane, task name and how many calls of that name came before it.
    // It never compares inputs. These tests pin that rule: if replay starts comparing inputs, or
    // matching calls of different tasks by position, they fail, and determinism.md (rule 7)
    // needs updating with them.

    public static class ReplaySameTaskTwice {
        private final ReplayTasks tasks;
        public ReplaySameTaskTwice(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_order_wf", version = 1)
        public String run(@InputParam("x") String x) {
            String first = tasks.a("one");
            String second = tasks.a("two");
            return first + "," + second;
        }
    }

    /** The two calls of rp_a swapped: each gets the other's recorded result. */
    public static class ReplaySameTaskSwapped {
        static String first;
        static String second;
        private final ReplayTasks tasks;
        public ReplaySameTaskSwapped(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_order_wf", version = 1)
        public String run(@InputParam("x") String x) {
            second = tasks.a("two");
            first = tasks.a("one");
            return first + "," + second;
        }
    }

    /** The first call's input changed: it gets the result recorded for the old input. */
    public static class ReplaySameTaskNewInput {
        static String first;
        static String second;
        private final ReplayTasks tasks;
        public ReplaySameTaskNewInput(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_order_wf", version = 1)
        public String run(@InputParam("x") String x) {
            first = tasks.a("changed");
            second = tasks.a("two");
            return first + "," + second;
        }
    }

    /** rp_a and rp_b swapped: each keeps its own recorded result, matched by name. */
    public static class ReplayV2Reordered {
        static String a;
        static String b;
        private final ReplayTasks tasks;
        public ReplayV2Reordered(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_wf", version = 1)
        public String run(@InputParam("x") String x) {
            b = tasks.b(x);
            a = tasks.a(x);
            return b;
        }
    }

    /** The first call removed, and rp_a called again at the end: each call takes the result before its own. */
    public static class ReplaySameTaskFirstRemoved {
        static String second;
        static String third;
        private final ReplayTasks tasks;
        public ReplaySameTaskFirstRemoved(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_order_wf", version = 1)
        public String run(@InputParam("x") String x) {
            second = tasks.a("two");
            third = tasks.a("three");
            return second + "," + third;
        }
    }

    /** The first call removed, and rp_b called at the end: the recording has no rp_b. */
    public static class ReplaySameTaskFirstRemovedThenOtherTask {
        private final ReplayTasks tasks;
        public ReplaySameTaskFirstRemovedThenOtherTask(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_order_wf", version = 1)
        public String run(@InputParam("x") String x) {
            String second = tasks.a("two");
            return second + "," + tasks.b("three");
        }
    }

    /** A call of rp_a added between the two: the last call has no recording left. */
    public static class ReplaySameTaskCallAdded {
        private final ReplayTasks tasks;
        public ReplaySameTaskCallAdded(ReplayTasks tasks) { this.tasks = tasks; }

        @Workflow(name = "rp_order_wf", version = 1)
        public String run(@InputParam("x") String x) {
            String first = tasks.a("one");
            tasks.a("added");
            return first + "," + tasks.a("two");
        }
    }

    @Test
    void removingACallWhenItsTaskIsCalledAgainReplaysWithEachLaterCallGettingTheResultBeforeIt() throws IOException {
        Path exec = recordSameTaskTwiceExecution();
        assertDoesNotThrow(() -> DurableReplay.assertCompatible(ReplaySameTaskFirstRemoved.class, exec));
        assertEquals("a:one", ReplaySameTaskFirstRemoved.second);
        assertEquals("a:two", ReplaySameTaskFirstRemoved.third);
    }

    @Test
    void removingACallWhenAnotherTaskIsCalledInItsPlaceIsDetectedAsABreakingChange() throws IOException {
        Path exec = recordSameTaskTwiceExecution();
        AssertionError e = assertThrows(AssertionError.class,
            () -> replayAlone(ReplaySameTaskFirstRemovedThenOtherTask.class, exec));
        assertTrue(e.getMessage().contains("calls rp_b"), e.getMessage());
    }

    @Test
    void addingACallOfATaskBetweenItsRecordedCallsIsDetectedAsABreakingChange() throws IOException {
        Path exec = recordSameTaskTwiceExecution();
        AssertionError e = assertThrows(AssertionError.class,
            () -> replayAlone(ReplaySameTaskCallAdded.class, exec));
        assertTrue(e.getMessage().contains("calls rp_a"), e.getMessage());
    }

    @Test
    void swappingTwoCallsOfTheSameTaskReplaysWithEachGettingTheOthersResult() throws IOException {
        Path exec = recordSameTaskTwiceExecution();
        assertDoesNotThrow(() -> DurableReplay.assertCompatible(ReplaySameTaskSwapped.class, exec));
        assertEquals("a:two", ReplaySameTaskSwapped.first);
        assertEquals("a:one", ReplaySameTaskSwapped.second);
    }

    @Test
    void changingACallsInputReplaysWithTheResultRecordedForTheOldInput() throws IOException {
        Path exec = recordSameTaskTwiceExecution();
        assertDoesNotThrow(() -> DurableReplay.assertCompatible(ReplaySameTaskNewInput.class, exec));
        assertEquals("a:one", ReplaySameTaskNewInput.first);
        assertEquals("a:two", ReplaySameTaskNewInput.second);
    }

    @Test
    void reorderingCallsOfDifferentTasksReplaysWithEachKeepingItsResult() throws IOException {
        Path exec = recordV1Execution();
        assertDoesNotThrow(() -> replayAlone(ReplayV2Reordered.class, exec));
        assertEquals("a:hi", ReplayV2Reordered.a);
        assertEquals("b:a:hi", ReplayV2Reordered.b);
    }

    private static Path recordSameTaskTwiceExecution() throws IOException {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(ReplaySameTaskTwice.class).tasks(new ReplayTasks());
            var run = env.start(ReplaySameTaskTwice::run, "hi");
            run.result();
            return export(env, run.workflowId());
        }
    }

    private static Path export(DurableTestEnvironment env, String workflowId) throws IOException {
        ConductorClient client = ConductorClient.builder().basePath(env.server().url()).build();
        try {
            var resp = client.execute(
                ConductorClientRequest.builder()
                    .method(ConductorClientRequest.Method.GET)
                    .path("/workflow/" + workflowId)
                    .addQueryParam("includeTasks", true)
                    .build(),
                new TypeReference<Map<String, Object>>() {});
            Path file = Files.createTempFile("rp-exec-", ".json");
            file.toFile().deleteOnExit();
            Files.writeString(file, Json.MAPPER.writeValueAsString(resp.getData()));
            return file;
        } finally {
            client.shutdown();
        }
    }

    private static Path recordV1Execution() throws IOException {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(ReplayV1.class).tasks(new ReplayTasks());
            var run = env.start(ReplayV1::run, "hi");
            run.result();
            return export(env, run.workflowId());
        }
    }

    @Test
    void whatACutOffHostHoldsIsTakenOverWhenItsLeaseRunsOut() {
        Slow.held = new java.util.concurrent.CountDownLatch(1);
        try (DurableTestEnvironment env =
                DurableTestEnvironment.inMemoryServer().hosts(2).workflows(UsesSlow.class).tasks(new Slow())) {
            env.host(1).kill(); // host-0 alone takes the task
            InMemoryServer server = env.server();
            TestRun<String> run = env.start(UsesSlow::run, "a");
            long until = System.currentTimeMillis() + 10_000;
            while (server.call(() -> server.engine.runs.get(run.workflowId()).rows.stream()
                    .noneMatch(r -> r.ref.equals("te_slow") && "IN_PROGRESS".equals(r.status)))) {
                assertTrue(System.currentTimeMillis() < until, "host-0 took the task");
                Thread.onSpinWait();
            }
            env.host(0).partition(); // it holds the task and cannot answer
            env.host(1).start();
            Slow.held.countDown();

            // the task's 60 s response timeout ran out in the server's time, and host-1 ran it
            assertEquals("slow(a)", run.result());
            env.host(0).heal();
        }
    }
}
