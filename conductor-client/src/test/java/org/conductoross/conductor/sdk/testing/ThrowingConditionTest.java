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
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.HumanOutcome;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A condition that throws while a signal or update is handled counts as false: the handler run
 * completes, its replies reach their callers, and the wait stays pending for the next handler run.
 */
class ThrowingConditionTest {

    public static class Waits {
        @Variable
        boolean broken;

        @Variable
        boolean done;

        @Update
        public String breakIt() {
            broken = true;
            return "broken";
        }

        @Update
        public String finish() {
            broken = false;
            done = true;
            return "finished";
        }

        @Workflow(name = "tc_waits")
        public String run(@InputParam("item") String item) {
            boolean held = Conductor.awaitCondition(this::ready, Duration.ofHours(1));
            return held ? "done" : "timed out";
        }

        private boolean ready() {
            if (broken) {
                throw new IllegalStateException("condition broke");
            }
            return done;
        }
    }

    @Test
    void anUpdateGetsItsReplyWhenAPendingConditionThrowsAndALaterUpdateStillReleasesTheWait() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Waits.class)) {
            TestRun<String> run = env.start(Waits::run, "laptop");
            assertEquals("broken", run.update(Waits::breakIt));
            assertTrue(pending(env, run, "condition"), "the condition wait ended");
            assertEquals("finished", run.update(Waits::finish));
            assertEquals("done", run.result());
        }
    }

    public static class Approval {
        @Variable
        boolean broken;

        @Variable
        boolean withdrawn;

        @Update
        public String breakIt() {
            broken = true;
            return "broken";
        }

        @Update
        public String withdraw() {
            broken = false;
            withdrawn = true;
            return "withdrawn";
        }

        @Workflow(name = "tc_approval")
        public String run(@InputParam("item") String item) {
            HumanOutcome<Map> o = Conductor.human("approve").awaitUnless(Map.class, Duration.ofHours(1), this::over);
            return o.ended().name();
        }

        private boolean over() {
            if (broken) {
                throw new IllegalStateException("condition broke");
            }
            return withdrawn;
        }
    }

    @Test
    void anUpdateGetsItsReplyWhenAHumanWaitsConditionThrowsAndALaterUpdateStillEndsTheWait() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Approval.class)) {
            TestRun<String> run = env.start(Approval::run, "laptop");
            assertEquals("broken", run.update(Approval::breakIt));
            assertTrue(pending(env, run, "approve"), "the human task ended");
            assertEquals("withdrawn", run.update(Approval::withdraw));
            assertEquals("CONDITION", run.result());
        }
    }

    public static class TwoWaits {
        @Variable
        boolean broken;

        @Variable
        boolean ready;

        @Variable
        boolean done;

        @Update
        public String breakOneReadyOther() {
            broken = true;
            ready = true;
            return "broken";
        }

        @Update
        public String finish() {
            broken = false;
            done = true;
            return "finished";
        }

        @Workflow(name = "tc_two_waits")
        public String run(@InputParam("item") String item) {
            // the lane starts first, so its throwing wait is checked before the one that holds
            Future<Boolean> other = Conductor.async(() -> Conductor.awaitCondition(this::fixed, Duration.ofHours(1)));
            boolean first = Conductor.awaitCondition(() -> ready, Duration.ofHours(1));
            Conductor.join(other);
            return first + ":" + other.resultNow();
        }

        private boolean fixed() {
            if (broken) {
                throw new IllegalStateException("condition broke");
            }
            return done;
        }
    }

    @Test
    void aConditionThatThrowsDoesNotKeepAnotherThatHoldsInTheSameHandlerRunFromReleasing() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(TwoWaits.class)) {
            TestRun<String> run = env.start(TwoWaits::run, "laptop");
            assertEquals("broken", run.update(TwoWaits::breakOneReadyOther));
            assertEquals(Map.of("condition", false, "condition_2", true), waits(env, run),
                    "the wait whose condition holds is released; the one whose condition threw is pending");
            assertEquals("finished", run.update(TwoWaits::finish));
            assertEquals("true:true", run.result());
        }
    }

    /** Each condition wait of the run, by reference name: whether it has ended. */
    private static Map<String, Boolean> waits(DurableTestEnvironment env, TestRun<String> run) {
        InMemoryServer server = env.server();
        return server.call(() -> {
            Map<String, Boolean> waits = new TreeMap<>();
            server.engine.runs.get(run.workflowId()).rows.stream()
                    .filter(r -> "WAIT".equals(r.type))
                    .forEach(r -> waits.put(r.ref, r.terminal()));
            return waits;
        });
    }

    /** Whether the task {@code ref} is still waiting. */
    private static boolean pending(DurableTestEnvironment env, TestRun<String> run, String ref) {
        InMemoryServer server = env.server();
        return server.call(() -> server.engine.runs.get(run.workflowId()).rows.stream()
                .anyMatch(r -> r.ref.equals(ref) && !r.terminal()));
    }
}
