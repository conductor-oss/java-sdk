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
package org.conductoross.conductor.sdk.internal;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Lanes a switchOn case starts and does not wait for are forked inside that case. */
@SuppressWarnings("unchecked")
class SwitchCaseLanesTest {

    static final Tasks TASKS = Conductor.stub(Tasks.class);

    public static class Tasks {
        @WorkerTask("scl_a")
        public String a(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("scl_b")
        public String b(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("scl_after")
        public String after(@InputParam("x") String x) {
            return x;
        }
    }

    public static class LanesInACase {
        @Workflow(name = "scl_lanes")
        public String run(Map<String, Object> input) {
            switchOn("route", input.get("route"))
                    .when("start", () -> {
                        Conductor.async(() -> TASKS.a("x"));
                    })
                    .when("call", () -> {
                        TASKS.b("y");
                        Conductor.async(() -> TASKS.a("x"));
                    })
                    .run();
            return TASKS.after("z");
        }
    }

    private static Map<String, Object> marker(boolean applied) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (applied) {
            m.put("endTime", 1L);
        }
        m.put("leased", !applied);
        m.put("resumedWith", Map.of());
        m.put("recorded", Map.of());
        return m;
    }

    private static Execution execution(String route, List<Map<String, Object>> definition,
                                       List<Map<String, Object>> tasks, Map<String, Object> bootstrap) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", Map.of("route", route));
        json.put("workflowDefinition", Map.of("name", "scl_lanes", "tasks", definition));
        json.put("tasks", tasks);
        json.put("nativeState", Map.of("bootstrap", bootstrap));
        return new Execution(json);
    }

    private static Replayer.Outcome first(String route) {
        WorkflowSpec spec = WorkflowSpec.of(LanesInACase.class).get(0);
        return new Replayer(spec, spec.newInstance(), execution(route, List.of(), List.of(), marker(false)))
                .process("main", 1);
    }

    private static List<Map<String, Object>> fragment(Replayer.Outcome out) {
        return (List<Map<String, Object>>) out.output.get("fragment");
    }

    private static List<String> refs(List<Map<String, Object>> entries) {
        return entries.stream().map(e -> String.valueOf(e.get("taskReferenceName"))).toList();
    }

    private static Map<String, Object> metadata(Map<String, Object> entry) {
        return (Map<String, Object>) entry.get("metadata");
    }

    @Test
    void aCaseThatOnlyStartsLanesForksThemInsideTheCase() {
        List<Map<String, Object>> fragment = fragment(first("start"));
        assertEquals(List.of("route", "scl_after"), refs(fragment), String.valueOf(fragment));
        Map<String, List<Map<String, Object>>> cases =
                (Map<String, List<Map<String, Object>>>) fragment.get(0).get("decisionCases");
        List<Map<String, Object>> taken = cases.get("start");
        assertEquals(List.of("fork", "fork_join"), refs(taken), String.valueOf(taken));
        assertEquals("FORK_JOIN", taken.get(0).get("type"));
        assertEquals(true, metadata(taken.get(1)).get("detached"));
        assertNull(metadata(fragment.get(1)).get("after"), "same fragment: no anchor");
    }

    @Test
    void lanesStartedAfterTheCaseResumedAreForkedInsideTheCaseAndWhatFollowsGoesAfterTheSwitch() {
        WorkflowSpec spec = WorkflowSpec.of(LanesInACase.class).get(0);
        List<Map<String, Object>> first = fragment(first("call"));
        assertEquals(List.of("route"), refs(first), "the code paused inside the case");

        Map<String, Object> b = new LinkedHashMap<>();
        b.put("taskId", "id-scl_b");
        b.put("referenceTaskName", "scl_b");
        b.put("taskType", "scl_b");
        b.put("status", "COMPLETED");
        b.put("seq", 1);
        b.put("outputData", Map.of("result", "y"));
        b.put("workflowTask", Map.of("type", "SIMPLE", "metadata", Map.of("lane", "main", "continuation", 2)));
        b.put("continuation", marker(false));
        Replayer.Outcome out = new Replayer(spec, spec.newInstance(),
                execution("call", first, List.of(b), marker(true))).process("main", 2);

        List<Map<String, Object>> fragment = fragment(out);
        assertEquals(List.of("fork", "fork_join", "scl_after"), refs(fragment), String.valueOf(fragment));
        // the fork goes after scl_b, inside the case; the call after the switch is anchored to it
        assertNull(metadata(fragment.get(0)).get("after"), String.valueOf(fragment.get(0)));
        assertEquals("route", metadata(fragment.get(2)).get("after"), String.valueOf(fragment.get(2)));
        assertTrue(Boolean.TRUE.equals(metadata(fragment.get(1)).get("detached")));
    }
}
