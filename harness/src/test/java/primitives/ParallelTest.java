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

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

class ParallelTest {

    private final Parallel.Tasks tasks = spy(new Parallel.Tasks());
    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Parallel.class).tasks(tasks);

    @Test
    void lanesAndAFanOutPerItem() {
        TestRun<List<String>> run = env.start(Parallel::run, List.of("a", "b"));

        assertEquals(List.of("left", "right-1+right-2", "lone", "lane-a", "lane-b", "fan-a", "fan-b", "fan2-a", "fan2-b"),
                run.result());
        assertEquals(List.of("p_slow"), run.tasks("p_slow"));
        assertEquals(List.of("p_work", "p_work_2", "p_work_3", "p_work_4", "p_work_5", "p_work_6", "p_work_7",
                "p_work_8", "p_work_9"), run.tasks("p_work"));
        assertEquals(Map.of("label", "right-1+right-2"), run.inputOf("p_work_2"));
        assertEquals(Map.of("label", "fan-b"), run.inputOf("p_work_7"));
        // fanOut is a dynamic fork: named by_item, or after the call site
        assertTrue(run.ran("by_item"), String.valueOf(run.ranTasks()));
        assertTrue(run.ran("fanout"), String.valueOf(run.ranTasks()));
    }

    /** Main: "async is a FORK_JOIN", three of them: left/right, lone, and the lanes per item. */
    @Test
    void eachGroupOfAsyncLanesIsAForkOfItsOwn() {
        TestRun<List<String>> run = env.start(Parallel::run, List.of("a", "b"));

        assertEquals(List.of("fork", "fork_2", "fork_3"), run.tasks("fork"), String.valueOf(run.ranTasks()));
    }

    @Test
    void aFailedLaneFailsTheRunAtItsJoin() {
        env.task("p_work_2").terminal("right lane broke");

        TestRun<List<String>> run = env.start(Parallel::run, List.of("a", "b"));

        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, run::result);
        assertEquals("task p_work_2 FAILED_WITH_TERMINAL_ERROR: right lane broke", failure.getMessage());
        verify(tasks, never()).work("lone"); // nothing after the join ran
    }

    @Test
    void aFailedLaneReadWithGetFailsTheRunWithWhatItThrew() {
        env.task("p_work_3").terminal("lone lane broke");

        TestRun<List<String>> run = env.start(Parallel::run, List.of("a", "b"));

        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, run::result);
        assertEquals("task p_work_3 FAILED_WITH_TERMINAL_ERROR: lone lane broke", failure.getMessage());
        verify(tasks, never()).work("lane-a"); // nothing after the get ran
    }
}
