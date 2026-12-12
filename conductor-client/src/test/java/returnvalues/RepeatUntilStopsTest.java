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

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.OutputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.repeatUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A repeatUntil loop on a server stops at the first check whose result says done, wherever the
 * call's output keeps that result: at the top, under an {@code @OutputParam} name, under
 * {@code result} for a Boolean, or in an HTTP response body.
 */
class RepeatUntilStopsTest {

    public record Status(boolean done) {}

    public record Health(boolean healthy) {}

    static final Backoff THREE = Backoff.every(Duration.ofSeconds(1)).attempts(3);

    public static class Tasks {
        @WorkerTask("rs_plain")
        public Status plain(@InputParam("key") String key) {
            return new Status(true);
        }

        @WorkerTask("rs_named")
        public @OutputParam("status") Status named(@InputParam("key") String key) {
            return new Status(true);
        }

        @WorkerTask("rs_flag")
        public Boolean flag(@InputParam("key") String key) {
            return true;
        }

        @WorkerTask("rs_named_flag")
        public @OutputParam("ok") Boolean namedFlag(@InputParam("key") String key) {
            return true;
        }
    }

    public static class Plain {
        private final Tasks tasks;

        public Plain(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rs_plain_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(() -> tasks.plain(key), Status::done, THREE);
        }
    }

    public static class Named {
        private final Tasks tasks;

        public Named(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rs_named_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(() -> tasks.named(key), Status::done, THREE);
        }
    }

    public static class Flag {
        private final Tasks tasks;

        public Flag(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rs_flag_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(() -> tasks.flag(key), Boolean::booleanValue, THREE);
        }
    }

    public static class NamedFlag {
        private final Tasks tasks;

        public NamedFlag(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rs_named_flag_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(() -> tasks.namedFlag(key), Boolean::booleanValue, THREE);
        }
    }

    public static class Http {
        @Workflow(name = "rs_http_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(
                    () -> http("health").get("http://localhost:8080/health").as(Health.class), Health::healthy, THREE);
        }
    }

    public static class HttpFlag {
        @Workflow(name = "rs_http_flag_wf")
        public String run(@InputParam("key") String key) {
            return "" + repeatUntil(
                    () -> http("ready").get("http://localhost:8080/ready").as(Boolean.class), Boolean::booleanValue, THREE);
        }
    }

    private static DurableTestEnvironment server(Class<?> workflow) {
        return DurableTestEnvironment.inMemoryServer().workflows(workflow).tasks(new Tasks());
    }

    /** How many times the loop ran its check: poll_check__1, poll_check__2, and so on. */
    private static void ranOneCheck(TestRun<?> run) {
        long checks = run.ranTasks().stream().filter(r -> r.startsWith("poll_check")).count();
        assertEquals(1, checks, "the loop should stop at the first check; it ran " + run.ranTasks());
    }

    @Test
    void aPlainRecordStopsAtTheFirstDone() {
        try (DurableTestEnvironment env = server(Plain.class)) {
            TestRun<String> run = env.start(Plain::run, "k");
            assertEquals("Status[done=true]", run.result());
            ranOneCheck(run);
        }
    }

    @Test
    void anOutputParamRecordStopsAtTheFirstDone() {
        try (DurableTestEnvironment env = server(Named.class)) {
            TestRun<String> run = env.start(Named::run, "k");
            assertEquals("Status[done=true]", run.result());
            ranOneCheck(run);
        }
    }

    @Test
    void aBooleanStopsAtTheFirstTrue() {
        try (DurableTestEnvironment env = server(Flag.class)) {
            TestRun<String> run = env.start(Flag::run, "k");
            assertEquals("true", run.result());
            ranOneCheck(run);
        }
    }

    @Test
    void anOutputParamBooleanStopsAtTheFirstTrue() {
        try (DurableTestEnvironment env = server(NamedFlag.class)) {
            TestRun<String> run = env.start(NamedFlag::run, "k");
            assertEquals("true", run.result());
            ranOneCheck(run);
        }
    }

    @Test
    void anHttpRecordStopsAtTheFirstHealthyBody() {
        try (DurableTestEnvironment env = server(Http.class)) {
            env.http("health").respond("{\"healthy\": true}");
            TestRun<String> run = env.start(Http::run, "k");
            assertEquals("Health[healthy=true]", run.result());
            ranOneCheck(run);
        }
    }

    @Test
    void anHttpBooleanStopsAtTheFirstTrueBody() {
        try (DurableTestEnvironment env = server(HttpFlag.class)) {
            env.http("ready").respond("true");
            TestRun<String> run = env.start(HttpFlag::run, "k");
            assertEquals("true", run.result());
            ranOneCheck(run);
        }
    }
}
