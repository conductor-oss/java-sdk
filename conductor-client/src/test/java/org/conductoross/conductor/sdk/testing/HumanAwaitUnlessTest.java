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
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.HumanOutcome;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.ConductorClientRequest;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A human task's wait that a condition can end: the answer, the condition, or the timeout, whichever comes first. */
class HumanAwaitUnlessTest {

    public static class Approval {
        @Variable
        boolean withdrawn;

        @Signal
        public void withdraw() {
            withdrawn = true;
        }

        @Workflow(name = "hu_approval")
        public String run(@InputParam("item") String item) {
            HumanOutcome<Map> o = Conductor.human("approve").awaitUnless(Map.class, Duration.ofHours(1), () -> withdrawn);
            if (o.ended() == HumanOutcome.Ended.ANSWERED) {
                return "answered:" + o.answer().get().get("ok");
            }
            return o.ended() == HumanOutcome.Ended.CONDITION ? "withdrawn" : "timed out";
        }
    }

    @Test
    void aSignalWhileTheHumanTaskIsPendingEndsTheWaitOnTheCondition() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Approval.class)) {
            TestRun<String> run = env.start(Approval::run, "laptop");
            run.signal(Approval::withdraw);
            assertEquals("withdrawn", run.result());
        }
    }

    @Test
    void onAServerThatIgnoresTheReleaseStatusTheTaskCompletesAndTheOutputStillSaysTheConditionEndedIt() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Approval.class)) {
            TestRun<String> run = env.start(Approval::run, "laptop");
            run.signal(Approval::withdraw);
            assertEquals("withdrawn", run.result());
            assertEquals(List.of("COMPLETED", "condition"), approval(env, run));
        }
    }

    @Test
    void onAServerThatHonoursTheReleaseStatusTheConditionClosesTheHumanTaskAsSkipped() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Approval.class)) {
            env.server().engine.honoursReleaseStatus = true;
            TestRun<String> run = env.start(Approval::run, "laptop");
            run.signal(Approval::withdraw);
            assertEquals("withdrawn", run.result());
            assertEquals(List.of("SKIPPED", "condition"), approval(env, run));
        }
    }

    public static class NotifyTasks {
        @WorkerTask("hu_notify")
        public String notify(@InputParam("x") String x) {
            return "notified(" + x + ")";
        }
    }

    public static class ApprovalThenNotify {
        private final NotifyTasks tasks;

        @Variable
        boolean withdrawn;

        public ApprovalThenNotify(NotifyTasks tasks) {
            this.tasks = tasks;
        }

        @Signal
        public void withdraw() {
            withdrawn = true;
        }

        @Workflow(name = "hu_approval_then_notify")
        public String run(@InputParam("item") String item) {
            HumanOutcome<Map> o = Conductor.human("approve").awaitUnless(Map.class, Duration.ofHours(1), () -> withdrawn);
            return tasks.notify(item + ":" + o.ended());
        }
    }

    @Test
    void theCodeCallsATaskAfterTheConditionClosesTheHumanTaskAsSkipped() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()
                .workflows(ApprovalThenNotify.class)
                .tasks(new NotifyTasks())) {
            env.server().engine.honoursReleaseStatus = true;
            TestRun<String> run = env.start(ApprovalThenNotify::run, "laptop");
            awaitPending(env, run);
            run.signal(ApprovalThenNotify::withdraw);
            assertEquals("notified(laptop:CONDITION)", run.result());
            assertEquals(List.of("SKIPPED", "condition"), approval(env, run));
        }
    }

    /** The status of the human task {@code approve} and the reason its output gives for ending. */
    private static List<Object> approval(DurableTestEnvironment env, TestRun<String> run) {
        InMemoryServer server = env.server();
        return server.call(() -> server.engine.runs.get(run.workflowId()).rows.stream()
                .filter(r -> "approve".equals(r.ref))
                .map(r -> List.<Object>of(r.status, r.output.get("conductor.endedBy")))
                .findFirst()
                .orElseThrow());
    }

    @Test
    void anAnswerBeforeTheConditionEndsTheWaitAnsweredOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Approval.class).human("approve").answer(Map.of("ok", true));
                assertEquals("answered:true", env.start(Approval::run, "laptop").result());
            }
        }
    }

    @Test
    void nobodyAnsweringAndNoConditionEndsTheWaitOnTheTimeoutOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Approval.class).human("approve").timeout();
                assertEquals("timed out", env.start(Approval::run, "laptop").result());
            }
        }
    }

    @Test
    void aConditionThatAlreadyHoldsEndsTheWaitWithoutAHumanTaskOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(AlreadyWithdrawn.class).human("approve").answer(Map.of("ok", true));
                TestRun<String> run = env.start(AlreadyWithdrawn::run, "laptop");
                assertEquals("withdrawn", run.result());
                assertEquals(List.of(), run.tasks("approve"));
            }
        }
    }

    public static class AlreadyWithdrawn {
        @Workflow(name = "hu_already_withdrawn")
        public String run(@InputParam("item") String item) {
            HumanOutcome<Map> o = Conductor.human("approve").awaitUnless(Map.class, Duration.ofHours(1), () -> true);
            return o.ended() == HumanOutcome.Ended.CONDITION ? "withdrawn" : o.toString();
        }
    }

    public static class Withdrawable {
        @Variable
        boolean withdrawn;

        @Update
        public String withdraw() {
            withdrawn = true;
            return "ok";
        }

        @Workflow(name = "hu_withdrawable")
        public String run(@InputParam("item") String item) {
            HumanOutcome<Map> o = Conductor.human("approve").awaitUnless(Map.class, Duration.ofHours(1), () -> withdrawn);
            return o.ended().name();
        }
    }

    @Test
    void anUpdateWhileTheHumanTaskIsPendingEndsTheWaitOnTheCondition() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Withdrawable.class)) {
            TestRun<String> run = env.start(Withdrawable::run, "laptop");
            assertEquals("ok", run.update(Withdrawable::withdraw));
            assertEquals("CONDITION", run.result());
        }
    }

    public static class Polled {
        @Workflow(name = "hu_polled")
        public String run(@InputParam("item") String item) {
            return String.valueOf(Conductor.repeatUntil(
                    () -> Conductor.human("approve").awaitUnless(Map.class, Duration.ofHours(1), () -> false),
                    Polled::answered,
                    Backoff.every(Duration.ofMinutes(1))));
        }

        public static boolean answered(HumanOutcome<Map> o) {
            return o.ended() == HumanOutcome.Ended.ANSWERED;
        }
    }

    @Test
    void aHumanWaitAConditionCanEndIsRefusedAsARepeatUntilBodyOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Polled.class);
                WorkflowFailedException e = assertThrows(WorkflowFailedException.class,
                        () -> env.start(Polled::run, "laptop").result());
                assertTrue(e.getMessage().contains("awaitUnless"), e.getMessage());
            }
        }
    }

    @Test
    void anAnswerWithAnEndedByFieldOfItsOwnIsStillAnAnswerOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Approval.class).human("approve").answer(Map.of("ok", "yes", "endedBy", "condition"));
                assertEquals("answered:yes", env.start(Approval::run, "laptop").result());
            }
        }
    }

    @Test
    void aNullAnswerIsAnAnswerNotATimeoutOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Withdrawable.class).human("approve").answer(null);
                assertEquals("ANSWERED", env.start(Withdrawable::run, "laptop").result());
            }
        }
    }

    @Test
    void anAnswerAfterTheConditionEndedTheWaitIsRefused() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Approval.class)) {
            TestRun<String> run = env.start(Approval::run, "laptop");
            run.signal(Approval::withdraw);
            assertEquals("withdrawn", run.result());
            assertThrows(RuntimeException.class, () -> answer(env, run, Map.of("ok", true)));
            assertEquals("withdrawn", run.result());
            assertEquals(List.of("COMPLETED", "condition"), approval(env, run));
        }
    }

    public static class Nudged {
        @Variable
        boolean withdrawn;

        @Variable
        int nudges;

        @Update
        public int nudge() {
            return ++nudges; // the condition stays false
        }

        @Workflow(name = "hu_nudged")
        public String run(@InputParam("item") String item) {
            HumanOutcome<Map> o = Conductor.human("approve").awaitUnless(Map.class, Duration.ofHours(1), () -> withdrawn);
            return o.ended() + ":" + nudges;
        }
    }

    @Test
    void anUpdateThatLeavesTheConditionFalseLeavesTheHumanTaskPendingForItsAnswer() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Nudged.class)) {
            TestRun<String> run = env.start(Nudged::run, "laptop");
            awaitPending(env, run);
            assertEquals(1, (int) run.update(Nudged::nudge)); // its handler run has ended when the reply comes
            answer(env, run, Map.of("ok", true));
            assertEquals("ANSWERED:1", run.result());
        }
    }

    /** Answers the human task {@code approve} as a person would, through the server's API. */
    private static void answer(DurableTestEnvironment env, TestRun<String> run, Map<String, Object> form) {
        ConductorClient client = ConductorClient.builder().basePath(env.server().url()).build();
        try {
            client.execute(ConductorClientRequest.builder()
                    .method(ConductorClientRequest.Method.POST)
                    .path("/tasks/" + run.workflowId() + "/approve/COMPLETED")
                    .body(form)
                    .build());
        } finally {
            client.shutdown();
        }
    }

    /** Waits until the human task {@code approve} is scheduled and not yet answered. */
    private static void awaitPending(DurableTestEnvironment env, TestRun<String> run) {
        InMemoryServer server = env.server();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            boolean pending = server.call(() -> {
                var r = server.engine.runs.get(run.workflowId());
                return r != null && r.rows.stream().anyMatch(row -> "approve".equals(row.ref) && !row.terminal());
            });
            if (pending) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("approve never became pending");
    }
}
