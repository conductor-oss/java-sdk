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
package remotetasks;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Workers that run in another service, answered in the in-memory test environment with {@code
 * env.task(name)}: no task object, no server.
 */
class RemoteTaskStubTest {

    public record Receipt(String id, int cents) {}

    /** Another team's payment worker: only its signature is here. */
    public interface Payments {
        @WorkerTask("rt_charge")
        Receipt charge(@InputParam("order") String order, @InputParam("cents") int cents);
    }

    public static class Checkout {
        private final Payments payments;

        public Checkout(Payments payments) {
            this.payments = payments;
        }

        @Workflow(name = "rt_checkout")
        public String run(@InputParam("order") String order) {
            Receipt receipt;
            try {
                receipt = payments.charge(order, 500);
            } catch (TaskFailure e) {
                return "not charged (" + e.getStatus() + "): " + e.getReason();
            }
            Map<String, Object> shipped =
                    Conductor.task("rt_ship").input("order", order).input("receipt", receipt.id()).asMap();
            return receipt.id() + "/" + receipt.cents() + "/" + shipped.get("tracking");
        }
    }

    public static class TwoQuotes {
        @Workflow(name = "rt_two_quotes")
        public String run(@InputParam("qty") int qty) {
            int first = Conductor.task("rt_quote").input("qty", qty).as(Integer.class);
            int second = Conductor.task("rt_quote").input("qty", qty * 2).as(Integer.class);
            return first + "+" + second;
        }
    }

    @Test
    void aTaskInterfaceAndATaskByNameAreAnsweredByTheirStubs() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(Checkout.class);
            env.task("rt_charge").respond(new Receipt("r-1", 500));
            env.task("rt_ship").respond(Map.of("tracking", "t-9"));

            TestRun<String> run = env.start(Checkout::run, "o-1");

            assertEquals("r-1/500/t-9", run.result());
            assertEquals(List.of("rt_charge", "rt_ship"), run.ranTasks());
            assertEquals(Map.of("order", "o-1", "cents", 500), run.inputOf("rt_charge"));
            assertEquals(Map.of("order", "o-1", "receipt", "r-1"), run.inputOf("rt_ship"));
        }
    }

    @Test
    void anAnswerIsComputedFromTheInputAndANumberedNameAnswersOneCall() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(TwoQuotes.class);
            env.task("rt_quote").answer(input -> ((Number) input.get("qty")).intValue() * 10);
            assertEquals("30+60", env.start(TwoQuotes::run, 3).result());

            env.task("rt_quote_2").respond(7);
            TestRun<String> run = env.start(TwoQuotes::run, 3);
            assertEquals("30+7", run.result());
            assertEquals(Map.of("qty", 6), run.inputOf("rt_quote_2"));
        }
    }

    @Test
    void aFailingWorkerIsRetriedAsTheServerRetriesItThenTheTaskFails() {
        AtomicInteger attempts = new AtomicInteger();
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(Checkout.class);
            env.task("rt_charge").answer(input -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("gateway timeout");
            });

            assertEquals("not charged (FAILED): gateway timeout", env.start(Checkout::run, "o-1").result());
            assertEquals(4, attempts.get()); // the first attempt and 3 retries, the default
        }
    }

    @Test
    void aWorkerThatSucceedsOnARetryCompletesTheTask() {
        AtomicInteger attempts = new AtomicInteger();
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(Checkout.class);
            env.task("rt_charge").answer(input -> {
                if (attempts.incrementAndGet() < 3) {
                    throw new IllegalStateException("gateway timeout");
                }
                return new Receipt("r-3", 500);
            });
            env.task("rt_ship").respond(Map.of("tracking", "t-1"));

            assertEquals("r-3/500/t-1", env.start(Checkout::run, "o-1").result());
            assertEquals(3, attempts.get());
        }
    }

    @Test
    void aFailureAndATerminalFailureReachTheCode() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(Checkout.class);
            env.task("rt_charge").fail("card declined");
            assertEquals("not charged (FAILED): card declined", env.start(Checkout::run, "o-1").result());

            AtomicInteger attempts = new AtomicInteger();
            env.task("rt_charge").answer(input -> {
                attempts.incrementAndGet();
                throw new NonRetryableException("card stolen");
            });
            TestRun<String> run = env.start(Checkout::run, "o-2");
            assertEquals("not charged (FAILED_WITH_TERMINAL_ERROR): card stolen", run.result());
            assertEquals(1, attempts.get());
            assertFalse(run.ran("rt_ship"));

            env.task("rt_charge").terminal("account closed");
            assertEquals("not charged (FAILED_WITH_TERMINAL_ERROR): account closed", env.start(Checkout::run, "o-3").result());
        }
    }

    @Test
    void aTaskWithNeitherAStubNorATaskObjectSaysHowToStubIt() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(TwoQuotes.class);
            // in memory the run stops at once; on the in-memory server the task waits for a worker forever
            Throwable e = assertThrows(Throwable.class, () -> env.start(TwoQuotes::run, 1).result());
            assertTrue(String.valueOf(e.getMessage()).contains("env.task(\"rt_quote\")"), e.getMessage());
        }
    }
}
