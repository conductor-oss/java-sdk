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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Query;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.common.run.Workflow.WorkflowStatus;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import servertest.LiveServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code conductor.search} and pause, resume, terminate, restart and rerunFrom, on a Conductor server. */
@Tag("server")
class HandleOperationsServerTest {

    private static final Duration WAIT = Duration.ofMinutes(1);
    private static final AtomicInteger FIRST = new AtomicInteger();
    private static final AtomicInteger SECOND = new AtomicInteger();

    public static class TwoSteps {
        @WorkerTask("handle_ops_first")
        public String first(String in) {
            return in + "-" + FIRST.incrementAndGet();
        }

        @WorkerTask("handle_ops_second")
        public String second(String in) {
            return in + "-" + SECOND.incrementAndGet();
        }

        @Workflow(name = "handle_ops")
        public String run(String in, int seconds) {
            String first = first(in);
            if (seconds > 0) {
                Conductor.sleep(Duration.ofSeconds(seconds));
            }
            return second(first);
        }
    }

    /** The same workflow, and the same reruns, as {@code WorkflowSearchTest} checks on the in-memory server. */
    public static class Route {
        private static final AtomicInteger RUNS = new AtomicInteger();

        @Variable
        private String stage = "new";

        @Signal("go")
        public void go() {
            stage = "go";
        }

        @Update("set_stage")
        public String setStage(String to) {
            stage = to;
            return stage;
        }

        @Query("stage")
        public String stage() {
            return stage;
        }

        @WorkerTask("handle_ops_pick")
        public String pick(String in) {
            return in + RUNS.incrementAndGet();
        }

        @WorkerTask("handle_ops_pack")
        public String pack(String in) {
            return in + "/pack" + RUNS.incrementAndGet();
        }

        @WorkerTask("handle_ops_ship")
        public String ship(String in) {
            return in + "/ship" + RUNS.incrementAndGet();
        }

        @Workflow(name = "handle_ops_route")
        public String run(String in) {
            if (in.equals("wait")) {
                Conductor.awaitCondition(() -> stage.equals("go"), Duration.ofHours(1));
            }
            String picked = pick(in);
            stage = "picked";
            String packed = picked.startsWith("fast") ? pack(picked) : picked;
            stage = "packed";
            return ship(packed) + " " + stage;
        }
    }

    /** Fails at its second task, then in its code, until each is let through. */
    public static class Fragile {
        static final AtomicInteger FIRST_RUNS = new AtomicInteger();
        static volatile boolean taskFails;
        static volatile boolean codeThrows;

        @WorkerTask("handle_ops_safe")
        public String safe(String in) {
            return in + FIRST_RUNS.incrementAndGet();
        }

        @WorkerTask(value = "handle_ops_risky", retryCount = 0)
        public String risky(String in) {
            if (taskFails) {
                throw new IllegalStateException("bank is down");
            }
            return in + "/done";
        }

        @Workflow(name = "handle_ops_fragile")
        public String run(String in) {
            String done = risky(safe(in));
            if (codeThrows) {
                throw new IllegalStateException("bug in the code");
            }
            return done;
        }
    }

