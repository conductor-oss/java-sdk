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
package examples;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link Reuse} hosts no task: both run on {@link ExistingWorkers}, another team's process. Here
 * each is answered with {@code env.task(name)} as that worker answers: {@code result} is
 * {@code <prefix>:<sku>}, beside the worker's pid.
 */
class ReuseTest {

    private static DurableTestEnvironment env() {
        DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Reuse.class);
        env.task("legacy_lookup").answer(input -> Map.of("result", "looked-up:" + input.get("sku"), "workerPid", 4242));
        env.task("legacy_enrich").answer(input -> Map.of("result", "enriched:" + input.get("sku"), "workerPid", 4242));
        return env;
    }

    @Test
    void callsBothWorkersOneByNameOneTyped() {
        try (DurableTestEnvironment env = env()) {
            TestRun<String> run = env.start(Reuse::run, "sku-1");

            assertEquals("looked-up:sku-1 / enriched:sku-1", run.result());
            assertEquals(List.of("legacy_lookup", "legacy_enrich"), run.ranTasks());
            assertEquals(Map.of("sku", "sku-1"), run.inputOf("legacy_lookup"));
            assertEquals(Map.of("sku", "sku-1"), run.inputOf("legacy_enrich"));
        }
    }

    @Test
    void aWorkerThatRecoversOnARetryCompletesTheTask() {
        try (DurableTestEnvironment env = env()) {
            AtomicInteger attempts = new AtomicInteger();
            env.task("legacy_enrich").answer(input -> {
                if (attempts.incrementAndGet() == 1) {
                    throw new IllegalStateException("enrichment service warming up");
                }
                return Map.of("result", "enriched:" + input.get("sku"));
            });

            assertEquals("looked-up:sku-2 / enriched:sku-2", env.start(Reuse::run, "sku-2").result());
            assertEquals(2, attempts.get());
        }
    }

    @Test
    void aWorkerThatKeepsFailingFailsTheWorkflow() {
        try (DurableTestEnvironment env = env()) {
            env.task("legacy_lookup").fail("catalog unavailable");

            WorkflowFailedException failure =
                    assertThrows(WorkflowFailedException.class, () -> env.start(Reuse::run, "sku-3").result());
            assertEquals("task legacy_lookup FAILED: catalog unavailable", failure.getMessage());
        }
    }

    @Test
    void aTerminalErrorFailsTheWorkflowWithoutRetries() {
        try (DurableTestEnvironment env = env()) {
            env.task("legacy_enrich").terminal("unknown sku");

            WorkflowFailedException failure =
                    assertThrows(WorkflowFailedException.class, () -> env.start(Reuse::run, "sku-4").result());
            assertEquals("task legacy_enrich FAILED_WITH_TERMINAL_ERROR: unknown sku", failure.getMessage());
        }
    }
}
