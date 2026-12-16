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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.common.run.Workflow.WorkflowStatus;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link Conductor#search} and the operations of a {@link WorkflowHandle}, on the in-memory server. */
class WorkflowSearchTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final AtomicInteger RUNS = new AtomicInteger();

    public static class Parcel {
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

        @WorkerTask("search_label")
        public String label(@InputParam("to") String to) {
            return to + " #" + RUNS.incrementAndGet();
        }

        @Workflow(name = "search_parcel")
        public String send(@InputParam("to") String to) {
            Conductor.awaitCondition(() -> stage.equals("go"), Duration.ofHours(1));
            return label(to);
        }
    }

    public static class Route {
        @Variable
        private String stage = "new";

        @WorkerTask("search_pick")
        public String pick(@InputParam("in") String in) {
            return in + RUNS.incrementAndGet();
        }

        @WorkerTask("search_pack")
        public String pack(@InputParam("in") String in) {
            return in + "/pack" + RUNS.incrementAndGet();
        }

        @WorkerTask("search_ship")
        public String ship(@InputParam("in") String in) {
            return in + "/ship" + RUNS.incrementAndGet();
        }

        @Workflow(name = "search_route")
        public String run(@InputParam("in") String in) {
            String picked = pick(in);
            stage = "picked";
            String packed = picked.startsWith("fast") ? pack(picked) : picked;
            stage = "packed";
            return ship(packed) + " " + stage;
        }
    }

    public static class Lanes {
        @WorkerTask("search_lane")
        public String lane(@InputParam("in") String in) {
            return in;
        }

        @Workflow(name = "search_lanes")
        public String run(@InputParam("in") String in) {
            var a = Conductor.async(() -> lane("a"));
            var b = Conductor.async(() -> lane("b"));
            Conductor.join(a, b);
            return a.resultNow() + b.resultNow();
        }
    }

    /** Fails at its second task, then in its code, until each is let through. */
    public static class Fragile {
        static final AtomicInteger FIRST_RUNS = new AtomicInteger();
        static volatile boolean taskFails;
        static volatile boolean codeThrows;

        @WorkerTask("search_safe")
        public String safe(@InputParam("in") String in) {
            return in + FIRST_RUNS.incrementAndGet();
        }

        @WorkerTask(value = "search_risky", retryCount = 0)
        public String risky(@InputParam("in") String in) {
            if (taskFails) {
                throw new IllegalStateException("bank is down");
            }
            return in + "/done";
        }

        @Workflow(name = "search_fragile")
        public String run(@InputParam("in") String in) {
            String done = risky(safe(in));
            if (codeThrows) {
                throw new IllegalStateException("bug in the code");
            }
            return done;
        }
    }

    public static class Other {
        @Workflow(name = "search_other")
        public String run(@InputParam("to") String to) {
            return to;
        }
    }

    private DurableTestEnvironment env;
    private Conductor conductor;

    @BeforeEach
    void start() {
        RUNS.set(0);
        env = DurableTestEnvironment.inMemoryServer().workflows(Parcel.class, Other.class, Route.class, Lanes.class, Fragile.class);
        conductor = env.conductor();
    }

    @AfterEach
    void stop() {
        env.close();
    }

    private static List<String> ids(List<? extends WorkflowHandle<?>> handles) {
        return handles.stream().map(WorkflowHandle::workflowId).toList();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long until = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "timed out");
            Thread.sleep(10);
        }
    }

    @Test
    void findsTheExecutionsOfOneWorkflowNewestFirstAsTypedHandles() {
        List<String> started = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            started.add(conductor.start(Parcel::send, "p" + i).workflowId());
        }
        conductor.start(Other::run, "p1").result(WAIT);
        Collections.reverse(started);

        List<WorkflowHandle<String>> all = conductor.search(Parcel::send).list();
        assertEquals(started, ids(all));
        assertEquals(started.subList(1, 3), ids(conductor.search(Parcel::send).offset(1).limit(2).list()));
        assertEquals(5, conductor.search(Parcel::send).offset(1).limit(2).count());

        all.get(0).signal(Parcel::go);
        assertEquals("p4 #1", all.get(0).result(WAIT));
        assertEquals("go", all.get(0).query(Parcel::stage));
    }

    @Test
    void everyConditionMustHold() {
        Instant before = Instant.now().minusSeconds(5);
        WorkflowHandle<String> done = conductor.newExecution(Parcel::send).correlationId("c-1").start("1 Main St");
        done.signal(Parcel::go);
        done.result(WAIT);
        WorkflowHandle<String> running = conductor.newExecution(Parcel::send).correlationId("c-1").start("2 Side St");
        conductor.start(Parcel::send, "3 Main St");

        assertEquals(List.of(done.workflowId()), ids(conductor.search(Parcel::send).status(WorkflowStatus.COMPLETED).list()));
        assertEquals(3, conductor.search(Parcel::send).status(WorkflowStatus.COMPLETED, WorkflowStatus.RUNNING).count());
        assertEquals(List.of(running.workflowId()), ids(conductor.search(Parcel::send)
                .status(WorkflowStatus.RUNNING).correlationId("c-1").startedAfter(before).list()));
        assertEquals(2, conductor.search(Parcel::send).text("main st").count());
        assertEquals(0, conductor.search(Parcel::send).startedBefore(before).count());
    }

    @Test
    void refusesAValueTheServerWouldReadAsSomethingElse() {
        for (String id : List.of("a,b", "x\" AND status=\"FAILED", "a AND b", "(a)", "a*", " ")) {
            assertThrows(IllegalArgumentException.class, () -> conductor.search(Parcel::send).correlationId(id), id);
        }
        assertThrows(IllegalArgumentException.class, () -> conductor.search(Parcel::stage));
    }

    @Test
    void aPausedExecutionGoesOnOnlyWhenItIsResumed() throws InterruptedException {
        WorkflowHandle<String> run = conductor.start(Parcel::send, "a");
        run.pause();
        run.pause();
        assertEquals(WorkflowStatus.PAUSED, run.status());
        assertEquals(List.of(run.workflowId()), ids(conductor.search(Parcel::send).status(WorkflowStatus.PAUSED).list()));
        assertThrows(ConductorClientException.class, () -> run.signal(Parcel::go));
        assertEquals(WorkflowStatus.PAUSED, run.status());

        run.resume();
        run.resume();
        run.signal(Parcel::go);
        assertEquals("a #1", run.result(WAIT));
        assertThrows(ConductorClientException.class, run::pause);
        assertThrows(ConductorClientException.class, run::resume);
    }

    @Test
    void aRestartRunsAnEndedExecutionFromItsStart() throws InterruptedException {
        WorkflowHandle<String> run = conductor.start(Parcel::send, "a");
        assertThrows(ConductorClientException.class, run::restart);
        run.signal(Parcel::go);
        assertEquals("a #1", run.result(WAIT));

        run.restart();
        assertEquals(WorkflowStatus.RUNNING, run.status());
        assertEquals("new", run.query(Parcel::stage)); // it waits for the signal again
        run.signal(Parcel::go);
        assertEquals("a #2", run.result(WAIT));

        run.restart();
        run.terminate("enough");
        assertEquals(WorkflowStatus.TERMINATED, run.status());
        run.restart();
        await(() -> run.status() == WorkflowStatus.RUNNING);
    }

    @Test
    void anUpdateToAPausedExecutionIsRefused() {
        WorkflowHandle<String> run = conductor.start(Parcel::send, "a");
        run.pause();
        ConductorClientException e = assertThrows(ConductorClientException.class, () -> run.update(Parcel::setStage, "go"));
        assertTrue(e.getMessage().contains("PAUSED"), e.getMessage());
        run.resume();
        assertEquals("new", run.query(Parcel::stage)); // the refused update never ran
        assertEquals("go", run.update(Parcel::setStage, "go"));
        assertEquals("a #1", run.result(WAIT));
    }

    @Test
    void aRerunFromATaskKeepsWhatCameBeforeItAndRunsTheRestAgain() {
        var run = env.start(Route::run, "fast");
        assertEquals("fast1/pack2/ship3 packed", run.result());

        run.rerunFrom("search_ship");
        assertEquals("fast1/pack2/ship4 packed", run.result());
        run.rerunFrom("search_pack"); // inside the decision, which stands
        assertEquals("fast1/pack5/ship6 packed", run.result());
        run.rerunFrom("search_pick"); // before the decision, which is made again
        assertEquals("fast7/pack8/ship9 packed", run.result());
        assertEquals(List.of("search_pick", "search_pack", "search_ship"),
                run.ranTasks().stream().filter(t -> t.startsWith("search_")).toList());

        run.restart();
        assertEquals("fast10/pack11/ship12 packed", run.result());
    }

    @Test
    void aRerunFromATaskInALaneIsRefusedByTheInMemoryServer() {
        WorkflowHandle<String> run = conductor.start(Lanes::run, "x");
        assertEquals("ab", run.result(WAIT));
        ConductorClientException e = assertThrows(ConductorClientException.class, () -> run.rerunFrom("search_lane"));
        assertTrue(e.getMessage().contains("fork"), e.getMessage());
        assertEquals(WorkflowStatus.COMPLETED, run.status());
    }

    @Test
    void aRunOfATestIsPausedResumedAndRestarted() {
        var run = env.start(Parcel::send, "a").pause();
        assertEquals(WorkflowStatus.PAUSED, conductor.attach(Parcel::send, run.workflowId()).status());
        run.resume().signal(Parcel::go);
        assertEquals("a #1", run.result());
        run.restart().signal(Parcel::go);
        assertEquals("a #2", run.result());
        assertThrows(IllegalStateException.class, () -> DurableTestEnvironment.inMemory().workflows(Parcel.class)
                .start(Parcel::send, "a").pause());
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

    @Test
    void aRerunNamesTheTasksThereAreWhenItsTaskIsNotOne() {
        WorkflowHandle<String> run = conductor.start(Parcel::send, "a");
        run.signal(Parcel::go);
        run.result(WAIT);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> run.rerunFrom("nope"));
        assertTrue(e.getMessage().contains("search_label"), e.getMessage());
    }
}
