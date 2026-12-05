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
package org.conductoross.conductor.sdk.testing;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.Entries;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The retries a workflow gives a server step are the ones the server applies, or are refused. */
class RetryConfigTest {

    public static class Fetch {
        @Workflow(name = "rc_fetch")
        public String run(@InputParam("retries") int retries) {
            try {
                return Conductor.http("rc_get").retries(retries, Duration.ofMillis(1500)).get("http://api.test/a")
                        .as(String.class);
            } catch (TaskFailure e) {
                return "failed";
            }
        }
    }

    public static class Ask {
        @Workflow(name = "rc_ask")
        public String run(@InputParam("retries") int retries) {
            try {
                return Conductor.llm("rc_llm").model("openai/gpt-5").retries(retries, Duration.ZERO).prompt("hi")
                        .as(String.class);
            } catch (TaskFailure e) {
                return "failed";
            }
        }
    }

    @Test
    void anHttpCallRunsOnceMoreThanItsRetriesWithTheDelayRoundedUpToWholeSeconds() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(Fetch.class);
            env.http("rc_get").fail("connection refused");
            for (int retries : new int[] {0, 2}) {
                TestRun<String> run = env.start(Fetch::run, retries);
                assertEquals("failed", run.result());
                List<ServerEngine.Row> attempts = attempts(env, run, "rc_get");
                assertEquals(retries + 1, attempts.size(), run.describe());
                assertEquals(2, ((Number) definition(attempts.get(0)).get("retryDelaySeconds")).intValue());
            }
        }
    }

    @Test
    void anAiCallKeepsItsRetriesAndAZeroDelayAndRefusesNoRetries() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(Ask.class);
            env.llm("rc_llm").fail("rate limited");
            TestRun<String> run = env.start(Ask::run, 1);
            assertEquals("failed", run.result());
            List<ServerEngine.Row> attempts = attempts(env, run, "rc_llm");
            assertEquals(2, attempts.size(), run.describe());
            assertEquals(0, ((Number) definition(attempts.get(0)).get("retryDelaySeconds")).intValue());
        }
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Ask.class);
                env.llm("rc_llm").respond("hello");
                // the server would make 0 into 3 retries: refused where the code says it
                WorkflowFailedException e = assertThrows(WorkflowFailedException.class, () -> env.start(Ask::run, 0).result());
                assertTrue(e.getMessage().contains("retries of an AI call must be 1 or more"), e.getMessage());
            }
        }
    }

    @Test
    void retryCountsAndDelaysAreCheckedAndDelaysRoundUp() {
        assertEquals(0, Entries.retryDelaySeconds(Duration.ZERO));
        assertEquals(1, Entries.retryDelaySeconds(Duration.ofMillis(1)));
        assertEquals(2, Entries.retryDelaySeconds(Duration.ofSeconds(2)));
        assertEquals(3, Entries.retryDelaySeconds(Duration.ofMillis(2001)));
        assertThrows(IllegalArgumentException.class, () -> Entries.retryDelaySeconds(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> Entries.retryDelaySeconds(null));
        assertThrows(IllegalArgumentException.class, () -> Conductor.http("x").retries(-1, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> Conductor.mcp("x").retries(0, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> Conductor.agent("x").retries(0, Duration.ZERO));
        Conductor.http("x").retries(0, Duration.ZERO); // no retries is valid for HTTP
    }

    private static List<ServerEngine.Row> attempts(DurableTestEnvironment env, TestRun<?> run, String ref) {
        InMemoryServer server = env.server();
        return server.call(() -> server.engine.runs.get(run.workflowId()).rows.stream()
                .filter(r -> r.ref.equals(ref))
                .toList());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> definition(ServerEngine.Row row) {
        return (Map<String, Object>) row.entry.get("taskDefinition");
    }
}
