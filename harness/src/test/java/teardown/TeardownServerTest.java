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
package teardown;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Teardown} on a real server, hosted by a worker that keeps no execution in memory: after
 * every continuation it drops its copy of the code, and unwinds each lane with an error thrown into
 * the call the lane waits in. Code that catches that error must run as code that does not: each
 * task is called once, a failure is the workflow's only when a task failed, and no lane is left
 * running on the worker.
 */
@Tag("server")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TeardownServerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);

    private static LiveServer.Hosted hosted;
    private static final ListAppender<ILoggingEvent> LOG = new ListAppender<>();

    private final List<WorkflowHandle<String>> started = new ArrayList<>();

    @BeforeAll
    static void host() {
        LOG.start();
        ((Logger) LoggerFactory.getLogger(Replayer.class)).addAppender(LOG);
        hosted = LiveServer.get().conductor();
        // nothing is kept in memory: every continuation runs the code from the top, and the lanes
        // are torn down where they wait
        hosted.conductor().host().workflows(Teardown.class).tasks(new Teardown.Tasks()).parkTimeout(Duration.ZERO).startHosting();
        hosted.awaitDefinitions(Teardown.class);
    }

    @AfterAll
    static void stop() {
        ((Logger) LoggerFactory.getLogger(Replayer.class)).detachAppender(LOG);
        if (hosted != null) {
            hosted.close();
        }
    }

    /** An execution a failed test left running is ended: one whose code goes round for ever would load the server. */
    @AfterEach
    void endWhatStillRuns() {
        for (WorkflowHandle<String> run : started) {
            if ("RUNNING".equals(ServerExecution.of(hosted.client(), run.workflowId()).status())) {
                run.terminate("the test ended");
            }
        }
    }

    @Test
    void aChargeRetriedOnAnyThrowableIsMadeOnceAndItsLaneIsParked() throws Exception {
        String order = order();
        WorkflowHandle<String> run = start(Teardown::retryOnThrowable, order);

        ServerExecution execution = completed(run, order);
        assertEquals("charged " + order, run.result(WAIT));
        assertEquals(Map.of("td_charge", 1), Teardown.runs(order));
        assertEquals(List.of("td_charge"), calls(run));
        // the lane torn down while it waited for the charge kept calling, and was parked; the one
        // that read the charge's result returned
        List<Thread.State> lanes = stopped(order);
        assertEquals(Thread.State.TERMINATED, lanes.get(lanes.size() - 1), lanes.toString());
        assertEquals(Set.of(Thread.State.WAITING), Set.copyOf(lanes.subList(0, lanes.size() - 1)), lanes.toString());
        List<String> warnings = warnings(run);
        assertEquals(lanes.size() - 1, warnings.size(), "one warning for each parked lane: " + warnings);
        assertTrue(warnings.get(0).contains("the last at Teardown.retryOnThrowable:") && warnings.get(0).contains("parked"),
                warnings.get(0));
        execution.assertReplays(Teardown.class);
    }

    @Test
    void anExceptionThrownForAnyThrowableFailsTheWorkflowOnlyWhenTheChargeFailed() throws Exception {
        String order = order();
        WorkflowHandle<String> run = start(Teardown::wrapAndRethrow, order);

        ServerExecution charged = completed(run, order);
        assertEquals("charged " + order, run.result(WAIT));
        assertEquals(Map.of("td_charge", 1), Teardown.runs(order));
        assertEveryLaneEnded(order, run);
        charged.assertReplays(Teardown.class);

        String declined = "declined-" + order;
        WorkflowHandle<String> failed = start(Teardown::wrapAndRethrow, declined);
        ServerExecution execution = ended(failed, declined);
        assertEquals("FAILED", execution.status());
        assertTrue(execution.reason().contains("could not charge " + declined), execution.reason());
        assertEquals(Map.of("td_charge", 1), Teardown.runs(declined));
        assertEveryLaneEnded(declined, failed);
    }

    @Test
    void aFallbackForAnyThrowableIsReturnedOnlyWhenTheChargeFailed() throws Exception {
        String order = order();
        WorkflowHandle<String> run = start(Teardown::fallback, order);

        ServerExecution charged = completed(run, order);
        assertEquals("charged " + order, run.result(WAIT));
        assertEquals(Map.of("td_charge", 1), Teardown.runs(order));
        assertEveryLaneEnded(order, run);
        charged.assertReplays(Teardown.class);

        String declined = "declined-" + order;
        WorkflowHandle<String> fellBack = start(Teardown::fallback, declined);
        ServerExecution notCharged = completed(fellBack, declined);
        assertEquals("not charged", fellBack.result(WAIT));
        assertEquals(Map.of("td_charge", 1), Teardown.runs(declined));
        assertEveryLaneEnded(declined, fellBack);
        notCharged.assertReplays(Teardown.class);
    }

    @Test
    void aDoWhileWhoseBodyCatchesAnyThrowableChargesOnce() throws Exception {
        String order = order();
        WorkflowHandle<String> run = start(Teardown::doWhileBodyCatches, order);

        ServerExecution execution = completed(run, order);
        assertEquals("charged " + order, run.result(WAIT));
        assertEquals(Map.of("td_charge", 1), Teardown.runs(order));
        assertEquals(List.of("td_charge"), calls(run));
        assertEveryLaneEnded(order, run);
        execution.assertReplays(Teardown.class);
    }

    @Test
    void aDoWhileWhoseConditionCatchesAnyThrowableGoesRoundOnce() throws Exception {
        String order = order();
        WorkflowHandle<String> run = start(Teardown::doWhileConditionCatches, order);

        ServerExecution execution = completed(run, order);
        assertEquals("settled after 1 pass", run.result(WAIT));
        assertEquals(Map.of("td_status", 1), Teardown.runs(order));
        assertEquals(List.of("td_status"), calls(run));
        assertEveryLaneEnded(order, run);
        execution.assertReplays(Teardown.class);
    }

    /** The condition said to go on waiting: the wait that follows it is where the lane would stay. */
    @Test
    void aWaitWhoseConditionCatchesAnyThrowableAsksOnce() throws Exception {
        String order = order();
        WorkflowHandle<String> run = start(Teardown::waitConditionCatches, order);

        ServerExecution execution = completed(run, order);
        assertEquals("settled", run.result(WAIT));
        assertEquals(Map.of("td_status", 1), Teardown.runs(order));
        assertEquals(List.of("td_status"), calls(run));
        assertFalse(execution.refs().stream().anyMatch(ref -> ref.startsWith("condition")),
                "the condition held when it was asked, so no wait is drawn: " + execution.refs());
        assertEveryLaneEnded(order, run);
        execution.assertReplays(Teardown.class);
    }

    @Test
    void anUndoAtEveryLevelOfADeepCallRunsOnlyWhenTheChargeFailed() throws Exception {
        String order = order();
        WorkflowHandle<String> run = start(Teardown::undoAtEveryLevel, order);

        ServerExecution execution = completed(run, order);
        assertEquals("charged " + order, run.result(WAIT));
        assertEquals(Map.of("td_charge", 1), Teardown.runs(order), "nothing failed: nothing is refunded");
        // 150 levels each made a call while the lane unwound, and none of them kept it: it ended
        assertEveryLaneEnded(order, run);
        execution.assertReplays(Teardown.class);
    }

    @Test
    void aLaneThatRetriesOnAnyThrowableRunsBesideOneThatCatchesNothing() throws Exception {
        String order = order();
        WorkflowHandle<String> run = start(Teardown::twoLanes, order);

        ServerExecution execution = completed(run, order);
        assertEquals("charged " + order + ", noted " + order, run.result(WAIT));
        assertEquals(Map.of("td_charge", 1, "td_note", 1), Teardown.runs(order));
        assertEquals(Set.of(Thread.State.TERMINATED), Set.copyOf(stopped(order)), "the main lane");
        assertEquals(Set.of(Thread.State.TERMINATED), Set.copyOf(stopped(order + " noting")), "the lane that catches nothing");
        List<Thread.State> charging = stopped(order + " charging");
        long parked = charging.stream().filter(state -> state == Thread.State.WAITING).count();
        assertTrue(parked >= 1, "the lane torn down at its charge is parked: " + charging);
        List<String> warnings = warnings(run);
        assertEquals(parked, warnings.size(), "one warning for each parked lane: " + warnings);
        assertTrue(warnings.stream().allMatch(w -> w.startsWith("Lane fork_1.0 of workflow") && w.contains("parked")),
                warnings.toString());
        execution.assertReplays(Teardown.class);
    }

    /** Last: were a parked lane to run on, this would leave the worker no processor for the tests after it. */
    @Test
    @Order(Integer.MAX_VALUE)
    void theWorkerRunsOtherWorkflowsAfterMoreParkedLanesThanItHasProcessors() throws Exception {
        // a lane that ran on would keep a processor: twice as many as there are would leave none
        int runs = 2 * Runtime.getRuntime().availableProcessors();
        List<String> orders = new ArrayList<>();
        List<WorkflowHandle<String>> retried = new ArrayList<>();
        for (int i = 0; i < runs; i++) {
            orders.add(order());
            retried.add(start(Teardown::retryOnThrowable, orders.get(i)));
        }
        for (int i = 0; i < runs; i++) {
            completed(retried.get(i), orders.get(i));
            assertTrue(stopped(orders.get(i)).contains(Thread.State.WAITING), "run " + i + " left a parked lane");
        }

        String order = order();
        WorkflowHandle<String> other = start(Teardown::fallback, order);
        completed(other, order);
        assertEquals("charged " + order, other.result(WAIT));
    }

    private static String order() {
        return "order-" + UUID.randomUUID();
    }

    private WorkflowHandle<String> start(Fn1<Teardown, String, String> workflow, String order) {
        WorkflowHandle<String> run = hosted.conductor().start(workflow, order);
        started.add(run);
        return run;
    }

    /**
     * The execution once it has ended. Every workflow here calls each of its tasks once, so the
     * wait fails as soon as a task has run a second time for the order: code that goes round again
     * goes round for ever.
     */
    private static ServerExecution ended(WorkflowHandle<String> run, String order) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (true) {
            Map<String, Integer> runs = Teardown.runs(order);
            assertTrue(runs.values().stream().allMatch(n -> n <= 1), "a task the code calls once ran again: " + runs);
            ServerExecution execution = ServerExecution.of(hosted.client(), run.workflowId());
            if (!"RUNNING".equals(execution.status())) {
                return execution;
            }
            assertTrue(System.nanoTime() < deadline, "still running after " + WAIT + ", having run " + runs);
            Thread.sleep(50);
        }
    }

    /** The execution once it has ended, which it did as {@code COMPLETED}. */
    private static ServerExecution completed(WorkflowHandle<String> run, String order) throws InterruptedException {
        ServerExecution execution = ended(run, order);
        assertEquals("COMPLETED", execution.status(), execution.reason() + ", tasks: " + execution.refs());
        return execution;
    }

    /** The tasks the code called, by reference name, in the order the server scheduled them. */
    private static List<String> calls(WorkflowHandle<String> run) {
        return ServerExecution.of(hosted.client(), run.workflowId()).tasks().stream()
                .filter(t -> String.valueOf(t.get("taskDefName")).startsWith("td_")
                        && !String.valueOf(t.get("taskDefName")).endsWith(".code"))
                .map(t -> String.valueOf(t.get("referenceTaskName"))).toList();
    }

    /**
     * The state of each thread the code ran on, once none of them runs: {@code TERMINATED} for a
     * lane that ended, {@code WAITING} for one parked for good. The code ran from the top at least
     * twice, so at least one lane was torn down while it waited.
     */
    private static List<Thread.State> stopped(String order) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
            List<Thread.State> states = Teardown.threads(order).stream().map(Thread::getState).toList();
            if (!states.contains(Thread.State.RUNNABLE) || System.nanoTime() > deadline) {
                assertFalse(states.contains(Thread.State.RUNNABLE), "a lane of " + order + " runs on: " + states);
                assertTrue(states.size() >= 2, "the code ran from the top " + states.size() + " time(s): no lane was torn down");
                return states;
            }
            Thread.sleep(20);
        }
    }

    /** Every lane the code ran on ended: none was parked, and nothing was logged about one. */
    private static void assertEveryLaneEnded(String order, WorkflowHandle<String> run) throws InterruptedException {
        assertEquals(Set.of(Thread.State.TERMINATED), Set.copyOf(stopped(order)), "the lanes of " + order);
        assertEquals(List.of(), warnings(run));
    }

    /** What the replayer warned about this execution. */
    private static List<String> warnings(WorkflowHandle<String> run) {
        return List.copyOf(LOG.list).stream()
                .filter(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains(run.workflowId()))
                .map(ILoggingEvent::getFormattedMessage).toList();
    }
}
