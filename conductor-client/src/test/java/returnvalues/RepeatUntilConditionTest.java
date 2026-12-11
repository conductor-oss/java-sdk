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
package returnvalues;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.OutputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.repeatUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;

@SuppressWarnings("unchecked")
class RepeatUntilConditionTest {

    public record Status(boolean done) {}

    public record Health(boolean healthy) {}

    static final Backoff THREE = Backoff.every(Duration.ofSeconds(1)).attempts(3);

    public static class Tasks {
        @WorkerTask("rc_plain")
        public Status plain(@InputParam("key") String key) {
            return new Status(true);
        }

        final AtomicInteger namedRuns = new AtomicInteger();

        @WorkerTask("rc_named")
        public @OutputParam("status") Status named(@InputParam("key") String key) {
            namedRuns.incrementAndGet();
            return new Status(true);
        }

        @WorkerTask("rc_flag")
        public Boolean flag(@InputParam("key") String key) {
            return true;
        }
    }

    public static class Plain {
        private final Tasks tasks;

        public Plain(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rc_plain_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(() -> tasks.plain(key), Status::done, THREE);
        }
    }

    public static class Named {
        private final Tasks tasks;

        public Named(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rc_named_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(() -> tasks.named(key), Status::done, THREE);
        }
    }

    public static class Http {
        @Workflow(name = "rc_http_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(
                    () -> http("health").get("http://localhost:8080/health").as(Health.class), Health::healthy, THREE);
        }
    }

    public static class Flag {
        private final Tasks tasks;

        public Flag(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rc_flag_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(() -> tasks.flag(key), Boolean::booleanValue, THREE);
        }
    }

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

    private static Execution execution(Object defTasks, List<Map<String, Object>> tasks, Map<String, Object> bootstrap) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", Map.of("key", "k"));
        json.put("workflowDefinition", Map.of("name", "rc", "tasks", defTasks));
        json.put("tasks", tasks);
        json.put("nativeState", Map.of("bootstrap", bootstrap));
        return new Execution(json);
    }

    private static Map<String, Object> task(String ref, String type, String status, int seq) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("taskId", "id-" + ref);
        t.put("referenceTaskName", ref);
        t.put("taskType", type);
        t.put("status", status);
        t.put("seq", seq);
        t.put("outputData", Map.of());
        t.put("workflowTask", Map.of("type", type));
        return t;
    }

    private static Map<String, Object> started(Class<?> workflow) {
        WorkflowSpec spec = WorkflowSpec.of(workflow).get(0);
        return new Replayer(spec, spec.newInstance(), execution(List.of(), List.of(), marker(0)))
                .process("main", 1)
                .output;
    }

    private static String condition(Class<?> workflow) {
        List<Map<String, Object>> fragment = (List<Map<String, Object>>) started(workflow).get("fragment");
        return (String) fragment.get(0).get("loopCondition");
    }

    @Test
    void aPlainRecordIsReadAtTheTopOfTheOutput() {
        assertEquals("$.poll_check['done'] != true && $.poll['iteration'] < 3", condition(Plain.class));
    }

    @Test
    void anOutputParamResultIsReadBelowItsName() {
        assertEquals(
                "($.poll_check['status'] || {})['done'] != true && $.poll['iteration'] < 3", condition(Named.class));
    }

    @Test
    void anHttpResultIsReadInTheResponseBody() {
        assertEquals(
                "(($.poll_check['response'] || {})['body'] || {})['healthy'] != true && $.poll['iteration'] < 3",
                condition(Http.class));
    }

    @Test
    void theInMemoryServerStopsAnOutputParamLoopOnTheFirstDone() {
        Tasks tasks = new Tasks();
        try (DurableTestEnvironment env =
                DurableTestEnvironment.inMemoryServer().workflows(Named.class).tasks(tasks)) {
            assertEquals("Status[done=true]", env.conductor().start(Named::run, "k").result(Duration.ofSeconds(30)));
            assertEquals(1, tasks.namedRuns.get());
        }
    }

    @Test
    void theInMemoryServerReadsAnHttpLoopInTheResponseBody() {
        try (DurableTestEnvironment env =
                DurableTestEnvironment.inMemoryServer().workflows(Http.class).tasks(new Tasks())) {
            env.http("health").respond("{\"healthy\": true}");
            assertEquals("Health[healthy=true]", env.conductor().start(Http::run, "k").result(Duration.ofSeconds(30)));
        }
    }
}
