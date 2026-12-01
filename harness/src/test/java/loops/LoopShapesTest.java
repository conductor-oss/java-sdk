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
package loops;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import loops.LoopShapes.Status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link LoopShapes}: each loop in plain Java and with its construct makes the same calls. */
class LoopShapesTest {

    /** A fresh Tasks per test: its poll counts are per instance. */
    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(LoopShapes.class).tasks(new LoopShapes.Tasks());

    @Test
    void everyShapeGivesWhatTheServerCheckExpects() {
        TestRun<List<String>> run = env.start(LoopShapes::run, 2);

        assertEquals(LoopShapes.EXPECTED, run.result());
        // plain Java loops call a task per round: 14 steps (while 2, do 2, until_ready 2, for 3,
        // three_rounds 3, for-each 2), 4 readiness checks and 3 polls with a sleep between them
        assertEquals(14, run.tasks("loop_step").size());
        assertEquals(4, run.tasks("loop_ready").size());
        assertEquals(List.of("shape_poll", "shape_poll_2", "shape_poll_3"), run.tasks("shape_poll"));
        assertEquals(List.of("sleep", "sleep_2"), run.tasks("sleep"));
        // forEach and repeatUntil are one loop each, run by the server
        assertEquals(List.of("labels_task", "labels_task"),
                run.ranTasks().stream().filter(r -> r.equals("labels_task")).toList());
        assertEquals(List.of("poll_check", "poll_check", "poll_check"),
                run.ranTasks().stream().filter(r -> r.equals("poll_check")).toList());
        assertTrue(run.ran("labels"));
        assertTrue(run.ran("poll"));
    }

    @Test
    void theOrderOfTheCallsFollowsTheCode() {
        TestRun<List<String>> run = env.start(LoopShapes::run, 1);
        run.result();

        List<String> labels = new ArrayList<>();
        for (String ref : run.ranTasks()) {
            Map<String, Object> input = run.inputOf(ref);
            if (ref.startsWith("loop_step") && input != null) {
                labels.add((String) input.get("label"));
            }
        }
        assertEquals(List.of("while 0", "do 1", "do 2", "until_ready 1", "until_ready 2", "for 0", "for 1", "for 2",
                "three_rounds 0", "three_rounds 1", "three_rounds 2", "a", "b"), labels);
    }

    @Test
    void aWhileLoopMayRunZeroTimesButDoWhileRunsItsBodyOnce() {
        List<String> out = env.start(LoopShapes::run, 0).result();

        assertEquals(LoopShapes.EXPECTED.subList(2, LoopShapes.EXPECTED.size()), out);
    }

    @Test
    void repeatUntilGivesTheLastResultWhenTheAttemptsRunOut() {
        // the server-side poll never reports done: repeatUntil stops after its 10 attempts
        DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(LoopShapes.class);
        LoopShapes.Tasks real = new LoopShapes.Tasks();
        env.tasks(real);
        AtomicInteger serverPolls = new AtomicInteger();
        env.task("shape_poll").answer(input -> {
            String key = (String) input.get("key");
            return key.endsWith("-server") ? new Status(serverPolls.incrementAndGet(), false) : real.poll(key);
        });

        TestRun<List<String>> run = env.start(LoopShapes::run, 2);
        List<String> out = run.result();

        assertEquals("polled 3", out.get(out.size() - 2));
        assertEquals("polled 10", out.get(out.size() - 1));
        assertEquals(10, serverPolls.get());
        assertEquals(10, run.ranTasks().stream().filter(r -> r.equals("poll_check")).count());
    }
}