    private static LiveServer.Hosted hosted;
    private static Conductor conductor;

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        conductor = hosted.conductor();
        conductor.host().workflows(TwoSteps.class, Route.class, Fragile.class).startHosting();
        hosted.awaitDefinitions(TwoSteps.class, Route.class, Fragile.class);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    /** One test: the counts of both tasks are shared. */
    @Test
    void searchPauseResumeTerminateRestartAndRerun() throws InterruptedException {
        Instant before = Instant.now().minusSeconds(1);
        String id = "ops-" + UUID.randomUUID();
        WorkflowHandle<String> done = conductor.newExecution(TwoSteps::run).correlationId(id).start("1 Main St", 0);
        assertEquals("1 Main St-1-1", done.result(WAIT));

        done.rerunFrom("handle_ops_second");
        assertEquals("1 Main St-1-2", done.result(WAIT), "the first task is not run again");
        done.restart();
        assertEquals("1 Main St-2-3", done.result(WAIT), "both are run again");

        WorkflowHandle<String> paused = conductor.newExecution(TwoSteps::run).correlationId(id).start("2 Side St", 3);
        await(() -> FIRST.get() == 3);
        paused.pause();
        paused.pause();
        Thread.sleep(6000); // the timer ends meanwhile
        assertEquals(WorkflowStatus.PAUSED, paused.status());
        assertEquals(3, SECOND.get());

        // the index follows the executions
        await(() -> conductor.search(TwoSteps::run).correlationId(id).status(WorkflowStatus.PAUSED).count() == 1);
        assertEquals(List.of(paused.workflowId(), done.workflowId()), found(id));
        await(() -> conductor.search(TwoSteps::run).correlationId(id).status(WorkflowStatus.COMPLETED).count() == 1);
        assertEquals(2, conductor.search(TwoSteps::run).correlationId(id)
                .status(WorkflowStatus.COMPLETED, WorkflowStatus.PAUSED).startedAfter(before).count());
        assertEquals(0, conductor.search(TwoSteps::run).correlationId(id).startedBefore(before).count());
        assertEquals(1, conductor.search(TwoSteps::run).correlationId(id).text("Side St").count());
        assertEquals(List.of(done.workflowId()), conductor.search(TwoSteps::run).correlationId(id).offset(1).limit(1)
                .list().stream().map(WorkflowHandle::workflowId).toList());

        assertThrows(ConductorClientException.class, paused::restart, "it has not ended");
        paused.resume();
        paused.resume();
        assertEquals("2 Side St-3-4", paused.result(WAIT));

        WorkflowHandle<String> stopped = conductor.start(TwoSteps::run, "c", 600);
        stopped.terminate("not needed");
        assertEquals(WorkflowStatus.TERMINATED, stopped.status());
        assertThrows(ConductorClientException.class, stopped::resume);
    }

    @Test
    void rerunsAroundADecisionAndNoHandlersForAPausedExecution() {
        WorkflowHandle<String> run = conductor.start(Route::run, "fast");
        assertEquals("fast1/pack2/ship3 packed", run.result(WAIT));
        run.rerunFrom("handle_ops_ship");
        assertEquals("fast1/pack2/ship4 packed", run.result(WAIT));
        run.rerunFrom("handle_ops_pack"); // inside the decision, which stands
        assertEquals("fast1/pack5/ship6 packed", run.result(WAIT));
        run.rerunFrom("handle_ops_pick"); // before the decision, which is made again
        assertEquals("fast7/pack8/ship9 packed", run.result(WAIT));
        run.restart();
        assertEquals("fast10/pack11/ship12 packed", run.result(WAIT));

        WorkflowHandle<String> paused = conductor.start(Route::run, "wait");
        paused.pause();
        ConductorClientException e = assertThrows(ConductorClientException.class, () -> paused.update(Route::setStage, "go"));
        assertTrue(e.getMessage().contains("PAUSED"), e.getMessage());
        assertThrows(ConductorClientException.class, () -> paused.signal(Route::go));
        assertEquals("new", paused.query(Route::stage));
        paused.resume();
        paused.signal(Route::go);
        assertEquals("wait13/ship14 packed", paused.result(WAIT));
    }

    @Test
    void aRetryGoesOnFromTheFailedTaskOrFromWhereTheCodeThrew() {
        Fragile.FIRST_RUNS.set(0);
        Fragile.taskFails = true;
        Fragile.codeThrows = true;
        WorkflowHandle<String> run = conductor.start(Fragile::run, "x");
        assertTrue(assertThrows(WorkflowFailedException.class, () -> run.result(WAIT)).getMessage().contains("bank is down"));
        assertEquals(WorkflowStatus.FAILED, run.status());

        Fragile.taskFails = false; // the task goes through, and the code throws after it
        run.retry();
        assertTrue(assertThrows(WorkflowFailedException.class, () -> run.result(WAIT)).getMessage().contains("bug in the code"));

        Fragile.codeThrows = false; // a fixed build
        run.retry();
        assertEquals("x1/done", run.result(WAIT), "the first task ran once");
        assertThrows(ConductorClientException.class, run::retry, "it has completed");
    }

    private static List<String> found(String correlationId) {
        return conductor.search(TwoSteps::run).correlationId(correlationId).list().stream()
                .map(WorkflowHandle::workflowId).toList();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long until = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "timed out");
            Thread.sleep(50);
        }
    }
}
