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
package org.conductoross.conductor.sdk;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.human;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A client lists the human tasks an execution is waiting on, reads what each asked, and answers it. */
class HumanTaskHandleTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    public static class Reviews {
        @Workflow(name = "hth_reviews")
        public String twoRounds(@InputParam("doc") String doc) {
            List<String> answers = new ArrayList<>();
            for (int round = 1; round <= 2; round++) {
                Map<?, ?> answer = human("review")
                        .title("Review " + doc + ", round " + round)
                        .assignee("mia")
                        .input(Map.of("doc", doc, "round", round))
                        .await(Map.class, Duration.ofHours(1))
                        .orElseThrow();
                answers.add(String.valueOf(answer.get("ok")));
            }
            return String.join(",", answers);
        }

        @Workflow(name = "hth_lanes")
        public String twoAtOnce(@InputParam("doc") String doc) {
            Future<Map> legal = async(() -> human("legal").await(Map.class, Duration.ofHours(1)).orElseThrow());
            Future<Map> finance = async(() -> human("finance").await(Map.class, Duration.ofHours(1)).orElseThrow());
            join(legal, finance);
            return legal.resultNow().get("ok") + "," + finance.resultNow().get("ok");
        }
    }

    @Test
    void eachAskInALoopIsListedWithWhatItAskedAndAnsweredInTurn() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Reviews.class)) {
            WorkflowHandle<String> run = env.conductor().start(Reviews::twoRounds, "spec");

            HumanTaskHandle first = run.nextHumanTask(WAIT);
            assertEquals("review", first.ref());
            assertEquals("Review spec, round 1", first.title().orElseThrow());
            assertEquals("mia", first.assignee().orElseThrow());
            assertEquals(Map.of("doc", "spec", "round", 1), first.input());
            assertEquals(1, first.input("round", Integer.class));
            first.complete(Map.of("ok", "yes"));

            HumanTaskHandle second = run.nextHumanTask(WAIT);
            assertEquals("review_2", second.ref());
            assertEquals(2, second.input("round", Integer.class));
            second.complete(Map.of("ok", "no"));

            assertEquals("yes,no", run.result(WAIT));
            assertTrue(run.humanTasks().isEmpty());
        }
    }

    @Test
    void tasksOpenInParallelLanesAreAllListed() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Reviews.class)) {
            WorkflowHandle<String> run = env.conductor().start(Reviews::twoAtOnce, "spec");

            List<HumanTaskHandle> open = run.humanTasks();
            long until = System.nanoTime() + WAIT.toNanos();
            while (open.size() < 2 && System.nanoTime() < until) {
                open = run.humanTasks();
            }
            assertEquals(List.of("legal", "finance"), open.stream().map(HumanTaskHandle::ref).toList());
            open.get(1).complete(Map.of("ok", "paid"));
            open.get(0).complete(Map.of("ok", "signed"));

            assertEquals("signed,paid", run.result(WAIT));
        }
    }

    @Test
    void answeringATaskThatIsNoLongerWaitingIsRefused() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Reviews.class)) {
            WorkflowHandle<String> run = env.conductor().start(Reviews::twoRounds, "spec");
            HumanTaskHandle first = run.nextHumanTask(WAIT);
            first.complete(Map.of("ok", "yes"));

            IllegalStateException e = assertThrows(IllegalStateException.class, () -> first.complete(Map.of("ok", "again")));
            assertEquals("human task review was already answered or closed: COMPLETED", e.getMessage());
        }
    }

    @Test
    void waitingForATaskInAnExecutionThatEndedSaysSo() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(Reviews.class)) {
            WorkflowHandle<String> run = env.conductor().start(Reviews::twoRounds, "spec");
            run.nextHumanTask(WAIT);
            run.terminate("withdrawn");

            IllegalStateException e = assertThrows(IllegalStateException.class, () -> run.nextHumanTask(WAIT));
            assertTrue(e.getMessage().contains("ended (TERMINATED) with no human task waiting"), e.getMessage());
        }
    }
}
