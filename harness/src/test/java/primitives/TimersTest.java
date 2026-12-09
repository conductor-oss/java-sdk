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

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import primitives.Timers.Ticks;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TimersTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(Timers.class).tasks(new Timers.Tasks());

    /** Main: "timers: slept, then gave up waiting". */
    @Test
    void sleepsThenGivesUpWaiting() {
        assertEquals("waited and timed out", env.start(Timers::run, new Ticks(2)).result());
    }

    @Test
    void oneWaitPerSleepOneForSleepUntilAndOneForTheCondition() {
        TestRun<String> run = env.start(Timers::run, new Ticks(2));

        run.result();
        assertEquals(List.of("now", "sleep", "p_tick", "sleep_2", "p_tick_2", "sleep_until", "condition", "now_2"),
                run.ranTasks());
        assertEquals(Map.of("n", 1), run.inputOf("p_tick"));
        assertEquals(Map.of("n", 2), run.inputOf("p_tick_2"));
    }

    @Test
    void noTicksMeansNoSleepsInTheLoop() {
        TestRun<String> run = env.start(Timers::run, new Ticks(0));

        run.result();
        assertEquals(List.of("now", "sleep_until", "condition", "now_2"), run.ranTasks());
    }
}
