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

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every wait of {@code awaitCondition} is named {@code condition}, whatever its reference name: a
 * Java loop's passes number the reference (condition, condition_2), and the UI folds a loop's passes
 * by call site and name, as it does {@code sleep}'s.
 */
class ConditionWaitNameTest {

    public static class Polls {
        @Workflow(name = "cw_polls")
        public String run(@InputParam("rounds") int rounds) {
            int timedOut = 0;
            for (int i = 0; i < rounds; i++) {
                if (!Conductor.awaitCondition(() -> false, Duration.ofSeconds(1))) {
                    timedOut++;
                }
            }
            return timedOut + " timed out";
        }
    }

    @Test
    void eachPassOfALoopWaitsUnderTheSameName() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Polls.class)) {
            TestRun<String> run = env.start(Polls::run, 3);
            assertEquals("3 timed out", run.result());
            InMemoryServer server = env.server();
            List<List<Object>> waits = server.call(() -> server.engine.runs.get(run.workflowId()).rows.stream()
                    .filter(r -> "WAIT".equals(r.type))
                    .map(r -> List.<Object>of(r.ref, String.valueOf(r.entry.get("name"))))
                    .toList());
            assertEquals(List.of(
                    List.of("condition", "condition"),
                    List.of("condition_2", "condition"),
                    List.of("condition_3", "condition")), waits);
        }
    }
}
