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
package teardownfixture;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Workflow code for {@code LaneTeardownTest}: what code can do with the error that unwinds its lane
 * when the worker drops the execution from memory. Outside the SDK's packages, so that the SDK
 * takes it for workflow code, as it takes a user's.
 */
public final class TeardownCode {

    private TeardownCode() {}

    public static final Tasks TASKS = Conductor.stub(Tasks.class);

    public static class Tasks {
        @WorkerTask("lt_step")
        public String step(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("lt_undo")
        public void undo(@InputParam("x") String x) {}
    }

    /** Retries a task on any Throwable: it catches the teardown too, and calls again. */
    public static class CatchesThrowable {
        public static volatile Thread lane;
        public static final AtomicInteger caught = new AtomicInteger();

        @Workflow(name = "lt_catches_throwable")
        public String run() {
            lane = Thread.currentThread();
            while (true) {
                try {
                    return TASKS.step("x");
                } catch (Throwable t) {
                    caught.incrementAndGet();
                }
            }
        }
    }

    /** Throws its own exception for anything the task call throws. */
    public static class WrapsAndRethrows {
        public static volatile Thread lane;

        @Workflow(name = "lt_wraps_and_rethrows")
        public String run() {
            lane = Thread.currentThread();
            try {
                return TASKS.step("x");
            } catch (Throwable t) {
                throw new IllegalStateException("step failed", t);
            }
        }
    }

    /** Returns a value of its own for anything the task call throws. */
    public static class ReturnsAFallback {
        public static volatile Thread lane;

        @Workflow(name = "lt_returns_a_fallback")
        public String run() {
            lane = Thread.currentThread();
            try {
                return TASKS.step("x");
            } catch (Throwable t) {
                return "fallback";
            }
        }
    }

    /** The retry written with doWhile: its body catches the teardown, and the loop goes round. */
    public static class DoWhileBodyCatches {
        public static volatile Thread lane;
        /** Times the loop's condition was asked. */
        public static final AtomicInteger asked = new AtomicInteger();

        @Workflow(name = "lt_dowhile_body_catches")
        public String run() {
            lane = Thread.currentThread();
            String[] result = {null};
            Conductor.doWhile("retry", () -> {
                try {
                    result[0] = TASKS.step("x");
                } catch (Throwable t) {
                    // try again
                }
            }, () -> {
                asked.incrementAndGet();
                return result[0] == null;
            });
            return result[0];
        }
    }

    /** A doWhile whose condition calls the task and catches: the loop is told to go round. */
    public static class DoWhileConditionCatches {
        public static volatile Thread lane;

        @Workflow(name = "lt_dowhile_condition_catches")
        public String run() {
            lane = Thread.currentThread();
            int[] passes = {0};
            Conductor.doWhile("settle", () -> passes[0]++, () -> {
                try {
                    return TASKS.step("settled?").isEmpty();
                } catch (Throwable t) {
                    return true;
                }
            });
            return "passes: " + passes[0];
        }
    }

    /** Waits for a condition that asks a task, and takes anything the question throws for "not yet". */
    public static class ConditionCatches {
        public static volatile Thread lane;

        @Workflow(name = "lt_condition_catches")
        public String run() {
            lane = Thread.currentThread();
            boolean settled = Conductor.awaitCondition(() -> {
                try {
                    return !TASKS.step("settled?").isEmpty();
                } catch (Throwable t) {
                    return false;
                }
            }, Duration.ofMinutes(1));
            return "settled: " + settled;
        }
    }

    /** Waits for a person unless a condition holds; the condition asks a task, and catches as above. */
    public static class HumanConditionCatches {
        public static volatile Thread lane;

        @Workflow(name = "lt_human_condition_catches")
        public String run() {
            lane = Thread.currentThread();
            return String.valueOf(Conductor.human("approve").awaitUnless(String.class, Duration.ofMinutes(1), () -> {
                try {
                    return !TASKS.step("settled?").isEmpty();
                } catch (Throwable t) {
                    return false;
                }
            }));
        }
    }

    /**
     * Calls that run the code's own lambda, which is torn down at a task call it makes, catches
     * that, and returns a value the call could go on with: a condition that holds, a loop that
     * ends, a value to record, a case that is done.
     */
    public static class ReturnsIntoACall {
        public static volatile Thread lane;
        public static volatile boolean wentOn;

        private static boolean asked() {
            try {
                return !TASKS.step("settled?").isEmpty();
            } catch (Throwable t) {
                return true;
            }
        }

        @Workflow(name = "lt_returns_into_a_wait")
        public String intoAWait() {
            lane = Thread.currentThread();
            Conductor.awaitCondition(() -> asked(), Duration.ofMinutes(1));
            wentOn = true;
            return "went on";
        }

        /**
         * A wait whose condition makes its call only when it is asked again, at the end of the
         * wait: at the start it does not hold, and asks nothing.
         */
        @Workflow(name = "lt_returns_into_a_wait_that_ended")
        public String intoAWaitThatEnded() {
            lane = Thread.currentThread();
            int[] asks = {0};
            Conductor.awaitCondition(() -> asks[0]++ > 0 && asked(), Duration.ofMinutes(1));
            wentOn = true;
            return "went on";
        }

        @Workflow(name = "lt_returns_into_a_human_wait")
        public String intoAHumanWait() {
            lane = Thread.currentThread();
            Conductor.human("approve").awaitUnless(String.class, Duration.ofMinutes(1), () -> asked());
            wentOn = true;
            return "went on";
        }

