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
package operator;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import operator.LoopedWorkflow.Poll;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The two loops the server runs for code: one task per item, and polling until done. Reruns need a server. */
class LoopedWorkflowTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(LoopedWorkflow.class)
            .tasks(new ShipmentTasks());

    @Test
    void runsEachItemOnceThenPollsUntilTheThirdCheckIsDone() {
        String id = UUID.randomUUID().toString();

        TestRun<String> run = env.start(LoopedWorkflow::run, id);

        assertEquals("3 labels/true/after", run.result());
        assertEquals(
                List.of("items", "items_task", "items_task", "items_task",
                        "poll", "poll_check", "poll_check", "poll_check",
                        "loop_after"),
                run.ranTasks());
        assertEquals(1, loopRuns("item/" + id + "-p"));
        assertEquals(1, loopRuns("item/" + id + "-q"));
        assertEquals(1, loopRuns("item/" + id + "-r"));
        assertEquals(3, loopRuns("poll/" + id));
        assertEquals(1, loopRuns("after/" + id));
        assertEquals(Map.of("id", id), run.inputOf("loop_after"));
    }

    @Test
    void pollingThatIsNeverDoneStopsAfterTenChecksAndTheRunSaysSo() {
        String id = UUID.randomUUID().toString();
        AtomicInteger checks = new AtomicInteger();
        env.task("loop_poll").answer(input -> new Poll(false, checks.incrementAndGet()));

        TestRun<String> run = env.start(LoopedWorkflow::run, id);

        assertEquals("3 labels/false/after", run.result());
        assertEquals(10, checks.get());
        assertEquals(10, Collections.frequency(run.ranTasks(), "poll_check"));
        assertEquals(1, loopRuns("after/" + id));
    }

    private static int loopRuns(String key) {
        AtomicInteger n = ShipmentTasks.loopRuns.get(key);
        return n == null ? 0 : n.get();
    }
}
