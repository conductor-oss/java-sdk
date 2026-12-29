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
package plainbranches;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.NonDeterminismException;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.CodeReader;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plain Java ifs, switches and loops are code (02-protocol.md §9): they have no task of their own,
 * no loop tag and no preview, in the definition read from the code and in a run, which holds the
 * calls the code made, in order. A replay matches those calls, so a call that differs is a
 * divergence. Outside the SDK's packages, as application code is.
 */
@SuppressWarnings("unchecked")
class PlainBranchesTest {

    public static class Tasks {
        @WorkerTask("pb_a")
        public String a(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("pb_b")
        public String b(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("pb_done")
        public String done(@InputParam("x") String x) {
            return x;
        }
    }

    public static class IfElse {
        private final Tasks tasks;

        public IfElse(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_if_else")
        public String run(@InputParam("route") String route) {
            if (route.equals("a")) {
                tasks.a("x");
            } else {
                tasks.b("y");
            }
            return tasks.done("z");
        }
    }

    public static class IfOnly {
        private final Tasks tasks;

        public IfOnly(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_if_only")
        public String run(@InputParam("route") String route) {
            if (route.equals("a")) {
                tasks.a("x");
            }
            return tasks.done("z");
        }
    }

    public static class Kinds {
        private final Tasks tasks;

        public Kinds(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_kinds")
        public String run(@InputParam("kind") String kind) {
            switch (kind) {
                case "odd" -> tasks.a("o");
                case "even", "zero" -> tasks.b("e");
                default -> {}
            }
            return tasks.done("z");
        }
    }

    public enum Speed {
        FAST,
        SLOW,
        NONE
    }

    public static class Speeds {
        private final Tasks tasks;

        public Speeds(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_speeds")
        public String run(@InputParam("speed") Speed speed) {
            switch (speed) {
                case FAST:
                    tasks.a("f");
                    break;
                case SLOW:
                    tasks.b("s");
                    break;
                default:
                    break;
            }
            return tasks.done("z");
        }
    }

    public static class Loops {
        private final Tasks tasks;

        public Loops(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_loops")
        public String run(@InputParam("routes") List<String> routes) {
            for (String route : routes) {
                if (route.equals("a")) {
                    tasks.a(route);
                }
            }
            int i = 0;
            while (i < 2) {
                tasks.b("w" + i);
                i++;
            }
            do {
                tasks.done("d" + i);
                i--;
            } while (i > 0);
            return "ok";
        }
    }

    public static class Conditions {
        private final Tasks tasks;

        public Conditions(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_conditions")
        public String run(@InputParam("route") String route) {
            if (route == null) {
                return "none"; // a guard without a call: what runs after it is its false arm
            }
            if (route.length() > 3 && route.startsWith("x")) {
                tasks.a("and");
            }
            if (route.isEmpty() || route.startsWith("y")) {
                tasks.b("or");
            }
            return tasks.done("z");
        }
    }

    public static class Tail {
        private final Tasks tasks;

        public Tail(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_tail")
        public String run(@InputParam("route") String route) {
            tasks.a("first");
            if (route.equals("x")) {
                tasks.b("only when x");
            }
            return "ok";
        }
    }

    public static class LoopInArm {
        private final Tasks tasks;

        public LoopInArm(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_loop_in_arm")
        public String run(@InputParam("route") String route) {
            if (route.equals("a")) {
                for (int i = 0; i < 2; i++) {
                    tasks.a("x" + i);
                }
            }
            return "ok";
        }
    }

    // ------------------------------------------------------------------ the definition

    private static WorkflowSpec spec(Class<?> type) {
        return WorkflowSpec.of(type).get(0);
    }

    private static List<String> refs(List<Map<String, Object>> entries) {
        return entries.stream().map(e -> String.valueOf(e.get("taskReferenceName"))).toList();
    }

    /** No SWITCH, no DO_WHILE, no loop tag, no preview, at any depth. */
    private static void assertPlain(List<Map<String, Object>> entries) {
        for (Map<String, Object> e : entries) {
            assertTrue(!"SWITCH".equals(e.get("type")) && !"DO_WHILE".equals(e.get("type")), String.valueOf(e));
            Map<String, Object> md = metadata(e);
            assertTrue(md == null || (md.get("loops") == null && md.get("preview") == null && md.get("previewAfter") == null),
                    String.valueOf(e));
        }
    }

    @Test
    void plainIfsSwitchesAndLoopsAreCodeTheDefinitionHasTheirCallsInOrder() {
        Map<Class<?>, List<String>> calls = new LinkedHashMap<>();
        calls.put(IfElse.class, List.of("pb_a", "pb_b", "pb_done"));
        calls.put(IfOnly.class, List.of("pb_a", "pb_done"));
        calls.put(Kinds.class, List.of("pb_a", "pb_b", "pb_done"));
        calls.put(Speeds.class, List.of("pb_a", "pb_b", "pb_done"));
        calls.put(Loops.class, List.of("pb_a", "pb_b", "pb_done"));
        calls.put(Conditions.class, List.of("pb_a", "pb_b", "pb_done"));
        calls.forEach((type, want) -> {
            List<Map<String, Object>> entries = Replayer.discover(spec(type));
            assertEquals(want, refs(entries), type.getSimpleName());
            assertPlain(entries);
        });
    }

    // ------------------------------------------------------------------ executions

    private static Execution execution(Map<String, Object> input, List<Map<String, Object>> defTasks,
                                       List<Map<String, Object>> tasks, Map<String, Object> bootstrap) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", input);
        json.put("workflowDefinition", Map.of("name", "pb", "tasks", defTasks));
        json.put("tasks", tasks);
        json.put("nativeState", Map.of("bootstrap", bootstrap));
        return new Execution(json);
    }

    /**
     * A marker of continuation {@code n} of the main lane, applied {@code step}-th; its lane and
     * number go on the task's entry ({@link #done}), as the server keeps them.
     */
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

    private static Map<String, Object> taskEntry(String ref, String name, Map<String, Object> continuation) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", name);
        e.put("taskReferenceName", ref);
        e.put("type", "SIMPLE");
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("lane", "main");
        if (continuation != null) {
            md.put("continuation", continuation);
        }
        e.put("metadata", md);
        return e;
    }

    private static Map<String, Object> done(String ref, String type, int seq, Map<String, Object> output, Map<String, Object> continuation) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("taskId", "id-" + ref);
        t.put("referenceTaskName", ref);
        t.put("taskType", type);
        t.put("status", "COMPLETED");
        t.put("seq", seq);
        t.put("outputData", output);
        t.put("workflowTask", continuation == null
                ? Map.of("type", type)
                : Map.of("type", type, "metadata",
                        Map.of("lane", continuation.get("lane"), "continuation", continuation.get("n"))));
        if (continuation != null) {
            t.put("continuation", continuation);
        }
        return t;
    }

    private static Replayer.Outcome first(Class<?> type, Map<String, Object> input) {
        WorkflowSpec spec = spec(type);
        return new Replayer(spec, spec.newInstance(), execution(input, List.of(), List.of(), marker(1, "LEASED", 0)))
                .process("main", 1);
    }

    private static List<Map<String, Object>> fragment(Replayer.Outcome out) {
        return (List<Map<String, Object>>) out.output.get("fragment");
    }

    private static Map<String, Object> metadata(Map<String, Object> entry) {
        return (Map<String, Object>) entry.get("metadata");
    }

    @Test
    void aRunHasTheCallsOfTheArmTakenAndNothingOfTheOthers() {
        List<Map<String, Object>> fragment = fragment(first(IfElse.class, Map.of("route", "a")));
        assertEquals(List.of("pb_a"), refs(fragment), "the code paused at the call in the arm it took");
        assertEquals(2, metadata(fragment.get(0)).get("continuation"));
        assertEquals("main", metadata(fragment.get(0)).get("lane"));
        assertPlain(fragment);
        assertEquals(List.of("pb_done"), refs(fragment(first(IfOnly.class, Map.of("route", "b")))));
        assertEquals(List.of("pb_done"), refs(fragment(first(Kinds.class, Map.of("kind", "prime")))));
        assertEquals(List.of("pb_b"), refs(fragment(first(Speeds.class, Map.of("speed", "SLOW")))));
    }

    /** The line of this file that contains the text: the source line a message should name. */
    private static int lineOf(String text) throws Exception {
        List<String> lines = Files.readAllLines(Path.of("src/test/java/plainbranches/PlainBranchesTest.java"));
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(text)) {
                return i + 1;
            }
        }
        throw new AssertionError("no line contains " + text);
    }

    @Test
    void anotherArmThanTheRecordedOneIsADivergenceAtTheCallThatDiffers() throws Exception {
        // recorded when the if took its else arm: pb_b ran; the code now takes the true arm, pb_a
        Execution exec = execution(Map.of("route", "a"),
                List.of(taskEntry("pb_b", "pb_b", Map.of("lane", "main", "n", 2))),
                List.of(done("pb_b", "pb_b", 1, Map.of("result", "y"), marker(2, "LEASED", 0))),
                marker(1, "APPLIED", 1));
        WorkflowSpec spec = spec(IfElse.class);
        NonDeterminismException e = assertThrows(NonDeterminismException.class,
                () -> new Replayer(spec, spec.newInstance(), exec).process(null, 0));
        assertTrue(e.getMessage().contains("PlainBranchesTest$IfElse.run:" + lineOf("tasks.a(\"x\");")), e.getMessage());
        assertTrue(e.getMessage().contains("it calls pb_a, but the recording has pb_b"), e.getMessage());
    }

    @Test
    void aRecordedCallInAnArmReplaysAndTheCodeContinuesAfterIt() {
        Execution exec = execution(Map.of("route", "a"),
                List.of(taskEntry("pb_a", "pb_a", Map.of("lane", "main", "n", 2))),
                List.of(done("pb_a", "pb_a", 1, Map.of("result", "x"), marker(2, "LEASED", 0))),
                marker(1, "APPLIED", 1));
        WorkflowSpec spec = spec(IfElse.class);
        Replayer.Outcome out = assertDoesNotThrow(() -> new Replayer(spec, spec.newInstance(), exec).process("main", 2));
        List<Map<String, Object>> fragment = fragment(out);
        assertEquals(List.of("pb_done"), refs(fragment));
        assertNull(metadata(fragment.get(0)).get("after"));
    }

    // ------------------------------------------------------------------ an if is not a step of the recording, a call is

    public static class Flagged {
        private final Tasks tasks;

        public Flagged(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_flagged")
        public String run(@InputParam("score") Integer score) {
            boolean flagged = score > 50;
            if (flagged) {
                tasks.a("x");
            }
            return tasks.done("z");
        }
    }

    /** {@link Flagged} after its local variable was renamed: the if is now named if_risky. */
    public static class Renamed {
        private final Tasks tasks;

        public Renamed(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_flagged")
        public String run(@InputParam("score") Integer score) {
            boolean risky = score > 50;
            if (risky) {
                tasks.a("x");
            }
            return tasks.done("z");
        }
    }

    /** {@link Flagged} with the if removed: the same calls. */
    public static class WithoutTheIf {
        private final Tasks tasks;

        public WithoutTheIf(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_flagged")
        public String run(@InputParam("score") Integer score) {
            tasks.a("x");
            return tasks.done("z");
        }
    }

    /** {@link Renamed} with the condition turned around: with score 80 it no longer calls pb_a. */
    public static class TurnedAround {
        private final Tasks tasks;

        public TurnedAround(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_flagged")
        public String run(@InputParam("score") Integer score) {
            boolean risky = score <= 50;
            if (risky) {
                tasks.a("x");
            }
            return tasks.done("z");
        }
    }

    public static class WithSwitchOn {
        private final Tasks tasks;

        public WithSwitchOn(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_switch_on")
        public String run(@InputParam("route") String route) {
            Conductor.switchOn("route", route).when("a", () -> tasks.a("x")).otherwise(() -> tasks.b("y")).get();
            return tasks.done("z");
        }
    }

    /** {@link WithSwitchOn} with the switchOn removed: the same calls. */
    public static class WithoutSwitchOn {
        private final Tasks tasks;

        public WithoutSwitchOn(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_switch_on")
        public String run(@InputParam("route") String route) {
            tasks.a("x");
            return tasks.done("z");
        }
    }

    /** What {@code type} recorded in its first continuation, a decision {@code decision} that took {@code taken}, once pb_a finished. */
    private static Execution afterAIn(Class<?> type, Map<String, Object> input, String decision, String taken) {
        List<Map<String, Object>> recorded = fragment(first(type, input));
        assertEquals(List.of(decision), refs(recorded));
        return execution(input, recorded,
                List.of(done(decision, "SWITCH", 1, Map.of("selectedCase", taken), null),
                        done("pb_a", "pb_a", 2, Map.of("result", "x"), marker(2, "LEASED", 0))),
                marker(1, "APPLIED", 1));
    }

    /** What {@link Flagged} recorded with score 80: pb_a, in the if's arm, finished. */
    private static Execution flaggedAfterA() {
        List<Map<String, Object>> recorded = fragment(first(Flagged.class, Map.of("score", 80)));
        assertEquals(List.of("pb_a"), refs(recorded));
        return execution(Map.of("score", 80), recorded,
                List.of(done("pb_a", "pb_a", 1, Map.of("result", "x"), marker(2, "LEASED", 0))),
                marker(1, "APPLIED", 1));
    }

    @Test
    void aRenamedConditionChangesNothing() {
        WorkflowSpec spec = spec(Renamed.class);
        Replayer.Outcome out = new Replayer(spec, spec.newInstance(), flaggedAfterA()).process("main", 2);
        List<Map<String, Object>> fragment = fragment(out);
        assertEquals(List.of("pb_done"), refs(fragment));
        assertNull(metadata(fragment.get(0)).get("after"));
    }

    @Test
    void anIfTheCodeNoLongerHasIsNotADivergence() {
        WorkflowSpec spec = spec(WithoutTheIf.class);
        Replayer.Outcome out = new Replayer(spec, spec.newInstance(), flaggedAfterA()).process("main", 2);
        assertEquals(List.of("pb_done"), refs(fragment(out)));
    }

    @Test
    void anIfThatNowTakesAnotherArmIsADivergenceAtTheCallThatDiffers() {
        WorkflowSpec spec = spec(TurnedAround.class);
        NonDeterminismException e = assertThrows(NonDeterminismException.class,
                () -> new Replayer(spec, spec.newInstance(), flaggedAfterA()).process(null, 0));
        assertTrue(e.getMessage().contains("it calls pb_done, but the recording has pb_a"), e.getMessage());
    }

    @Test
    void aSwitchOnTheCodeNoLongerHasIsStillADivergence() {
        Execution recorded = afterAIn(WithSwitchOn.class, Map.of("route", "a"), "route", "a");
        WorkflowSpec spec = spec(WithoutSwitchOn.class);
        NonDeterminismException e = assertThrows(NonDeterminismException.class,
                () -> new Replayer(spec, spec.newInstance(), recorded).process(null, 0));
        assertTrue(e.getMessage().contains("the recording has route, which the code no longer reaches."), e.getMessage());
        assertTrue(e.getMessage().contains(" Deploy a build that agrees with the recording;"), e.getMessage());
    }

    @Test
    void anIfAfterTheLastCallLeavesNothingWhenTheCodeReturns() {
        Execution exec = execution(Map.of("route", "y"),
                List.of(taskEntry("pb_a", "pb_a", Map.of("lane", "main", "n", 2))),
                List.of(done("pb_a", "pb_a", 1, Map.of("result", "x"), marker(2, "LEASED", 0))),
                marker(1, "APPLIED", 1));
        WorkflowSpec spec = spec(Tail.class);
        Replayer.Outcome out = new Replayer(spec, spec.newInstance(), exec).process("main", 2);
        assertEquals(true, out.output.get("done"));
        assertEquals(List.of(), refs(fragment(out)));
    }

    @Test
    void aCallInAJavaLoopInAnArmHasNoLoopTag() {
        List<Map<String, Object>> fragment = fragment(first(LoopInArm.class, Map.of("route", "a")));
        assertEquals(List.of("pb_a"), refs(fragment));
        assertPlain(fragment);
    }

    @Test
    void aCallInAJavaLoopIsNumberedByItsPassAndHasNoLoopTag() {
        Execution exec = execution(Map.of("routes", List.of("a", "a")),
                List.of(taskEntry("pb_a", "pb_a", Map.of("lane", "main", "n", 2))),
                List.of(done("pb_a", "pb_a", 1, Map.of("result", "a"), marker(2, "LEASED", 0))),
                marker(1, "APPLIED", 1));
        WorkflowSpec spec = spec(Loops.class);
        List<Map<String, Object>> fragment = fragment(new Replayer(spec, spec.newInstance(), exec).process("main", 2));
        assertEquals(List.of("pb_a_2"), refs(fragment));
        assertPlain(fragment);
    }

    // ------------------------------------------------------------------ in memory

    @Test
    void inMemoryAWorkflowTakingTaskClassesCallsTheRegisteredTaskObjects() {
        Tasks tasks = Mockito.mock(Tasks.class);
        Mockito.when(tasks.b("y")).thenReturn("from b");
        Mockito.when(tasks.done("z")).thenReturn("finished");
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(IfElse.class).tasks(tasks);
            TestRun<String> run = env.start(IfElse::run, "b");
            assertEquals("finished", run.result());
            assertEquals(List.of("pb_b", "pb_done"), run.ranTasks());
            Mockito.verify(tasks, Mockito.never()).a(ArgumentMatchers.anyString());
        }
    }

    @Test
    void inMemoryAFactoryGivesTheWorkflowTaskStubsFromConductorStub() {
        Tasks tasks = Mockito.mock(Tasks.class);
        Mockito.when(tasks.done("z")).thenReturn("finished");
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(IfElse.class, () -> new IfElse(Conductor.stub(Tasks.class))).tasks(tasks);
            assertEquals("finished", env.start(IfElse::run, "a").result());
            Mockito.verify(tasks).a("x");
        }
    }

    // ------------------------------------------------------------------ Thread.sleep

    public static class Sleepy {
        private final Tasks tasks;

        public Sleepy(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_sleepy")
        public String run(@InputParam("x") String x) throws InterruptedException {
            Thread.sleep(10); // SLEEP_DIRECT
            nap();
            Conductor.async(() -> {
                pause(); // SLEEP_LAMBDA_CALL
                return tasks.a(x);
            });
            return tasks.done(x);
        }

        private static void nap() throws InterruptedException {
            Thread.sleep(10); // SLEEP_HELPER
        }

        private static void pause() {
            try {
                Thread.sleep(10); // SLEEP_LAMBDA
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void everyThreadSleepTheWorkflowCanReachIsFoundWithItsLine() throws Exception {
        List<String> source = Files.readAllLines(
                Path.of("src/test/java/plainbranches/PlainBranchesTest.java"));
        Function<String, Integer> line = mark -> {
            for (int i = 0; i < source.size(); i++) {
                if (source.get(i).trim().endsWith("// " + mark)) {
                    return i + 1;
                }
            }
            throw new AssertionError(mark);
        };
        List<String> sites = CodeReader.threadSleeps(
                Sleepy.class.getMethod("run", String.class));
        assertEquals(List.of(
                        "PlainBranchesTest$Sleepy.run:" + line.apply("SLEEP_DIRECT"),
                        "PlainBranchesTest$Sleepy.nap:" + line.apply("SLEEP_HELPER"),
                        "PlainBranchesTest$Sleepy.pause:" + line.apply("SLEEP_LAMBDA")),
                sites);
        assertEquals(List.of(), CodeReader.threadSleeps(
                IfElse.class.getMethod("run", String.class)));
    }

    // ------------------------------------------------------------------ an exception, and what it skipped

    public static class Between {
        private final Tasks tasks;

        public Between(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_between")
        public String run(@InputParam("x") String x) {
            String raw = tasks.a(x);
            int n = Integer.parseInt(raw); // THROWS_HERE
            return tasks.b("n" + n);
        }
    }

    public static class Guard {
        private final Tasks tasks;

        public Guard(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_guard")
        public String run(@InputParam("x") String x) {
            String raw = tasks.a(x);
            if (raw.startsWith("s")) {
                Integer.parseInt(raw);
                tasks.b("parsed");
            } else {
                tasks.b("unparsed");
            }
            return tasks.done(raw);
        }
    }

    public static class Nested {
        private final Tasks tasks;

        public Nested(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_nested")
        public String run(@InputParam("x") String x) {
            String raw = tasks.a(x);
            String checked = check(raw);
            return tasks.done(checked);
        }

        private String check(String raw) {
            Integer.parseInt(raw);
            return tasks.b(raw);
        }
    }

    public static class ThrowInLoop {
        private final Tasks tasks;

        public ThrowInLoop(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "pb_throw_in_loop")
        public String run(@InputParam("x") String x) {
            String raw = tasks.a(x);
            for (int i = 0; i < 2; i++) {
                if (raw.startsWith("s")) {
                    Integer.parseInt(raw);
                    tasks.b("parsed");
                }
            }
            return tasks.done(raw);
        }
    }

    /** The recording after task a returned {@code value}; continuation 2 resumes after it. */
    private static Execution afterA(String value) {
        return execution(Map.of("x", "in"),
                List.of(taskEntry("pb_a", "pb_a", Map.of("lane", "main", "n", 2))),
                List.of(done("pb_a", "pb_a", 1, Map.of("result", value), marker(2, "LEASED", 0))),
                marker(1, "APPLIED", 1));
    }

    private static Replayer.Outcome second(Class<?> type, String value) {
        WorkflowSpec spec = spec(type);
        return new Replayer(spec, spec.newInstance(), afterA(value)).process("main", 2);
    }

    @Test
    void anExceptionBetweenTwoTasksLeavesTheMarkWhereItThrewAndNothingAfterIt() throws Exception {
        Replayer.Outcome out = second(Between.class, "seven");
        assertEquals(true, out.output.get("done"));
        Map<String, Object> error = (Map<String, Object>) out.output.get("error");
        assertEquals("throw", error.get("ref"));
        List<Map<String, Object>> fragment = fragment(out);
        assertEquals(List.of("throw"), refs(fragment));
        Map<String, Object> thrown = fragment.get(0);
        assertEquals("TERMINATE", thrown.get("type"));
        assertEquals("NumberFormatException", thrown.get("name"));
        assertEquals("PlainBranchesTest$Between.run:" + lineOf("// THROWS_HERE"), metadata(thrown).get("site"));
    }

    @Test
    void anExceptionInAnArmOrAHelperOrAJavaLoopLeavesOnlyTheMark() {
        for (Class<?> type : List.of(Guard.class, Nested.class, ThrowInLoop.class)) {
            List<Map<String, Object>> fragment = fragment(second(type, "seven"));
            assertEquals(List.of("throw"), refs(fragment), type.getSimpleName());
            assertEquals("TERMINATE", fragment.get(0).get("type"));
            assertPlain(fragment);
        }
    }

    @Test
    void aReplayOfTheFailedExecutionFindsTheMark() {
        Replayer.Outcome out = second(Between.class, "seven");
        List<Map<String, Object>> defs = new ArrayList<>();
        defs.add(taskEntry("pb_a", "pb_a", Map.of("lane", "main", "n", 2)));
        defs.addAll(fragment(out));
        Execution failed = execution(Map.of("x", "in"), defs,
                List.of(done("pb_a", "pb_a", 1, Map.of("result", "seven"), marker(2, "APPLIED", 2))),
                marker(1, "APPLIED", 1));
        WorkflowSpec spec = spec(Between.class);
        assertDoesNotThrow(() -> new Replayer(spec, spec.newInstance(), failed).process(null, 0));
    }
}
