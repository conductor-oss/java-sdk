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
package primitives;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoopsTest {

    // Loops.Tasks counts polls per key: a fresh one per test
    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(Loops.class).tasks(new Loops.Tasks());

    @Test
    void everyLoopRunsItsPasses() {
        TestRun<List<String>> run = env.start(Loops::run, "loops-1");

        assertEquals(List.of("for-1", "for-2", "each-a", "each-b", "checked 3", "do-1", "do-2",
                "1x1", "1x2", "2x1", "2x2", "attempt-1", "attempt-2", "attempt-3", "x", "y", "z", "polled 3"),
                run.result());

        // the Java loops' calls, numbered in the order they ran
        assertEquals(13, run.tasks("p_step").size());
        assertEquals(Map.of("label", "1x2"), run.inputOf("p_step_8"));            // inside both nested loops
        assertEquals(Map.of("label", "attempt-2"), run.inputOf("p_step_12"));     // the second pass of retry_until_ok
        assertEquals(Map.of("label", "attempt-3"), run.inputOf("p_step_13"));
        // the while's condition called p_check until done
        assertEquals(List.of("p_check", "p_check_2", "p_check_3"), run.tasks("p_check"));
        assertEquals(Map.of("key", "loops-1", "check", 3), run.inputOf("p_check_3"));
        // forEach and repeatUntil are loops the server runs
        assertTrue(run.ran("labels"), String.valueOf(run.ranTasks()));
        assertTrue(run.ran("poll"), String.valueOf(run.ranTasks()));
    }

    @Test
    void repeatUntilGivesUpAfterItsAttemptsWithTheLastResult() {
        AtomicInteger polls = new AtomicInteger();
        env.task("p_poll").answer(input -> new Loops.Status(polls.incrementAndGet(), false));

        List<String> out = env.start(Loops::run, "never-done").result();

        assertEquals("polled 10", out.get(out.size() - 1));
        assertEquals(10, polls.get());
    }
}
