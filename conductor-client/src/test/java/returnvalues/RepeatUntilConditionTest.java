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
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.Execution;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.OutputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.repeatUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SuppressWarnings("unchecked")
class RepeatUntilConditionTest {

    public record Status(boolean done) {}

    public record Health(boolean healthy) {}

    static final Backoff THREE = Backoff.every(Duration.ofSeconds(1)).attempts(3);

    static final String REFUSED =
            "IllegalArgumentException: repeatUntil needs a result with properties, not java.lang.String";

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

        final AtomicInteger flagRuns = new AtomicInteger();

        @WorkerTask("rc_flag")
        public Boolean flag(@InputParam("key") String key) {
            flagRuns.incrementAndGet();
            return true;
        }

        final AtomicInteger namedFlagRuns = new AtomicInteger();

        @WorkerTask("rc_named_flag")
        public @OutputParam("ok") Boolean namedFlag(@InputParam("key") String key) {
            namedFlagRuns.incrementAndGet();
            return true;
        }

        @WorkerTask("rc_word")
        public String word(@InputParam("key") String key) {
            return "ready";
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

    public static class NamedFlag {
        private final Tasks tasks;

        public NamedFlag(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rc_named_flag_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(() -> tasks.namedFlag(key), Boolean::booleanValue, THREE);
        }
    }

    public static class HttpFlag {
        @Workflow(name = "rc_http_flag_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(
                    () -> http("ready").get("http://localhost:8080/ready").as(Boolean.class), Boolean::booleanValue, THREE);
        }
    }

    public static class Word {
        private final Tasks tasks;

        public Word(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rc_word_wf")
        public String run(@InputParam("key") String key) {
            return repeatUntil(() -> tasks.word(key), String::isEmpty, THREE);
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

    /** How many times the loop ran its check: poll_check__1, poll_check__2, and so on. */
    private static long checks(TestRun<?> run) {
        return run.ranTasks().stream().filter(r -> r.startsWith("poll_check")).count();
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
    void aBooleanResultIsReadUnderResult() {
        assertEquals("$.poll_check['result'] != true && $.poll['iteration'] < 3", condition(Flag.class));
    }

    @Test
    void aNamedBooleanIsReadBelowItsName() {
        assertEquals("$.poll_check['ok'] != true && $.poll['iteration'] < 3", condition(NamedFlag.class));
    }

    @Test
    void anHttpBooleanIsReadInTheResponseBody() {
        assertEquals(
                "($.poll_check['response'] || {})['body'] != true && $.poll['iteration'] < 3", condition(HttpFlag.class));
    }

    @Test
    void theInMemoryServerStopsANamedBooleanLoopOnTheFirstTrue() {
        Tasks tasks = new Tasks();
        try (DurableTestEnvironment env =
                DurableTestEnvironment.inMemoryServer().workflows(NamedFlag.class).tasks(tasks)) {
            assertEquals("true", env.conductor().start(NamedFlag::run, "k").result(Duration.ofSeconds(30)));
            assertEquals(1, tasks.namedFlagRuns.get());
        }
    }

    @Test
    void theInMemoryServerReadsAnHttpBooleanInTheResponseBody() {
        try (DurableTestEnvironment env =
                DurableTestEnvironment.inMemoryServer().workflows(HttpFlag.class).tasks(new Tasks())) {
            env.http("ready").respond("true");
            TestRun<String> run = env.start(HttpFlag::run, "k");
            assertEquals("true", run.result());
            assertEquals(1, checks(run), run.ranTasks().toString());
        }
    }

    @Test
    void aBooleanResultStopsOnTheFirstTrueInMemory() {
        Tasks tasks = new Tasks();
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(Flag.class).tasks(tasks);
            assertEquals("true", env.start(Flag::run, "k").result());
            assertEquals(1, tasks.flagRuns.get());
        }
    }

    @Test
    void theInMemoryServerStopsABooleanLoopOnTheFirstTrue() {
        Tasks tasks = new Tasks();
        try (DurableTestEnvironment env =
                DurableTestEnvironment.inMemoryServer().workflows(Flag.class).tasks(tasks)) {
            assertEquals("true", env.conductor().start(Flag::run, "k").result(Duration.ofSeconds(30)));
            assertEquals(1, tasks.flagRuns.get());
        }
    }

    @Test
    void aSimpleValueIsRefusedAgainstAServer() {
        Map<String, Object> error = (Map<String, Object>) started(Word.class).get("error");
        assertNotNull(error);
        assertEquals(REFUSED, error.get("message"));
    }

    @Test
    void aSimpleValueIsRefusedInMemoryToo() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(Word.class).tasks(new Tasks());
            WorkflowFailedException e =
                    assertThrows(WorkflowFailedException.class, () -> env.start(Word::run, "k").result());
            assertEquals(REFUSED, e.getMessage());
        }
    }

    @Test
    void aLoopThatAlreadyRunsIsNotRefused() {
        WorkflowSpec spec = WorkflowSpec.of(Word.class).get(0);
        Object definition = List.of(Map.of(
                "name", "poll",
                "taskReferenceName", "poll",
                "type", "DO_WHILE",
                "metadata", Map.of("lane", "main", "continuation", 2)));
        Map<String, Object> loop = task("poll", "DO_WHILE", "COMPLETED", 1);
        loop.put("workflowTask", Map.of("type", "DO_WHILE", "metadata", Map.of("lane", "main", "continuation", 2)));
        loop.put("continuation", marker(0));
        Map<String, Object> lastCheck = task("poll_check__3", "rc_word", "COMPLETED", 2);
        lastCheck.put("outputData", Map.of("result", "ready"));

        Replayer.Outcome out = new Replayer(
                        spec, spec.newInstance(), execution(definition, List.of(loop, lastCheck), marker(1)))
                .process("main", 2);

        assertEquals(Map.of("result", "ready"), out.output.get("result"));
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
            TestRun<String> run = env.start(Http::run, "k");
            assertEquals("Health[healthy=true]", run.result());
            assertEquals(1, checks(run), run.ranTasks().toString());
        }
    }
}
