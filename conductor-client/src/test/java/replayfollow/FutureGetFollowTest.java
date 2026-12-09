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
package replayfollow;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A wait on a lane with {@code Future.get()} is drawn where the code waits, as {@code join} is:
 * inside the if it is in. Outside the SDK's packages, as application code is, so that the ifs are
 * read from the code.
 */
@SuppressWarnings("unchecked")
class FutureGetFollowTest {

    public static class Tasks {
        @WorkerTask("ff_quote")
        public String quote(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("ff_reserve")
        public String reserve(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("ff_ship")
        public String ship(@InputParam("x") String x) {
            return x;
        }
    }

    public static class ByGet {
        private final Tasks tasks;

        public ByGet(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ff_by_get")
        public String run(@InputParam("express") String express) {
            Future<String> quote = Conductor.async(() -> tasks.quote("q"));
            tasks.reserve("r");
            if (express.equals("yes")) {
                String q;
                try {
                    q = quote.get();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return tasks.ship(q);
            }
            return "standard";
        }
    }

    public static class ByJoin {
        private final Tasks tasks;

        public ByJoin(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ff_by_join")
        public String run(@InputParam("express") String express) {
            Future<String> quote = Conductor.async(() -> tasks.quote("q"));
            tasks.reserve("r");
            if (express.equals("yes")) {
                Conductor.join(quote);
                return tasks.ship(quote.resultNow());
            }
            return "standard";
        }
    }

    private static Map<String, Object> marker(int n, boolean applied) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (applied) {
            m.put("endTime", 1L);
        }
        m.put("leased", !applied);
        m.put("resumedWith", Map.of());
        m.put("recorded", Map.of());
        return m;
    }

    private static Execution execution(List<Map<String, Object>> definition, List<Map<String, Object>> tasks,
                                       Map<String, Object> bootstrap) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", Map.of("express", "yes"));
        json.put("workflowDefinition", Map.of("name", "ff", "tasks", definition));
        json.put("tasks", tasks);
        json.put("nativeState", Map.of("bootstrap", bootstrap));
        return new Execution(json);
    }

    /** The main lane's task {@code ref} finished; its continuation {@code n} is offered. */
    private static Map<String, Object> done(String ref, int n) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("taskId", "id-" + ref);
        t.put("referenceTaskName", ref);
        t.put("taskType", ref);
        t.put("status", "COMPLETED");
        t.put("seq", 1);
        t.put("outputData", Map.of("result", "r"));
        t.put("workflowTask", Map.of("type", "SIMPLE", "metadata", Map.of("lane", "main", "continuation", n)));
        t.put("continuation", marker(n, false));
        return t;
    }

    private static List<Map<String, Object>> fragment(Replayer.Outcome out) {
        return (List<Map<String, Object>>) out.output.get("fragment");
    }

    private static List<String> refs(List<Map<String, Object>> entries) {
        return entries.stream().map(e -> String.valueOf(e.get("taskReferenceName"))).toList();
    }

    /** The second continuation: the main lane resumes after ff_reserve and waits for the lane. */
    private static List<Map<String, Object>> secondFragment(Class<?> type) {
        WorkflowSpec spec = WorkflowSpec.of(type).get(0);
        List<Map<String, Object>> first = fragment(new Replayer(spec, spec.newInstance(),
                execution(List.of(), List.of(), marker(1, false))).process("main", 1));
        assertEquals(List.of("fork", "fork_join", "ff_reserve"), refs(first));
        return fragment(new Replayer(spec, spec.newInstance(),
                execution(first, List.of(done("ff_reserve", 2)), marker(1, true))).process("main", 2));
    }

    @Test
    void aJoinInsideAnIfWaitsInsideItsCase() {
        List<Map<String, Object>> fragment = secondFragment(ByJoin.class);
        assertEquals(List.of("if_express"), refs(fragment), String.valueOf(fragment));
        Map<String, List<Map<String, Object>>> cases =
                (Map<String, List<Map<String, Object>>>) fragment.get(0).get("decisionCases");
        assertEquals(List.of("fork_wait"), refs(cases.get("true")));
    }

    @Test
    void aGetInsideAnIfWaitsInsideItsCaseAsAJoinDoes() {
        List<Map<String, Object>> fragment = secondFragment(ByGet.class);
        assertEquals(List.of("if_express"), refs(fragment), String.valueOf(fragment));
        Map<String, List<Map<String, Object>>> cases =
                (Map<String, List<Map<String, Object>>>) fragment.get(0).get("decisionCases");
        assertEquals(List.of("fork_wait"), refs(cases.get("true")));
        assertEquals("JOIN", cases.get("true").get(0).get("type"));
    }
}
