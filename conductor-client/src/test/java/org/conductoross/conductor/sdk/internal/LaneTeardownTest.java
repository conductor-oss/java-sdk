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
package org.conductoross.conductor.sdk.internal;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Lanes end when the replayer is closed, even when the code catches the error that unwinds them. */
class LaneTeardownTest {

    static final Tasks TASKS = Conductor.stub(Tasks.class);

    public static class Tasks {
        @WorkerTask("lt_step")
        public String step(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("lt_undo")
        public void undo(@InputParam("x") String x) {}
    }

    /** Retries a task on any Throwable: it catches the teardown too. */
    public static class CatchesThrowable {
        static volatile Thread lane;

        @Workflow(name = "lt_catches_throwable")
        public String run() {
            lane = Thread.currentThread();
            while (true) {
                try {
                    return TASKS.step("x");
                } catch (Throwable t) {
                    // retried
                }
            }
        }
    }

    /** Calls a task in a finally block, which runs while the lane is torn down. */
    public static class CallsInFinally {
        static volatile Thread lane;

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

    @Test
    void aLaneWhoseCodeCatchesTheTeardownStopsRunning() throws Exception {
        CatchesThrowable.lane = null;
        Replayer replayer = firstContinuation(CatchesThrowable.class);
        Thread lane = CatchesThrowable.lane;
        long started = System.nanoTime();
        replayer.close();
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        assertTrue(tookMs < 1000, "close waited " + tookMs + " ms for a lane that cannot end");
        for (int i = 0; i < 5; i++) {
            Thread.sleep(20);
            assertNotEquals(Thread.State.RUNNABLE, lane.getState(), "the lane still runs after close");
        }
    }

    @Test
    void aLaneThatCallsInAFinallyBlockStillEnds() throws Exception {
        CallsInFinally.lane = null;
        Replayer replayer = firstContinuation(CallsInFinally.class);
        Thread lane = CallsInFinally.lane;
        replayer.close();
        lane.join(2000);
        assertEquals(Thread.State.TERMINATED, lane.getState());
    }

    private static Replayer firstContinuation(Class<?> type) {
        WorkflowSpec spec = WorkflowSpec.of(type).get(0);
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", Map.of());
        json.put("workflowDefinition", Map.of("name", spec.name, "tasks", List.of()));
        json.put("tasks", List.of());
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("leased", true); // the first continuation, offered and not yet applied
        marker.put("resumedWith", Map.of());
        marker.put("recorded", Map.of());
        json.put("nativeState", Map.of("bootstrap", marker));
        Replayer replayer = new Replayer(spec, spec.newInstance(), new Execution(json));
        replayer.process("main", 1);
        return replayer;
    }
}