        @Workflow(name = "lt_returns_into_a_dowhile")
        public String intoADoWhile() {
            lane = Thread.currentThread();
            Conductor.doWhile("settle", () -> {}, () -> !asked());
            wentOn = true;
            return "went on";
        }

        @Workflow(name = "lt_returns_into_once")
        public String intoOnce() {
            lane = Thread.currentThread();
            Conductor.once("settled", () -> asked());
            wentOn = true;
            return "went on";
        }

        @Workflow(name = "lt_returns_into_a_switch")
        public String intoASwitch() {
            lane = Thread.currentThread();
            Conductor.switchOn("kind", "a").when("a", () -> asked()).otherwise(() -> false).get();
            wentOn = true;
            return "went on";
        }
    }

    /** A recorded value, and a call inside a case: what it sends has lists inside lists. */
    public static class RecordsAndBranches {
        @Workflow(name = "lt_records_and_branches")
        public String run() {
            String kind = Conductor.once("kind", () -> "a");
            return Conductor.switchOn("kind", kind)
                    .when("a", () -> TASKS.step("in a case"))
                    .otherwise(() -> "none")
                    .get();
        }
    }

    /** Code that catches the teardown and then does what the test asks of it, on the lane's thread. */
    public static class DoesAsItIsToldWhenTornDown {
        public static volatile Thread lane;
        public static volatile Runnable whenTornDown = () -> {};

        @Workflow(name = "lt_does_as_it_is_told_when_torn_down")
        public String run() {
            lane = Thread.currentThread();
            try {
                return TASKS.step("a");
            } catch (Throwable t) {
                whenTornDown.run();
                throw t;
            }
        }
    }

    /** A branch that returns a value of its own for anything its task call throws. */
    public static class BranchReturnsAFallback {
        public static volatile Future<String> branch;

        @Workflow(name = "lt_branch_returns_a_fallback")
        public String run() throws Exception {
            branch = Conductor.async(() -> {
                try {
                    return TASKS.step("x");
                } catch (Throwable t) {
                    return "fallback";
                }
            });
            return branch.get();
        }
    }

    /** A branch that throws its own exception for anything its task call throws. */
    public static class BranchWrapsAndRethrows {
        public static volatile Future<String> branch;

        @Workflow(name = "lt_branch_wraps_and_rethrows")
        public String run() throws Exception {
            branch = Conductor.async(() -> {
                try {
                    return TASKS.step("x");
                } catch (Throwable t) {
                    throw new IllegalStateException("step failed", t);
                }
            });
            return branch.get();
        }
    }

    /** Calls a task in a finally block, which runs while the lane is torn down. */
    public static class CallsInFinally {
        public static volatile Thread lane;

        @Workflow(name = "lt_calls_in_finally")
        public String run() {
            lane = Thread.currentThread();
            try {
                return TASKS.step("x");
            } finally {
                TASKS.undo("x");
            }
        }
    }

    /** Undoes a thousand things in a finally block, each as best it can: none of them stops the rest. */
    public static class UndoesAThousandThings {
        public static volatile Thread lane;
        public static final AtomicInteger attempts = new AtomicInteger();

        @Workflow(name = "lt_undoes_a_thousand_things")
        public String run() {
            lane = Thread.currentThread();
            try {
                return TASKS.step("x");
            } finally {
                for (int i = 0; i < 1000; i++) {
                    try {
                        TASKS.undo("x" + i);
                    } catch (Throwable t) {
                        attempts.incrementAndGet();
                    }
                }
            }
        }
    }

    /** Undoes at every level of a call 150 deep, and throws on what it caught: it never swallows. */
    public static class UndoesAtEveryLevel {
        public static volatile Thread lane;

        @Workflow(name = "lt_undoes_at_every_level")
        public String run() {
            lane = Thread.currentThread();
            return nested(150);
        }

        private String nested(int depth) {
            if (depth == 0) {
                return TASKS.step("x");
            }
            try {
                return nested(depth - 1);
            } catch (Throwable t) {
                TASKS.undo("x");
                throw t;
            }
        }
    }

    /** Three branches, each of which catches the teardown and holds on, as below. */
    public static class ThreeBranchesHoldOn {
        public static final List<Thread> lanes = new CopyOnWriteArrayList<>();
        public static volatile CountDownLatch letGo;

        @Workflow(name = "lt_three_branches_hold_on")
        public String run() {
            List<String> held = Conductor.fanOut("hold", List.of("a", "b", "c"), item -> {
                lanes.add(Thread.currentThread());
                try {
                    return TASKS.step(item);
                } catch (Throwable t) {
                    holdOnUntil(letGo);
                    return "late";
                }
            });
            return String.join(",", held);
        }
    }

    /** Catches the teardown and holds on, without a call, until the test lets it go. */
    public static class HoldsOnWithoutCalling {
        public static volatile Thread lane;
        public static volatile CountDownLatch letGo;

        @Workflow(name = "lt_holds_on_without_calling")
        public String run() {
            lane = Thread.currentThread();
            try {
                return TASKS.step("x");
            } catch (Throwable t) {
                holdOnUntil(letGo);
                return "late";
            }
        }
    }

    private static void holdOnUntil(CountDownLatch letGo) {
        try {
            letGo.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
