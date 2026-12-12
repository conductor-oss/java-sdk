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
package divergence;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.NonDeterminismException;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.awaitCondition;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.forEach;
import static org.conductoross.conductor.sdk.Conductor.once;
import static org.conductoross.conductor.sdk.Conductor.repeatUntil;
import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A held execution's message names where the code diverged and says what to do about it, whatever
 * the code did there: the build may have changed, or the code may read a value that is not
 * recorded.
 */
class DivergenceMessagesTest {

    static final Tasks TASKS = Conductor.stub(Tasks.class);

    public static class Tasks {
        @WorkerTask("dv_first")
        public String first(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("dv_other")
        public String other(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("dv_status")
        public Status status(@InputParam("x") String x) {
            return new Status(true);
        }

        @WorkerTask("dv_done")
        public String done(@InputParam("x") String x) {
            return x;
        }
    }

    public record Status(boolean done) {}

    /** A call to a task the recording does not have there. */
    public static class Calls {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            TASKS.first("a");
            return TASKS.other("z");
        }
    }

    /** A wait the recording does not have. */
    public static class Waits {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            TASKS.first("a");
            awaitCondition(() -> false, Duration.ofMinutes(5));
            return TASKS.done("z");
        }
    }

    /** A value computed once that the recording does not have. */
    public static class Computes {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            TASKS.first("a");
            String v = once("token", () -> "t");
            return TASKS.done(v);
        }
    }

    /** A switch the recording does not have. */
    public static class Switches {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            TASKS.first("a");
            switchOn("route", "a").when("a", () -> "x").run();
            return TASKS.done("z");
        }
    }

    /** A loop over items the recording does not have. */
    public static class Iterates {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            TASKS.first("a");
            forEach("items", List.of("a"), TASKS::other);
            return TASKS.done("z");
        }
    }

    /** A repeated task the recording does not have. */
    public static class Repeats {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            TASKS.first("a");
            repeatUntil(() -> TASKS.status("p"), Status::done, Backoff.every(Duration.ofSeconds(1)).attempts(3));
            return TASKS.done("z");
        }
    }

    /** A fork, and its join, the recording does not have. */
    public static class Forks {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            TASKS.first("a");
            fanOut("fan", List.of("a"), TASKS::other);
            return TASKS.done("z");
        }
    }

    /** Code that now returns before a call the recording has. */
    public static class Returns {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            return TASKS.first("a");
        }
    }

    /** A fan-out over one item, where the recording has two. */
    public static class FansOutOnce {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            TASKS.first("a");
            fanOut("fan", List.of("a"), TASKS::other);
            return TASKS.done("z");
        }
    }

    /** A switch whose recorded case the code no longer has. */
    public static class LosesACase {
        @Workflow(name = "dv_flow")
        public String run(Map<String, Object> input) {
            TASKS.first("a");
            switchOn("route", "b").when("b", () -> "x").run();
            return TASKS.done("z");
        }
    }

    /**
     * A recording of {@code dv_first} then {@code dv_done}, replayed while {@code dv_done}'s
     * continuation runs: the code between the two is replayed against it. {@code dv_done} is
     * recorded on {@code doneLane}: on another lane than the code's, the code's lane has no
     * further call.
     */
    private static Execution firstThenDone(String doneLane) {
        return firstThenDone(doneLane, List.of());
    }

    /** As {@link #firstThenDone(String)}, with these entries recorded between the two. */
    private static Execution firstThenDone(String doneLane, List<Map<String, Object>> between) {
        List<Map<String, Object>> entries = new java.util.ArrayList<>();
        entries.add(entry("dv_first", "main", 2));
        entries.addAll(between);
        entries.add(entry("dv_done", doneLane, 3));
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", Map.of());
        json.put("workflowDefinition", Map.of("name", "dv_flow", "tasks",
                entries));
        json.put("tasks", List.of(doneTask("dv_first", 1, marker(2, "APPLIED", 2)),
                doneTask("dv_done", 2, marker(3, "LEASED", 0))));
        json.put("nativeState", Map.of("bootstrap", marker(1, "APPLIED", 1)));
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

    private static Map<String, Object> entry(String ref, String lane, int continuation) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", ref);
        e.put("taskReferenceName", ref);
        e.put("type", "SIMPLE");
        e.put("metadata", Map.of("lane", lane, "continuation", continuation));
        return e;
    }

    private static Map<String, Object> doneTask(String ref, int seq, Map<String, Object> continuation) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("taskId", "id-" + ref);
        t.put("referenceTaskName", ref);
        t.put("taskType", ref);
        t.put("status", "COMPLETED");
        t.put("seq", seq);
        t.put("outputData", Map.of("result", "r"));
        t.put("workflowTask", Map.of("type", ref, "metadata",
                Map.of("lane", "main", "continuation", continuation.get("n"))));
        t.put("continuation", continuation);
        return t;
    }

    private static String held(Class<?> type) {
        return held(type, "main");
    }

    private static String held(Class<?> type, String doneLane) {
        WorkflowSpec spec = WorkflowSpec.of(type).get(0);
        return assertThrows(NonDeterminismException.class,
                () -> new Replayer(spec, spec.newInstance(), firstThenDone(doneLane)).process("main", 3)).getMessage();
    }

    private static String held(Class<?> type, List<Map<String, Object>> between) {
        WorkflowSpec spec = WorkflowSpec.of(type).get(0);
        return assertThrows(NonDeterminismException.class,
                () -> new Replayer(spec, spec.newInstance(), firstThenDone("main", between)).process("main", 3)).getMessage();
    }

    private static final String LINE_ENDING = " Deploy a build that agrees with the recording; if the build did not"
            + " change, the code is not deterministic: look before this line for a value that is not recorded.";
    private static final String NO_LINE_ENDING = " Deploy a build that agrees with the recording; if the build did not"
            + " change, the code is not deterministic: look for a value that is not recorded.";

    /** The message ends with what to do for either cause: a changed build, or code that is not deterministic. */
    private static void assertBothCauses(String message) {
        assertTrue(message.contains(" there. Deploy a build that agrees with the recording;"), message);
        assertTrue(message.contains("if the build did not change, the code is not deterministic"), message);
    }

    @Test
    void aChangedCallNamesItsLineAndBothCauses() {
        String message = held(Calls.class);
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$Calls.run:"), message);
        assertTrue(message.contains(" it calls dv_other, but the recording has dv_done there."), message);
        assertBothCauses(message);
    }

    @Test
    void aChangedCallWithNoFurtherRecordedCallSaysSo() {
        String message = held(Calls.class, "side");
        assertTrue(message.contains(" it calls dv_other, but the recording has no further call there."), message);
        assertBothCauses(message);
    }

    @Test
    void aWaitTheRecordingDoesNotHaveNamesItsLineTheNextRecordedCallAndBothCauses() {
        String message = held(Waits.class);
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$Waits.run:"), message);
        assertTrue(message.contains(" it waits for a condition (condition), but the recording has dv_done there."),
                message);
        assertBothCauses(message);
    }

    @Test
    void aWaitWithNoFurtherRecordedCallSaysSo() {
        String message = held(Waits.class, "side");
        assertTrue(message.contains(" it waits for a condition (condition), but the recording has no further call there."),
                message);
        assertBothCauses(message);
    }

    @Test
    void aValueTheRecordingDoesNotHaveNamesItsLineAndBothCauses() {
        String message = held(Computes.class);
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$Computes.run:"), message);
        assertTrue(message.contains(" it records token, but the recording has no such value there."), message);
        assertBothCauses(message);
    }

    @Test
    void aSwitchTheRecordingDoesNotHaveNamesItsLineAndBothCauses() {
        String message = held(Switches.class);
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$Switches.run:"), message);
        assertTrue(message.contains(" it switches as route, but the recording has dv_done there."), message);
        assertBothCauses(message);
    }

    @Test
    void aLoopOverItemsTheRecordingDoesNotHaveNamesItsLineAndBothCauses() {
        String message = held(Iterates.class);
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$Iterates.run:"), message);
        assertTrue(message.contains(" it iterates dv_other as items, but the recording has dv_done there."), message);
        assertBothCauses(message);
    }

    @Test
    void aRepeatedTaskTheRecordingDoesNotHaveNamesItsLineAndBothCauses() {
        String message = held(Repeats.class);
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$Repeats.run:"), message);
        assertTrue(message.contains(" it repeats dv_status as poll, but the recording has dv_done there."), message);
        assertBothCauses(message);
    }

    @Test
    void aForkTheRecordingDoesNotHaveNamesItsLineAndBothCauses() {
        // the branch runs to its first call before the fork is checked: the recording has that call
        String message = held(Forks.class, List.of(entry("dv_other", "fork_1.0", 1)));
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$Forks.run:"), message);
        assertTrue(message.contains(" it forks as fan, but the recording has dv_done there."), message);
        assertBothCauses(message);
    }

    @Test
    void aJoinTheRecordingDoesNotHaveNamesItsLineAndBothCauses() {
        Map<String, Object> fork = entry("fan", "main", 2);
        fork.put("type", "FORK_JOIN");
        String message = held(Forks.class, List.of(fork, entry("dv_other", "fork_1.0", 1)));
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$Forks.run:"), message);
        assertTrue(message.contains(" it joins as fan_join, but the recording has dv_done there."), message);
        assertBothCauses(message);
    }

    @Test
    void aCallInABranchWithNoLineOfItsOwnNamesTheLineThatStartedTheBranch() throws Exception {
        // TASKS::other is the branch's body: no frame of the branch's stack is workflow code
        String message = held(Forks.class);
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$Forks.run:" + lineOf("fanOut(\"fan\"") + ", in a branch started there, it calls"
                + " dv_other, but the recording has no further call there."), message);
        assertBothCauses(message);
        assertTrue(message.endsWith(": look before this line for a value that is not recorded."), message);
    }

    /** The line of this file that contains the text: the source line a message should name. */
    private static int lineOf(String text) throws java.io.IOException {
        List<String> lines = java.nio.file.Files.readAllLines(
                java.nio.file.Path.of("src/test/java/divergence/DivergenceMessagesTest.java"));
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(text)) {
                return i + 1;
            }
        }
        throw new AssertionError("no line contains " + text);
    }



    @Test
    void aCallTheCodeNoLongerReachesNamesItsRecordedLineAndBothCauses() {
        Map<String, Object> other = entry("dv_other", "main", 2);
        other.put("metadata", Map.of("lane", "main", "continuation", 2, "site", "Flow.run:12"));
        String message = held(Returns.class, List.of(other));
        assertEquals("The running code differs from what this execution recorded: at Flow.run:12 the recording has"
                + " dv_other, which the code no longer reaches." + LINE_ENDING, message);
    }

    @Test
    void aFanOutThatShrinksNamesTheBranchCallItNoLongerReachesAndBothCauses() {
        Map<String, Object> fork = entry("fan", "main", 2);
        fork.put("type", "FORK_JOIN");
        Map<String, Object> join = entry("fan_join", "main", 2);
        join.put("type", "JOIN");
        String message = held(FansOutOnce.class, List.of(fork, entry("dv_other", "fork_1.0", 1),
                entry("dv_other_2", "fork_1.1", 1), join));
        // the branch's call was recorded with no line (a method reference): the message names none
        assertEquals("The running code differs from what this execution recorded: the recording has dv_other_2,"
                + " which the code no longer reaches." + NO_LINE_ENDING, message);
    }

    @Test
    void aSwitchWhoseRecordedCaseIsGoneNamesItsLineAndBothCauses() {
        Map<String, Object> route = entry("route", "main", 2);
        route.put("type", "SWITCH");
        route.put("inputParameters", Map.of("switchCaseValue", "a"));
        route.put("decisionCases", Map.of("a", List.of()));
        String message = held(LosesACase.class, List.of(route));
        assertTrue(message.startsWith("The running code differs from what this execution recorded: at "
                + "DivergenceMessagesTest$LosesACase.run:"), message);
        assertTrue(message.endsWith(" it takes case b of switch route and has no case for a, but the recording has"
                + " case a there." + LINE_ENDING), message);
    }

}
