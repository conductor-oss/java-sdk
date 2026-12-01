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
package durability;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The native workflow {@link Latency} measures: ten sequential steps, each adding one. */
class LatencyTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(Latency.class).tasks(new Latency.Tasks());

    @Test
    void tenStepsOneAfterAnother() {
        TestRun<Integer> run = env.start(Latency::ten, 0);

        assertEquals(10, run.result());
        assertEquals(List.of("lat_step", "lat_step_2", "lat_step_3", "lat_step_4", "lat_step_5",
                "lat_step_6", "lat_step_7", "lat_step_8", "lat_step_9", "lat_step_10"), run.ranTasks());
        assertEquals(Map.of("i", 0), run.inputOf("lat_step"));
        assertEquals(Map.of("i", 4), run.inputOf("lat_step_5"));
        assertEquals(Map.of("i", 9), run.inputOf("lat_step_10"));
    }

    @Test
    void eachStepTakesThePreviousOnesResult() {
        assertEquals(15, env.start(Latency::ten, 5).result());
    }

    @Test
    void aStepThatFailsForGoodFailsTheWorkflow() {
        DurableTestEnvironment failing = DurableTestEnvironment.inMemory().workflows(Latency.class);
        failing.task("lat_step").respond(1);
        failing.task("lat_step_4").terminal("worker gone");

        WorkflowFailedException failure =
                assertThrows(WorkflowFailedException.class, () -> failing.start(Latency::ten, 0).result());
        assertEquals("task lat_step_4 FAILED_WITH_TERMINAL_ERROR: worker gone", failure.getMessage());
    }
}
