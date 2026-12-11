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
package replayorder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.NonDeterminismException;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A call removed before the point an execution has reached is held unless the call the code makes
 * at that point is of the removed call's task. Then that call fills the place left at the end:
 * each later call of the task takes the result recorded for the one before it, calls of other
 * tasks keep theirs, and there is no divergence. This pins both; determinism.md (rule 7) describes
 * them.
 */
@SuppressWarnings("unchecked")
class RemovedCallTest {

    public static class Tasks {
        @WorkerTask("rc_a")
        public String a(@InputParam("x") String x) {
            return "a:" + x;
        }

        @WorkerTask("rc_b")
        public String b(@InputParam("x") String x) {
            return "b:" + x;
        }
    }

    /** Recorded as {@code a(one), a(two), a(three)}: a(one) removed; a(three) is the call at the point. */
    public static class RemovedBeforeItsOwnTask {
        private final Tasks tasks;

        public RemovedBeforeItsOwnTask(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rc_own")
        public String run(@InputParam("x") String x) {
            String second = tasks.a("two");
            String third = tasks.a("three");
            return second + "," + third;
        }
    }

    /** Recorded as {@code a(one), b(two), a(three)}: a(one) removed; a(three) is the call at the point. */
    public static class RemovedBeforeAnotherTask {
        private final Tasks tasks;

        public RemovedBeforeAnotherTask(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rc_another")
        public String run(@InputParam("x") String x) {
            String second = tasks.b("two");
            String third = tasks.a("three");
            return second + "," + third;
        }
    }

    /** Recorded as {@code a(one), a(two), b(three)}: a(one) removed; b(three) is the call at the point. */
    public static class RemovedThenAnotherTaskAtThePoint {
        private final Tasks tasks;

        public RemovedThenAnotherTaskAtThePoint(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rc_at_point")
        public String run(@InputParam("x") String x) {
            String second = tasks.a("two");
            String third = tasks.b("three");
            return second + "," + third;
        }
    }

    /** Recorded as {@code a(one), b(two)}: a(one) removed; the code returns at the point. */
    public static class RemovedThenReturns {
        private final Tasks tasks;

        public RemovedThenReturns(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rc_returns")
        public String run(@InputParam("x") String x) {
            return tasks.b("two");
        }
    }

    @Test
    void aCallRemovedBeforeCallsOfItsOwnTaskHandsEachLaterCallTheResultBeforeIt() {
        // recorded: a(one) then a(two) have finished; the execution is about to continue from a(two)
        Execution exec = execution("rc_own",
                List.of(def("rc_a", "rc_a", 2), def("rc_a_2", "rc_a", 3)),
                List.of(done("rc_a", "rc_a", 1, "a:one", 2, 2), done("rc_a_2", "rc_a", 2, "a:two", 3, 0)));

        // a(two) got a(one)'s result and a(three) got a(two)'s; the execution completes
        assertEquals(Map.of("result", "a:one,a:two"), completes(RemovedBeforeItsOwnTask.class, exec));
    }

    @Test
    void aCallRemovedBeforeACallOfAnotherTaskIsNotDetectedWhenItsTaskIsCalledAtThePoint() {
        // recorded: a(one) then b(two) have finished; the execution is about to continue from b(two)
        Execution exec = execution("rc_another",
                List.of(def("rc_a", "rc_a", 2), def("rc_b", "rc_b", 3)),
                List.of(done("rc_a", "rc_a", 1, "a:one", 2, 2), done("rc_b", "rc_b", 2, "b:two", 3, 0)));

        // b(two) keeps its result; a(three) gets a(one)'s
        assertEquals(Map.of("result", "b:two,a:one"), completes(RemovedBeforeAnotherTask.class, exec));
    }

    @Test
    void aCallRemovedIsHeldWhenTheCallAtThePointIsOfAnotherTask() {
        // recorded: a(one) then a(two) have finished; the execution is about to continue from a(two)
        Execution exec = execution("rc_at_point",
                List.of(def("rc_a", "rc_a", 2), def("rc_a_2", "rc_a", 3)),
                List.of(done("rc_a", "rc_a", 1, "a:one", 2, 2), done("rc_a_2", "rc_a", 2, "a:two", 3, 0)));

        NonDeterminismException held = assertThrows(NonDeterminismException.class,
                () -> replay(RemovedThenAnotherTaskAtThePoint.class, exec));
        assertTrue(held.getMessage().contains("calls rc_b"), held.getMessage());
    }

    @Test
    void aCallRemovedIsHeldWhenTheCodeReturnsAtThePoint() {
        // recorded: a(one) then b(two) have finished; the execution is about to continue from b(two)
        Execution exec = execution("rc_returns",
                List.of(def("rc_a", "rc_a", 2), def("rc_b", "rc_b", 3)),
                List.of(done("rc_a", "rc_a", 1, "a:one", 2, 2), done("rc_b", "rc_b", 2, "b:two", 3, 0)));

        NonDeterminismException held = assertThrows(NonDeterminismException.class,
                () -> replay(RemovedThenReturns.class, exec));
        assertTrue(held.getMessage().contains("has rc_a but the code no longer reaches it"), held.getMessage());
    }

    /** What DurableReplay.assertCompatible runs: replay the applied continuations only. */
    private static void replay(Class<?> workflow, Execution exec) {
        WorkflowSpec spec = WorkflowSpec.of(workflow).get(0);
        new Replayer(spec, spec.newInstance(), exec).process(null, 0);
    }

    /** Asserts the replay passes and the continuation at the point ends the execution; its output. */
    private static Object completes(Class<?> workflow, Execution exec) {
        assertDoesNotThrow(() -> replay(workflow, exec));
        WorkflowSpec spec = WorkflowSpec.of(workflow).get(0);
        Replayer.Outcome c3 = new Replayer(spec, spec.newInstance(), exec).process("main", 3);
        assertNull(c3.output.get("error"));
        assertEquals(true, c3.output.get("done"));
        return c3.output.get("result");
    }

    // ------------------------------------------------------------------ executions, as the server keeps them

    /** A continuation marker: leased, or applied {@code endTime}-th. */
    private static Map<String, Object> marker(long endTime) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (endTime > 0) {
            m.put("endTime", endTime);
        }
        m.put("leased", endTime == 0);
        m.put("resumedWith", Map.of());
        m.put("recorded", Map.of());
        return m;
    }

    private static Execution execution(String name, List<Map<String, Object>> definitionTasks,
                                       List<Map<String, Object>> tasks) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", Map.of("x", "hi"));
        json.put("workflowDefinition", Map.of("name", name, "tasks", definitionTasks));
        json.put("tasks", tasks);
        json.put("nativeState", Map.of("bootstrap", marker(1)));
        return new Execution(json);
    }

    /** A call of the main lane in the definition, followed by continuation {@code n}. */
    private static Map<String, Object> def(String ref, String name, int n) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", name);
        t.put("taskReferenceName", ref);
        t.put("type", "SIMPLE");
        t.put("metadata", Map.of("lane", "main", "continuation", n));
        return t;
    }

    /** A finished call in the main lane, followed by continuation {@code n}. */
    private static Map<String, Object> done(String ref, String type, int seq, String result, int n, long applied) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("taskId", "id-" + ref);
        t.put("referenceTaskName", ref);
        t.put("taskType", type);
        t.put("status", "COMPLETED");
        t.put("seq", seq);
        t.put("outputData", Map.of("result", result));
        t.put("workflowTask", Map.of("type", "SIMPLE", "metadata", Map.of("lane", "main", "continuation", n)));
        t.put("continuation", marker(applied));
        return t;
    }
}
