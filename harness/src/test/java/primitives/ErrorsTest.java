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

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import primitives.Errors.Purchase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ErrorsTest {

    // Errors.Tasks counts p_flaky's attempts per key: a fresh one per test
    private final Errors.Tasks tasks = spy(new Errors.Tasks());
    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Errors.class).tasks(tasks);

    @Test
    void retriesAbsorbAFlakyTaskAndThePurchaseIsPaid() {
        TestRun<List<String>> run = env.start(Errors::run, new Purchase("ok", 50, false));

        assertEquals(List.of("ok after 3", "reserved seat", "reserved meal", "paid 50"), run.result());
        verify(tasks, times(3)).flaky("ok"); // the first attempt and its two retries
        assertEquals(List.of("p_flaky", "p_reserve", "p_reserve_2", "p_pay"), run.ranTasks());
    }

    @Test
    void aDeclinedPaymentIsNotRetriedAndIsCompensatedLastFirst() {
        TestRun<List<String>> run = env.start(Errors::run, new Purchase("no", 500, false));

        assertEquals(List.of("ok after 3", "reserved seat", "reserved meal", "p_pay FAILED_WITH_TERMINAL_ERROR",
                "released meal", "released seat"), run.result());
        verify(tasks, times(1)).pay(500); // retryCount = 3, but the error is terminal
        assertEquals(List.of("p_flaky", "p_reserve", "p_reserve_2", "p_pay", "p_release", "p_release_2"), run.ranTasks());
        assertEquals(Map.of("what", "meal"), run.inputOf("p_release"));
        assertEquals(Map.of("what", "seat"), run.inputOf("p_release_2"));
    }

    @Test
    void aDeclinedPaymentFailsTheRunWithItsReasonWhenAskedTo() {
        TestRun<List<String>> run = env.start(Errors::run, new Purchase("fail", 500, true));

        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, run::result);
        assertEquals("declined: ok after 3, reserved seat, reserved meal, p_pay FAILED_WITH_TERMINAL_ERROR, "
                + "released meal, released seat", failure.getMessage());
        // the compensation ran, last first, before the run failed
        InOrder undo = inOrder(tasks);
        undo.verify(tasks).release("meal");
        undo.verify(tasks).release("seat");
    }

    /** A failed run's steps, as a server's execution of it shows them. */
    @Test
    void aFailedRunShowsTheStepsItRan() {
        TestRun<List<String>> run = env.start(Errors::run, new Purchase("fail", 500, true));
        assertThrows(WorkflowFailedException.class, run::result);

        assertEquals(List.of("p_flaky", "p_reserve", "p_reserve_2", "p_pay", "p_release", "p_release_2"), run.ranTasks());
    }

    @Test
    void aPaymentThatKeepsFailingIsRetriedThenCompensated() {
        AtomicInteger attempts = new AtomicInteger();
        env.task("p_pay").answer(input -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("gateway timeout");
        });

        TestRun<List<String>> run = env.start(Errors::run, new Purchase("retry", 50, false));

        assertEquals(List.of("ok after 3", "reserved seat", "reserved meal", "p_pay FAILED", "released meal",
                "released seat"), run.result());
        assertEquals(4, attempts.get()); // the first attempt and p_pay's three retries
    }

    @Test
    void aFailedSecondReservationUndoesOnlyTheFirst() {
        env.task("p_reserve_2").terminal("no meals left");

        TestRun<List<String>> run = env.start(Errors::run, new Purchase("meal", 50, false));

        assertEquals(List.of("ok after 3", "reserved seat", "p_reserve_2 FAILED_WITH_TERMINAL_ERROR", "released seat"),
                run.result());
        assertFalse(run.ran("p_pay"));
        assertEquals(List.of("p_flaky", "p_reserve", "p_reserve_2", "p_release"), run.ranTasks());
    }

    @Test
    void aFlakyTaskThatNeverRecoversFailsTheRunAfterItsRetries() {
        AtomicInteger attempts = new AtomicInteger();
        env.task("p_flaky").answer(input -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("still down");
        });

        TestRun<List<String>> run = env.start(Errors::run, new Purchase("down", 50, false));

        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, run::result);
        assertEquals("task p_flaky FAILED: still down", failure.getMessage());
        assertEquals(3, attempts.get()); // retryCount = 2
        verify(tasks, never()).reserve(anyString());
    }
}
