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
package methodref;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.doWhile;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MethodRefDrawingTest {

    static final Tasks TASKS = Conductor.stub(Tasks.class);

    public static class Tasks {
        @WorkerTask("mr_ping")
        public String ping() {
            return "ping";
        }

        @WorkerTask("mr_done")
        public boolean isDone() {
            return true;
        }

        @WorkerTask("mr_echo")
        public String echo(@InputParam("x") String x) {
            return x;
        }
    }

    public static class DoWhileLambda {
        @Workflow(name = "mr_dowhile_lambda")
        public String run(Map<String, Object> input) {
            doWhile("poll", () -> TASKS.ping(), () -> false);
            return "done";
        }
    }

    public static class DoWhileRef {
        @Workflow(name = "mr_dowhile_ref")
        public String run(Map<String, Object> input) {
            doWhile("poll", TASKS::ping, () -> false);
            return "done";
        }
    }

    public static class TwiceLambda {
        @Workflow(name = "mr_twice_lambda")
        public String run(Map<String, Object> input) {
            int[] n = {0};
            doWhile("poll", () -> TASKS.ping(), () -> ++n[0] < 2);
            return "done";
        }
    }

    public static class TwiceRef {
        @Workflow(name = "mr_twice_ref")
        public String run(Map<String, Object> input) {
            int[] n = {0};
            doWhile("poll", TASKS::ping, () -> ++n[0] < 2);
            return "done";
        }
    }

    public static class CaughtLambda {
        @Workflow(name = "mr_caught_lambda")
        public String run(Map<String, Object> input) {
            try {
                doWhile("poll", () -> TASKS.ping(), () -> true);
            } catch (TaskFailure e) {
                return TASKS.echo("after");
            }
            return "done";
        }
    }

    public static class CaughtRef {
        @Workflow(name = "mr_caught_ref")
        public String run(Map<String, Object> input) {
            try {
                doWhile("poll", TASKS::ping, () -> true);
            } catch (TaskFailure e) {
                return TASKS.echo("after");
            }
            return "done";
        }
    }

    public static class ConditionLambda {
        @Workflow(name = "mr_condition_lambda")
        public String run(Map<String, Object> input) {
            doWhile("poll", () -> TASKS.ping(), () -> TASKS.isDone());
            return "done";
        }
    }

    public static class ConditionRef {
        @Workflow(name = "mr_condition_ref")
        public String run(Map<String, Object> input) {
            doWhile("poll", () -> TASKS.ping(), TASKS::isDone);
            return "done";
        }
    }

    public static class InForLambda {
        @Workflow(name = "mr_in_for_lambda")
        public String run(Map<String, Object> input) {
            for (String round : List.of("a")) {
                doWhile("poll", () -> TASKS.ping(), () -> false);
            }
            return "done";
        }
    }

    public static class InForRef {
        @Workflow(name = "mr_in_for_ref")
        public String run(Map<String, Object> input) {
            for (String round : List.of("a")) {
                doWhile("poll", TASKS::ping, () -> false);
            }
            return "done";
        }
    }

    public static class InDoWhileLambda {
        @Workflow(name = "mr_in_dowhile_lambda")
        public String run(Map<String, Object> input) {
            doWhile("outer", () -> doWhile("poll", () -> TASKS.ping(), () -> false), () -> false);
            return "done";
        }
    }

    public static class InDoWhileRef {
        @Workflow(name = "mr_in_dowhile_ref")
        public String run(Map<String, Object> input) {
            doWhile("outer", () -> doWhile("poll", TASKS::ping, () -> false), () -> false);
            return "done";
        }
    }

    public static class AsyncLambda {
        @Workflow(name = "mr_async_lambda")
        public String run(Map<String, Object> input) {
            Future<String> p = Conductor.async(() -> TASKS.ping());
            Conductor.join(p);
            return p.resultNow();
        }
    }

    public static class AsyncRef {
        @Workflow(name = "mr_async_ref")
        public String run(Map<String, Object> input) {
            Future<String> p = Conductor.async(TASKS::ping);
            Conductor.join(p);
            return p.resultNow();
        }
    }

    public static class FanOutLambda {
        @Workflow(name = "mr_fanout_lambda")
        public String run(Map<String, Object> input) {
            fanOut(List.of("a"), i -> TASKS.echo(i));
            return "done";
        }
    }

    public static class FanOutRef {
        @Workflow(name = "mr_fanout_ref")
        public String run(Map<String, Object> input) {
            fanOut(List.of("a"), TASKS::echo);
            return "done";
        }
    }

    private static Map<String, Object> marker(int n, boolean applied) {
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("lane", "main");
        marker.put("n", n);
        if (applied) {
            marker.put("endTime", 1L);
        }
        marker.put("leased", !applied);
        marker.put("resumedWith", Map.of());
        marker.put("recorded", Map.of());
        return marker;
    }

    private static Execution execution(String name, List<Map<String, Object>> tasks) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", Map.of());
        List<Map<String, Object>> defTasks = tasks.isEmpty() ? List.of() : List.of(Map.of("name", "mr_ping",
                "taskReferenceName", "mr_ping", "type", "SIMPLE",
                "metadata", Map.of("lane", "main", "continuation", 2, "loops", List.of("poll"))));
        json.put("workflowDefinition", Map.of("name", name, "tasks", defTasks));
        json.put("tasks", tasks);
        json.put("nativeState", Map.of("bootstrap", marker(1, !tasks.isEmpty())));
        return new Execution(json);
    }

    private static Map<String, Object> pingTask(String status) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("taskId", "id-mr_ping");
        t.put("referenceTaskName", "mr_ping");
        t.put("taskType", "mr_ping");
        t.put("status", status);
        t.put("seq", 1);
        t.put("outputData", Map.of("result", "ping"));
        t.put("workflowTask", Map.of("type", "mr_ping", "metadata", Map.of("lane", "main", "continuation", 2)));
        t.put("continuation", marker(2, false));
        return t;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> fragment(Class<?> type, List<Map<String, Object>> tasks, int continuation) {
        WorkflowSpec spec = WorkflowSpec.of(type).get(0);
        Replayer.Outcome out = new Replayer(spec, spec.newInstance(), execution(spec.name, tasks)).process("main", continuation);
        return (List<Map<String, Object>>) out.output.get("fragment");
    }

    private static List<Map<String, Object>> fragment(Class<?> type) {
        return fragment(type, List.of(), 1);
    }

    private static Map<String, Object> afterPing(Class<?> type, String status) {
        return metadata(fragment(type, List.of(pingTask(status)), 2).get(0));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadata(Map<String, Object> entry) {
        return (Map<String, Object>) entry.get("metadata");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> laneTask(Class<?> type) {
        List<List<Map<String, Object>>> branches = (List<List<Map<String, Object>>>) fragment(type).get(0).get("forkTasks");
        return metadata(branches.get(0).get(0));
    }

    @Test
    void aTaskMethodReferenceAsTheDoWhileBodyIsInTheLoopLikeALambda() {
        Map<String, Object> lambda = metadata(fragment(DoWhileLambda.class).get(0));
        Map<String, Object> ref = metadata(fragment(DoWhileRef.class).get(0));
        assertEquals(List.of("poll"), lambda.get("loops"));
        assertEquals(lambda.get("loops"), ref.get("loops"));
        assertEquals(lambda.get("passes"), ref.get("passes"));
    }

    @Test
    void theSecondPassOfATaskMethodReferenceAsTheDoWhileBodyIsInTheLoopLikeALambda() {
        Map<String, Object> lambda = afterPing(TwiceLambda.class, "COMPLETED");
        Map<String, Object> ref = afterPing(TwiceRef.class, "COMPLETED");
        assertEquals(List.of(2), lambda.get("passes"));
        assertEquals(lambda.get("loops"), ref.get("loops"));
        assertEquals(lambda.get("passes"), ref.get("passes"));
    }

    @Test
    void aTaskCalledAfterACaughtFailureOfATaskMethodReferenceDoWhileIsNotInTheLoop() {
        assertNull(afterPing(CaughtLambda.class, "FAILED").get("loops"));
        assertNull(afterPing(CaughtRef.class, "FAILED").get("loops"));
    }

    @Test
    void aConditionTaskMethodReferenceIsInTheLoopLikeALambda() {
        Map<String, Object> lambda = afterPing(ConditionLambda.class, "COMPLETED");
        Map<String, Object> ref = afterPing(ConditionRef.class, "COMPLETED");
        assertEquals(List.of("poll"), lambda.get("loops"));
        assertEquals(lambda.get("loops"), ref.get("loops"));
        assertEquals(lambda.get("passes"), ref.get("passes"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void aTaskMethodReferenceDoWhileInAJavaLoopIsInsideItLikeALambda() {
        List<String> lambda = (List<String>) metadata(fragment(InForLambda.class).get(0)).get("loops");
        List<String> ref = (List<String>) metadata(fragment(InForRef.class).get(0)).get("loops");
        assertEquals(2, lambda.size(), lambda.toString());
        assertTrue(lambda.get(0).startsWith("InForLambda_loop_"), lambda.get(0));
        assertEquals("poll", lambda.get(1));
        assertEquals(2, ref.size(), ref.toString());
        assertTrue(ref.get(0).startsWith("InForRef_loop_"), ref.get(0));
        assertEquals("poll", ref.get(1));
    }

    @Test
    void aTaskMethodReferenceDoWhileInADoWhileIsInsideItLikeALambda() {
        Map<String, Object> lambda = metadata(fragment(InDoWhileLambda.class).get(0));
        Map<String, Object> ref = metadata(fragment(InDoWhileRef.class).get(0));
        assertEquals(List.of("outer", "poll"), lambda.get("loops"));
        assertEquals(lambda.get("loops"), ref.get("loops"));
        assertEquals(lambda.get("passes"), ref.get("passes"));
    }

    @Test
    void anAsyncTaskMethodReferenceHasTheSiteOfTheAsyncCall() {
        assertTrue(String.valueOf(laneTask(AsyncLambda.class).get("site")).startsWith("MethodRefDrawingTest$AsyncLambda.lambda$run$"));
        assertTrue(String.valueOf(laneTask(AsyncRef.class).get("site")).startsWith("MethodRefDrawingTest$AsyncRef.run:"));
    }

    @Test
    void aFanOutTaskMethodReferenceHasTheSiteOfTheFanOutCall() {
        assertTrue(String.valueOf(laneTask(FanOutLambda.class).get("site")).startsWith("MethodRefDrawingTest$FanOutLambda.lambda$run$"));
        assertTrue(String.valueOf(laneTask(FanOutRef.class).get("site")).startsWith("MethodRefDrawingTest$FanOutRef.run:"));
    }
}
