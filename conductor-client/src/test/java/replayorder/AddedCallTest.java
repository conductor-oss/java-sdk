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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A call added before the point an execution has reached is held when a later call of the same
 * task is replayed from a continuation already applied ({@code TestEnvironmentTest}
 * {@code addingACallOfATaskBetweenItsRecordedCallsIsDetectedAsABreakingChange}). When the execution
 * is about to continue from that later call, the added call takes its result and the later call is
 * scheduled again, with no divergence. This pins that second case; determinism.md (rule 7)
 * describes both.
 *
 * <p>It builds the execution by hand, as the server keeps it, rather than recording one: the case
 * shows only when a new build processes the continuation an execution recorded by the old build is
 * waiting on. {@code DurableReplay} replays applied continuations only, and an in-memory server
 * runs one build for the whole execution.
 */
@SuppressWarnings("unchecked")
class AddedCallTest {

    public static class Tasks {
        @WorkerTask("ac_a")
        public String a(@InputParam("x") String x) {
            return "a:" + x;
        }
    }

    public static class Recorded {
        private final Tasks tasks;

        public Recorded(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ac")
        public String run(@InputParam("x") String x) {
            String first = tasks.a("one");
            String second = tasks.a("two");
            return first + "," + second;
        }
    }

    /** A call of the same task added between the two. */
    public static class Added {
        static String added;
        static String second;
        private final Tasks tasks;

        public Added(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ac")
        public String run(@InputParam("x") String x) {
            String first = tasks.a("one");
            added = tasks.a("added");
            second = tasks.a("two");
            return first + "," + second;
        }
    }

    /** The continuation that follows ac_a_2: the one the execution is about to process. */
    private static final int NEXT_CONTINUATION = 3;

    @Test
    void aCallAddedBeforeTheLastCallOfItsTaskTakesThatCallsResultAndTheLastCallRunsAgain() throws Exception {
        // the recorded code's first two continuations, run as the server would apply them
        WorkflowSpec recorded = WorkflowSpec.of(Recorded.class).get(0);
        Replayer.Outcome c1 = new Replayer(recorded, recorded.newInstance(),
                execution(List.of(), List.of(), marker(0))).process("main", 1);
        List<Object> definition = new ArrayList<>((List<Object>) stored(c1.output.get("fragment")));
        Replayer.Outcome c2 = new Replayer(recorded, recorded.newInstance(),
                execution(definition, List.of(done("ac_a", 1, "a:one", 2, 0)), marker(1))).process("main", 2);
        definition.addAll((List<Object>) stored(c2.output.get("fragment")));

        // ac_a_2 has finished; the new build processes the continuation that follows it
        Execution exec = execution(definition,
                List.of(done("ac_a", 1, "a:one", 2, 2), done("ac_a_2", 2, "a:two", 3, 0)), marker(1));
        WorkflowSpec added = WorkflowSpec.of(Added.class).get(0);

        // what DurableReplay.assertCompatible runs: replay the applied continuations only. It passes.
        assertDoesNotThrow(() -> new Replayer(added, added.newInstance(), exec).process(null, 0));
        Added.added = null; // so the assertions below see only the continuation that follows
        Added.second = null;

        Replayer.Outcome c3 = new Replayer(added, added.newInstance(), exec).process("main", NEXT_CONTINUATION);

        assertNull(c3.output.get("error"));
        assertEquals("a:two", Added.added);
        List<Map<String, Object>> scheduled = (List<Map<String, Object>>) c3.output.get("fragment");
        assertEquals(1, scheduled.size());
        assertEquals("ac_a_3", scheduled.get(0).get("taskReferenceName"));
        assertEquals(Map.of("x", "two"), scheduled.get(0).get("inputParameters"));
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

    private static Execution execution(Object definitionTasks, List<Map<String, Object>> tasks,
                                       Map<String, Object> bootstrap) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", Map.of("x", "hi"));
        json.put("workflowDefinition", Map.of("name", "ac", "tasks", definitionTasks));
        json.put("tasks", tasks);
        json.put("nativeState", Map.of("bootstrap", bootstrap));
        return new Execution(json);
    }

    /** A finished call of ac_a in the main lane, followed by continuation {@code n}. */
    private static Map<String, Object> done(String ref, int seq, String result, int n, long applied) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("taskId", "id-" + ref);
        t.put("referenceTaskName", ref);
        t.put("taskType", "ac_a");
        t.put("status", "COMPLETED");
        t.put("seq", seq);
        t.put("outputData", Map.of("result", result));
        t.put("workflowTask", Map.of("type", "SIMPLE", "metadata", Map.of("lane", "main", "continuation", n)));
        t.put("continuation", marker(applied));
        return t;
    }

    private static Object stored(Object value) throws Exception {
        return Json.MAPPER.readValue(Json.MAPPER.writeValueAsString(value), Object.class);
    }
}
