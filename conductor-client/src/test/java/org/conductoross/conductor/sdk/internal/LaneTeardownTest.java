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

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import teardownfixture.TeardownCode.BranchReturnsAFallback;
import teardownfixture.TeardownCode.BranchWrapsAndRethrows;
import teardownfixture.TeardownCode.CallsInFinally;
import teardownfixture.TeardownCode.CatchesThrowable;
import teardownfixture.TeardownCode.ConditionCatches;
import teardownfixture.TeardownCode.DoWhileBodyCatches;
import teardownfixture.TeardownCode.DoWhileConditionCatches;
import teardownfixture.TeardownCode.DoesAsItIsToldWhenTornDown;
import teardownfixture.TeardownCode.HoldsOnWithoutCalling;
import teardownfixture.TeardownCode.HumanConditionCatches;
import teardownfixture.TeardownCode.RecordsAndBranches;
import teardownfixture.TeardownCode.ReturnsAFallback;
import teardownfixture.TeardownCode.ReturnsIntoACall;
import teardownfixture.TeardownCode.ThreeBranchesHoldOn;
import teardownfixture.TeardownCode.UndoesAThousandThings;
import teardownfixture.TeardownCode.UndoesAtEveryLevel;
import teardownfixture.TeardownCode.WrapsAndRethrows;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tearing down a paused execution ({@link Replayer#close}): the worker drops its copy of the code,
 * and the execution is as it was. Each lane is unwound by an error thrown into the call it waits
 * in. Whatever the code does with that error, a teardown changes nothing the continuation
 * reported, does not wait for code that will not end, and leaves no lane running.
 */
class LaneTeardownTest {

    private final ListAppender<ILoggingEvent> log = new ListAppender<>();

    @BeforeEach
    void listen() {
        ReturnsIntoACall.wentOn = false;
        log.start();
        ((Logger) LoggerFactory.getLogger(Replayer.class)).addAppender(log);
    }

    @AfterEach
    void stopListening() {
        ((Logger) LoggerFactory.getLogger(Replayer.class)).detachAppender(log);
    }

    private List<String> warnings() {
        return log.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
    }

    // ---------------------------------------------------- a teardown changes nothing reported

    @Test
    void aTeardownChangesNothingWhenTheCodeRetriesOnThrowable() {
        assertTheTeardownChangesNothing(CatchesThrowable.class);
    }

    @Test
    void aTeardownChangesNothingWhenTheCodeThrowsItsOwnExceptionForIt() {
        assertTheTeardownChangesNothing(WrapsAndRethrows.class);
    }

    @Test
    void aTeardownChangesNothingWhenTheCodeReturnsAFallbackForIt() {
        assertTheTeardownChangesNothing(ReturnsAFallback.class);
    }

    @Test
    void aTeardownChangesNothingWhenADoWhileBodyCatchesIt() {
        assertTheTeardownChangesNothing(DoWhileBodyCatches.class);
    }

    @Test
    void aTeardownChangesNothingWhenADoWhileConditionCatchesIt() {
        assertTheTeardownChangesNothing(DoWhileConditionCatches.class);
    }

    @Test
    void aTeardownChangesNothingWhenTheConditionOfAWaitCatchesIt() {
        assertTheTeardownChangesNothing(ConditionCatches.class);
        assertTheTeardownChangesNothing(HumanConditionCatches.class);
    }

    @Test
    void aTeardownChangesNothingWhenABranchCatchesIt() {
        assertTheTeardownChangesNothing(BranchReturnsAFallback.class);
        assertTheTeardownChangesNothing(BranchWrapsAndRethrows.class);
    }

    /** What the first continuation sends is the same after the lanes are torn down as before. */
    private static void assertTheTeardownChangesNothing(Class<?> type) {
        Replayer replayer = replayer(type);
        Replayer.Outcome outcome = replayer.begin("main", 1);
        String before = String.valueOf(outcome.output);
        assertTrue(before.contains("lt_step") && before.contains("done=false"),
                "the continuation schedules the task and waits for it: " + before);
        replayer.close();
        assertEquals(before, String.valueOf(outcome.output), "what " + type.getSimpleName() + " sends");
    }

    // ---------------------------------------------------- no lane is left running

    @Test
    void aLaneThatKeepsCallingAfterTheTeardownIsParkedAndSaysSoOnce() throws Exception {
        CatchesThrowable.caught.set(0);
        Replayer replayer = replayer(CatchesThrowable.class);
        replayer.begin("main", 1);
        long started = System.nanoTime();
        replayer.close();
        long tookMs = (System.nanoTime() - started) / 1_000_000;

        assertTrue(tookMs < 1900, "close waited " + tookMs + " ms for a lane that cannot end");
        Thread lane = CatchesThrowable.lane;
        awaitState(lane, Thread.State.WAITING);
        Thread.sleep(100);
        assertEquals(Thread.State.WAITING, lane.getState(), "the lane stays parked");
        assertEquals(Replayer.ABORTS_BEFORE_PARKING, CatchesThrowable.caught.get(),
                "the teardown was thrown into the code that many times, and not once more");
        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("Lane main of workflow wf-1")
                        && warnings.get(0).contains("the last at TeardownCode$CatchesThrowable.run:")
                        && warnings.get(0).contains("parked"),
                warnings.get(0));
    }

    /** An interrupt wakes a parked thread: the lane parks again, and its code does not run on. */
    @Test
    void aParkedLaneStaysParkedWhenItIsInterrupted() throws Exception {
        CatchesThrowable.caught.set(0);
        Replayer replayer = replayer(CatchesThrowable.class);
        replayer.begin("main", 1);
        replayer.close();
        Thread lane = CatchesThrowable.lane;
        awaitState(lane, Thread.State.WAITING);

        lane.interrupt(); // (the thread is runnable from here until it parks again)
        awaitState(lane, Thread.State.WAITING);
        for (int i = 0; i < 10; i++) {
            Thread.sleep(10);
            assertEquals(Thread.State.WAITING, lane.getState(), "the lane, once it has parked again after an interrupt");
        }
        assertEquals(Replayer.ABORTS_BEFORE_PARKING, CatchesThrowable.caught.get());
        assertEquals(1, warnings().size(), warnings().toString());
    }

    @Test
    void aLaneWhoseDoWhileBodyCatchesTheTeardownEnds() throws Exception {
        assertTheLaneEnds(DoWhileBodyCatches.class, () -> DoWhileBodyCatches.lane);
    }

    /** doWhile keeps its engine for all its passes: after a body that caught the teardown, no pass begins. */
    @Test
    void aDoWhileWhoseBodyCaughtTheTeardownDoesNotAskItsCondition() throws Exception {
        DoWhileBodyCatches.asked.set(0);
        assertTheLaneEnds(DoWhileBodyCatches.class, () -> DoWhileBodyCatches.lane);
        assertEquals(0, DoWhileBodyCatches.asked.get(), "times the loop's condition was asked after the teardown");
    }

    @Test
    void aLaneWhoseDoWhileConditionCatchesTheTeardownEnds() throws Exception {
        assertTheLaneEnds(DoWhileConditionCatches.class, () -> DoWhileConditionCatches.lane);
    }

    /** The wait that follows the condition is where such a lane would stay, with nothing to wake it. */
    @Test
    void aLaneWhoseConditionCatchesTheTeardownEndsAtTheWaitThatFollows() throws Exception {
        assertTheLaneEnds(ConditionCatches.class, () -> ConditionCatches.lane);
        assertTheLaneEnds(HumanConditionCatches.class, () -> HumanConditionCatches.lane);
    }

    @Test
    void aLaneThatThrowsItsOwnExceptionOrReturnsForTheTeardownEnds() throws Exception {
        assertTheLaneEnds(WrapsAndRethrows.class, () -> WrapsAndRethrows.lane);
        assertTheLaneEnds(ReturnsAFallback.class, () -> ReturnsAFallback.lane);
    }

    // ------------------------------------ no call returns after the teardown, whatever its lambda did

    /*
     * The code's own lambda was torn down at a call it made, caught that, and returned to the call
     * that ran it: that call throws the teardown too. It does not go on with what the lambda
     * returned, and the code after it does not run.
     */

    @Test
    void aWaitThrowsTheTeardownItsConditionCaughtWhenItWasFirstAsked() throws Exception {
        Replayer replayer = replayer(ReturnsIntoACall.class, "intoAWait");
        assertTheCallThrowsTheTeardown(replayer, replayer.begin("main", 1));
    }

    @Test
    void aWaitThrowsTheTeardownItsConditionCaughtWhenAReplayAskedItAgainAtTheEnd() throws Exception {
        WorkflowSpec spec = spec(ReturnsIntoACall.class, "intoAWaitThatEnded");
        Replayer replayer = new Replayer(spec, spec.newInstance(), afterTheWaitEnded(spec));
        assertTheCallThrowsTheTeardown(replayer, replayer.begin("main", 2));
    }

    @Test
    void aWaitThrowsTheTeardownItsConditionCaughtWhenAParkedLaneAskedItAgainAtTheEnd() throws Exception {
        WorkflowSpec spec = spec(ReturnsIntoACall.class, "intoAWaitThatEnded");
        Replayer replayer = replayer(ReturnsIntoACall.class, "intoAWaitThatEnded");
        Replayer.Outcome waiting = replayer.begin("main", 1);
        assertTrue(String.valueOf(waiting.output).contains("taskReferenceName=condition"), "the lane waits: " + waiting.output);
        assertTheCallThrowsTheTeardown(replayer, replayer.proceed("main", 2, afterTheWaitEnded(spec)));
    }

    @Test
    void aHumanWaitThrowsTheTeardownItsConditionCaught() throws Exception {
        Replayer replayer = replayer(ReturnsIntoACall.class, "intoAHumanWait");
        assertTheCallThrowsTheTeardown(replayer, replayer.begin("main", 1));
    }

    @Test
    void aDoWhileThrowsTheTeardownItsConditionCaught() throws Exception {
        Replayer replayer = replayer(ReturnsIntoACall.class, "intoADoWhile");
        assertTheCallThrowsTheTeardown(replayer, replayer.begin("main", 1));
    }

    @Test
    void onceThrowsTheTeardownItsSupplierCaught() throws Exception {
        Replayer replayer = replayer(ReturnsIntoACall.class, "intoOnce");
        assertTheCallThrowsTheTeardown(replayer, replayer.begin("main", 1));
    }

    @Test
    void aSwitchThrowsTheTeardownItsCaseCaught() throws Exception {
        Replayer replayer = replayer(ReturnsIntoACall.class, "intoASwitch");
        assertTheCallThrowsTheTeardown(replayer, replayer.begin("main", 1));
    }

    /** Tears down a lane that paused at the task call its lambda makes; the call that ran the lambda must throw. */
    private void assertTheCallThrowsTheTeardown(Replayer replayer, Replayer.Outcome paused) throws Exception {
        assertTrue(String.valueOf(paused.output).contains("taskReferenceName=lt_step"), "the lane paused at the lambda's call: " + paused.output);
        assertEquals(false, paused.output.get("done"));
        assertFalse(ReturnsIntoACall.wentOn);
        String before = String.valueOf(paused.output);
        replayer.close();
        ReturnsIntoACall.lane.join(2000);

        assertEquals(Thread.State.TERMINATED, ReturnsIntoACall.lane.getState());
        assertFalse(ReturnsIntoACall.wentOn, "the code went on after the call its lane was torn down in");
        assertEquals(before, String.valueOf(paused.output));
        assertEquals(List.of(), warnings());
    }

    /**
     * The execution of {@code intoAWaitThatEnded} once its wait has ended: the wait is recorded and
     * complete, and the lane's second continuation, which the wait's end resumes, is offered.
     */
    private static Execution afterTheWaitEnded(WorkflowSpec spec) {
        Map<String, Object> second = marker(2, false);
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", "condition");
        entry.put("taskReferenceName", "condition");
        entry.put("type", "WAIT");
        entry.put("metadata", Map.of("lane", "main", "continuation", Map.of("lane", "main", "n", 2)));
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("taskId", "id-condition");
        task.put("referenceTaskName", "condition");
        task.put("taskType", "WAIT");
        task.put("status", "COMPLETED");
        task.put("seq", 1);
        task.put("outputData", Map.of());
        task.put("workflowTask", Map.of("type", "WAIT", "metadata", Map.of("lane", "main", "continuation", 2)));
        task.put("continuation", second);
        return execution(spec, List.of(entry), List.of(task), marker(1, true));
    }

    /** A marker of the main lane's continuation {@code n}: applied, or offered and not yet applied. */
    private static Map<String, Object> marker(int n, boolean applied) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lane", "main");
        m.put("n", n);
        if (applied) {
            m.put("endTime", 1L);
        }
        m.put("leased", !applied);
        m.put("resumedWith", Map.of());
        m.put("recorded", Map.of());
        return m;
    }

    // ------------------------------------ what holds wherever the engine's own code may be changed

    /**
     * What a continuation sends is a copy, made while its lanes are paused: no list or map in it
     * is one the replayer keeps. So nothing a lane does later, torn down or not, can change it.
     */
    @Test
    void whatAContinuationSendsHoldsNoListOrMapTheReplayerKeeps() throws Exception {
        Replayer replayer = replayer(RecordsAndBranches.class);
        Replayer.Outcome outcome = replayer.begin("main", 1);

        Set<Object> kept = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object lane : ((Map<?, ?>) field(replayer, Replayer.class, "lanes")).values()) {
            listsAndMaps(field(lane, lane.getClass(), "root"), kept);
        }
        listsAndMaps(field(replayer, Replayer.class, "newlyRecorded"), kept);
        Set<Object> sent = Collections.newSetFromMap(new IdentityHashMap<>());
        listsAndMaps(outcome.output.get("fragment"), sent);
        listsAndMaps(outcome.output.get("recorded"), sent);
        replayer.close();

        assertTrue(String.valueOf(outcome.output.get("recorded")).contains("kind"), "a value was recorded: " + outcome.output);
        assertTrue(String.valueOf(outcome.output.get("fragment")).contains("decisionCases"), "a call was drawn inside a case: " + outcome.output);
        assertTrue(kept.size() > 6 && sent.size() >= kept.size(), kept.size() + " kept, " + sent.size() + " sent");
        sent.retainAll(kept);
        assertEquals(0, sent.size(), "lists and maps the completion shares with the replayer: " + sent);
    }

    /**
     * A torn-down lane never waits: nothing would wake it. No call lets it come to a wait (above),
     * and the wait itself throws the teardown at a lane that comes to it some other way. Here the
     * code, having caught the teardown, goes straight to the engine's wait.
     */
    @Test
    void aTornDownLaneThatComesToAWaitIsThrownOutOfIt() throws Exception {
        Replayer replayer = replayer(DoesAsItIsToldWhenTornDown.class);
        Method pause = Replayer.class.getDeclaredMethod("pause", Class.forName(Replayer.class.getName() + "$Lane"));
        pause.setAccessible(true);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        DoesAsItIsToldWhenTornDown.whenTornDown = () -> {
            try {
                pause.invoke(replayer, Engine.CURRENT.get());
            } catch (InvocationTargetException e) {
                thrown.set(e.getCause());
            } catch (IllegalAccessException e) {
                thrown.set(e);
            }
        };
        try {
            replayer.begin("main", 1);
            replayer.close();
            DoesAsItIsToldWhenTornDown.lane.join(2000);
        } finally {
            DoesAsItIsToldWhenTornDown.whenTornDown = () -> {};
        }

        assertEquals(Thread.State.TERMINATED, DoesAsItIsToldWhenTornDown.lane.getState());
        assertTrue(thrown.get() instanceof Error, "the wait threw the teardown: " + thrown.get());
        assertEquals(List.of(), warnings());
    }

    private static Object field(Object of, Class<?> declaredIn, String name) throws ReflectiveOperationException {
        Field f = declaredIn.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(of);
    }

    /** Every list and map in a value, at any depth, by identity. */
    private static void listsAndMaps(Object value, Set<Object> into) {
        if (value instanceof Map<?, ?> map) {
            into.add(map);
            map.values().forEach(v -> listsAndMaps(v, into));
        } else if (value instanceof List<?> list) {
            into.add(list);
            list.forEach(v -> listsAndMaps(v, into));
        }
    }

    // ---------------------------------------------------- cleanup that calls is not mistaken for it

    @Test
    void aLaneThatCallsInAFinallyBlockStillEnds() throws Exception {
        assertTheLaneEnds(CallsInFinally.class, () -> CallsInFinally.lane);
    }

    @Test
    void aLaneThatUndoesAThousandThingsWhileItUnwindsStillEnds() throws Exception {
        UndoesAThousandThings.attempts.set(0);
        assertTheLaneEnds(UndoesAThousandThings.class, () -> UndoesAThousandThings.lane);
        assertEquals(1000, UndoesAThousandThings.attempts.get(), "every one of them was tried");
    }

    @Test
    void aLaneThatUndoesAtEveryLevelOfADeepCallStillEnds() throws Exception {
        assertTheLaneEnds(UndoesAtEveryLevel.class, () -> UndoesAtEveryLevel.lane);
    }

    /** The lane's thread ends when the replayer is closed, and nothing is logged about it. */
    private void assertTheLaneEnds(Class<?> type, java.util.function.Supplier<Thread> laneOf) throws Exception {
        Replayer replayer = replayer(type);
        replayer.begin("main", 1);
        Thread lane = laneOf.get();
        long started = System.nanoTime();
        replayer.close();
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        lane.join(2000);
        assertEquals(Thread.State.TERMINATED, lane.getState(), "the lane of " + type.getSimpleName());
        assertEquals(List.of(), warnings(), "a lane that ended is not reported");
        assertTrue(tookMs < 1900, "close waited " + tookMs + " ms for the lane of " + type.getSimpleName());
    }

    // ---------------------------------------------------- a torn-down lane completes nothing

    @Test
    void aBranchThatReturnsOrThrowsForTheTeardownIsNeverDone() {
        for (Class<?> type : List.of(BranchReturnsAFallback.class, BranchWrapsAndRethrows.class)) {
            Replayer replayer = replayer(type);
            replayer.begin("main", 1);
            replayer.close();
            Future<String> branch = type == BranchReturnsAFallback.class
                    ? BranchReturnsAFallback.branch : BranchWrapsAndRethrows.branch;
            assertFalse(branch.isDone(), "the branch of " + type.getSimpleName()
                    + " ended with what its code made of the teardown");
        }
    }

    // ---------------------------------------------------- close does not wait on code that holds on

    @Test
    void closeGivesALaneThatHoldsOnTwoSecondsAndSaysItDidNotEnd() throws Exception {
        HoldsOnWithoutCalling.letGo = new CountDownLatch(1);
        try {
            Replayer replayer = replayer(HoldsOnWithoutCalling.class);
            replayer.begin("main", 1);
            long started = System.nanoTime();
            replayer.close();
            long tookMs = (System.nanoTime() - started) / 1_000_000;

            assertTrue(tookMs >= 2000 && tookMs < 4000, "close took " + tookMs + " ms");
            assertEquals(List.of("Lane main of workflow wf-1 did not end within 2 seconds of being torn down"), warnings());
        } finally {
            HoldsOnWithoutCalling.letGo.countDown();
        }
        HoldsOnWithoutCalling.lane.join(5000);
        assertEquals(Thread.State.TERMINATED, HoldsOnWithoutCalling.lane.getState(), "it ends when its code does");
    }

    /** The lanes unwind at the same time: the two seconds are for all of them, not for each. */
    @Test
    void closeGivesAllTheLanesThatHoldOnTwoSecondsBetweenThem() throws Exception {
        ThreeBranchesHoldOn.lanes.clear();
        ThreeBranchesHoldOn.letGo = new CountDownLatch(1);
        try {
            Replayer replayer = replayer(ThreeBranchesHoldOn.class);
            replayer.begin("main", 1);
            assertEquals(3, ThreeBranchesHoldOn.lanes.size());
            long started = System.nanoTime();
            replayer.close();
            long tookMs = (System.nanoTime() - started) / 1_000_000;

            // two seconds for each would be six
            assertTrue(tookMs >= 2000 && tookMs < 4000, "close took " + tookMs + " ms");
            assertEquals(List.of("Lanes fork_1.0, fork_1.1, fork_1.2 of workflow wf-1 did not end within 2 seconds of being torn"
                    + " down"), warnings());
        } finally {
            ThreeBranchesHoldOn.letGo.countDown();
        }
        for (Thread lane : ThreeBranchesHoldOn.lanes) {
            lane.join(5000);
            assertEquals(Thread.State.TERMINATED, lane.getState(), "it ends when its code does");
        }
    }

    private static void awaitState(Thread thread, Thread.State state) throws InterruptedException {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (thread.getState() != state && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(state, thread.getState());
    }

    /** A replayer on an execution that has just started: its first continuation is offered, nothing is recorded. */
    private static Replayer replayer(Class<?> type) {
        return replayer(type, "run");
    }

    /** As above, for the workflow that is this method of the class. */
    private static Replayer replayer(Class<?> type, String method) {
        WorkflowSpec spec = spec(type, method);
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("leased", true); // the first continuation, offered and not yet applied
        marker.put("resumedWith", Map.of());
        marker.put("recorded", Map.of());
        return new Replayer(spec, spec.newInstance(), execution(spec, List.of(), List.of(), marker));
    }

    private static WorkflowSpec spec(Class<?> type, String method) {
        return WorkflowSpec.of(type).stream().filter(s -> s.method.getName().equals(method)).findFirst().orElseThrow();
    }

    /** An execution of the workflow with these entries in its definition, these tasks, and this first marker. */
    private static Execution execution(WorkflowSpec spec, List<Map<String, Object>> entries, List<Map<String, Object>> tasks,
                                       Map<String, Object> bootstrap) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("workflowId", "wf-1");
        json.put("status", "RUNNING");
        json.put("input", Map.of());
        json.put("workflowDefinition", Map.of("name", spec.name, "tasks", entries));
        json.put("tasks", tasks);
        json.put("nativeState", Map.of("bootstrap", bootstrap));
        return new Execution(json);
    }
}
