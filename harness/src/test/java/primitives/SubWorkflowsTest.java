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

class SubWorkflowsTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(SubWorkflows.class, SubWorkflows.Child.class)
            .tasks(new SubWorkflows.Tasks());

    @Test
    void aChildThenTwoSideBySideAndTwoStartedWithoutWaiting() {
        TestRun<String> run = env.start(SubWorkflows::run, 3);

        assertEquals("6/12/14", run.result());
        // three SUB_WORKFLOW steps, and two START_WORKFLOW (typed and by name)
        assertEquals(List.of("p_child", "p_child_2", "p_child_3"), run.tasks("p_child"));
        assertEquals(List.of("start_p_child", "start_p_child_2"), run.tasks("start_p_child"));
    }

    @Test
    void theChildOnItsOwnDoublesItsInput() {
        TestRun<Integer> run = env.start(SubWorkflows.Child::run, new SubWorkflows.Doubling(21));

        assertEquals(42, run.result());
        assertEquals(List.of("p_double"), run.ranTasks());
        assertEquals(Map.of("n", 21), run.inputOf("p_double"));
    }

    @Test
    void aChildThatFailsFailsTheParent() {
        env.task("p_double").terminal("cannot double");

        TestRun<String> run = env.start(SubWorkflows::run, 3);

        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, run::result);
        assertTrue(failure.getMessage().contains("cannot double"), failure.getMessage());
    }

    @Test
    void aChildThatTimesOutIsCaughtAsWorkflowFailedException() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer()
                .workflows(SubWorkflows.class, SubWorkflows.SlowChild.class)) {
            TestRun<String> run = server.start(SubWorkflows::runCatchingTimeout, 3);

            String result = run.result();
            assertTrue(result.startsWith("child failed: "), result);
            assertTrue(result.contains("timed out"), result);
        }
    }

    @Test
    void aTimedOutChildIsCaughtAsWorkflowFailedException() {
        DurableTestEnvironment timedOut =
                DurableTestEnvironment.inMemory()
                        .workflows(SubWorkflows.class, SubWorkflows.TimedOutChild.class);
        try (timedOut) {
            TestRun<String> run = timedOut.start(SubWorkflows::runCatchingTimedOutChild, 3);

            assertEquals("child failed: TIMED_OUT: child timed out", run.result());
        }
    }
}
