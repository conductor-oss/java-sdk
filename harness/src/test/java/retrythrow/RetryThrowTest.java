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
package retrythrow;

import java.util.List;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RetryThrow}: on the same code a run fails where the code threw, every time. The retry of
 * the failed execution itself, and what it leaves drawn, need a server.
 */
class RetryThrowTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(RetryThrow.class).tasks(new RetryThrow.Tasks());

    @Test
    void throwingAfterAnIfFailsTheWorkflowAndFailsAgainOnTheSameCode() {
        for (int run = 1; run <= 2; run++) {
            WorkflowFailedException failure = assertThrows(WorkflowFailedException.class,
                    () -> env.start(RetryThrow::switchThenThrow, "1").result());
            assertEquals("IllegalStateException: boom", failure.getMessage(), "run " + run);
        }
    }

    @Test
    void throwingAfterStartingALaneFailsTheWorkflowAndFailsAgainOnTheSameCode() {
        for (int run = 1; run <= 2; run++) {
            WorkflowFailedException failure = assertThrows(WorkflowFailedException.class,
                    () -> env.start(RetryThrow::asyncThenThrow, "1").result());
            assertEquals("IllegalStateException: boom", failure.getMessage(), "run " + run);
        }
    }

    @Test
    void anEmptyInputGoesPastTheIfAndCompletes() {
        TestRun<String> run = env.start(RetryThrow::switchThenThrow, "");

        assertEquals("a()", run.result());
        assertEquals(List.of("rt_a"), run.ranTasks());
    }

    @Test
    void anEmptyInputStartsTheLaneAndCompletesWithoutWaitingForIt() {
        TestRun<String> run = env.start(RetryThrow::asyncThenThrow, "");

        assertEquals("a()", run.result());
        assertTrue(run.ran("rt_a"));
        assertTrue(run.ran("rt_b"));
        assertFalse(run.ran("rt_b_2"));
    }
}
