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
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Starting workflows by calling a stub: the call waits, and {@code start(() -> ...)} does not. */
class WorkflowStubTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final AtomicInteger MOVED = new AtomicInteger();
    private static final AtomicInteger CONSTRUCTED = new AtomicInteger();

    public static class Tasks {
        @WorkerTask("stub_move")
        public String move(@InputParam("from") String from, @InputParam("cents") long cents) {
            MOVED.incrementAndGet();
            return from + ":" + cents;
        }
    }

    public static class Transfers {
        private final Tasks tasks;

        public Transfers(Tasks tasks) {
            CONSTRUCTED.incrementAndGet();
            this.tasks = tasks;
        }

        @Workflow(name = "stub_transfer", version = 1)
        public String transfer(@InputParam("from") String from, @InputParam("cents") long cents) {
            return tasks.move(from, cents);
        }

        @Signal
        public void cancel() {}
    }

    public static class Counting {
        @Workflow(name = "stub_count", version = 1)
        public int count(
                @InputParam("a") int a,
                @InputParam("b") int b,
                @InputParam("c") int c,
                @InputParam("d") int d,
                @InputParam("e") int e) {
            return a + b + c + d + e;
        }
    }

    public static class Silent {
        @Workflow(name = "stub_silent", version = 1)
        public void run() {}
    }

    public static class Failing {
        @Workflow(name = "stub_failing", version = 1)
        public String run() {
            throw new IllegalArgumentException("no funds");
        }
    }

    public static class Slow {
        @Workflow(name = "stub_slow", version = 1)
        public String run() {
            Conductor.sleep(Duration.ofHours(1));
            return "done";
        }
    }

    /** Calls a stub from workflow code. */
    public static class Nested {
        static Transfers stub;

        @Workflow(name = "stub_nested", version = 1)
        public String run() {
            return stub.transfer("a", 1);
        }
    }

    public static final class Final {
        @Workflow(name = "stub_final", version = 1)
        public void run() {}
    }

    public static class FinalMethod {
        @Workflow(name = "stub_final_method", version = 1)
        public final void run() {}
    }

    private DurableTestEnvironment env;
    private Conductor conductor;
    private Transfers field;
    private static Transfers staticField;

    @BeforeEach
    void start() {
        env = DurableTestEnvironment.inMemoryServer()
                .workflows(Transfers.class, Counting.class, Silent.class, Failing.class, Slow.class, Nested.class)
                .tasks(new Tasks());
        conductor = env.conductor();
        MOVED.set(0);
    }

    @AfterEach
    void stop() {
        env.close();
    }

    @Test
    void aCallStartsTheWorkflowAndReturnsItsResult() {
        Transfers transfers = conductor.workflowStub(Transfers.class, WAIT);
        assertEquals("a:5", transfers.transfer("a", 5));
        assertEquals(1, MOVED.get());
    }

    @Test
    void aStubWithNoTimeoutWaitsForTheResult() {
        assertEquals("a:5", conductor.workflowStub(Transfers.class).transfer("a", 5));
    }

    @Test
    void makingAStubDoesNotRunTheConstructor() {
        int before = CONSTRUCTED.get();
        conductor.workflowStub(Transfers.class, WAIT);
        assertEquals(before, CONSTRUCTED.get());
    }

    @Test
    void aWorkflowOfFiveParametersAndAPrimitiveResult() {
        Counting counting = conductor.workflowStub(Counting.class, WAIT);
        assertEquals(15, counting.count(1, 2, 3, 4, 5));
        WorkflowHandle<Integer> handle = conductor.start(() -> counting.count(1, 1, 1, 1, 1));
        assertEquals(5, handle.result(WAIT));
    }

    @Test
    void aWorkflowThatReturnsNothing() {
        Silent silent = conductor.workflowStub(Silent.class, WAIT);
        silent.run();
        WorkflowHandle<Void> handle = conductor.start(() -> silent.run());
        assertEquals(null, handle.result(WAIT));
        assertEquals(null, conductor.start(silent::run).result(WAIT));
    }

    @Test
    void startReturnsTheHandleWithoutWaiting() {
        Slow slow = conductor.workflowStub(Slow.class, WAIT);
        WorkflowHandle<String> handle = conductor.start(() -> slow.run());
        assertFalse(handle.status().isTerminal());
        handle.terminate("test over");
    }

    @Test
    void startAndACallOfTheSameStub() {
        Transfers transfers = conductor.workflowStub(Transfers.class, WAIT);
        WorkflowHandle<String> first = conductor.start(() -> transfers.transfer("a", 1));
        WorkflowHandle<String> second = conductor.start(() -> transfers.transfer("b", 2));
        assertNotEquals(first.workflowId(), second.workflowId());
        assertEquals("c:3", transfers.transfer("c", 3));
        assertEquals("a:1", first.result(WAIT));
        assertEquals("b:2", second.result(WAIT));
    }

    @Test
    void aStartInTheArgumentsOfAnother() {
        Transfers transfers = conductor.workflowStub(Transfers.class, WAIT);
        WorkflowHandle<String> outer = conductor.start(() -> transfers.transfer(
                conductor.start(() -> transfers.transfer("a", 1)).result(WAIT), 2));
        assertEquals("a:1:2", outer.result(WAIT));
    }

    @Test
    void aFailedWorkflowThrowsFromTheCall() {
        Failing failing = conductor.workflowStub(Failing.class, WAIT);
        WorkflowFailedException e = assertThrows(WorkflowFailedException.class, failing::run);
        assertTrue(e.getMessage().contains("no funds"), e.getMessage());
    }

    @Test
    void aCallThatReachesItsTimeoutThrowsWithTheExecutionsId() {
        Slow slow = conductor.workflowStub(Slow.class, Duration.ofMillis(300));
        WorkflowTimeoutException e = assertThrows(WorkflowTimeoutException.class, slow::run);
        WorkflowHandle<String> running = conductor.attach(Slow::run, e.getWorkflowId());
        assertFalse(running.status().isTerminal());
        running.terminate("test over");
    }

    @Test
    void aRealWorkflowObjectIsRefusedBeforeItRuns() {
        Transfers local = new Transfers(new Tasks());
        field = local;
        staticField = local;
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class, () -> conductor.start(() -> local.transfer("a", 1)));
        assertTrue(e.getMessage().contains("conductor.workflowStub(Transfers.class)"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> conductor.start(() -> field.transfer("a", 1)));
        assertThrows(IllegalArgumentException.class, () -> conductor.start(() -> staticField.transfer("a", 1)));
        assertEquals(0, MOVED.get());
    }

    @Test
    void aStubInAFieldIsStarted() {
        field = conductor.workflowStub(Transfers.class, WAIT);
        assertEquals("a:1", conductor.start(() -> field.transfer("a", 1)).result(WAIT));
    }

    @Test
    void startTakesExactlyOneUnchangedCall() {
        Transfers transfers = conductor.workflowStub(Transfers.class, WAIT);
        assertTrue(assertThrows(IllegalStateException.class, () -> conductor.start(() -> "nothing"))
                .getMessage().contains("started no workflow"));
        assertTrue(assertThrows(IllegalStateException.class, () -> conductor.start(() -> {
            transfers.transfer("a", 1);
            return transfers.transfer("b", 2);
        })).getMessage().contains("one workflow call"));
        assertTrue(assertThrows(IllegalStateException.class, () -> conductor.start(() -> transfers.transfer("a", 1) + "!"))
                .getMessage().contains("changed the result"));
        assertTrue(assertThrows(IllegalStateException.class, () -> conductor.start(() -> transfers.transfer("a", 1).trim()))
                .getMessage().contains("after it started execution"));
        // a failed start leaves nothing behind: a call waits again
        assertEquals("c:3", transfers.transfer("c", 3));
    }

    @Test
    void aStubOfAnotherConductorIsRefused() {
        try (Conductor other = Conductor.of(conductor.client())) {
            Transfers transfers = other.workflowStub(Transfers.class, WAIT);
            assertThrows(IllegalArgumentException.class, () -> conductor.start(() -> transfers.transfer("a", 1)));
        }
    }

    @Test
    void onlyWorkflowMethodsCanBeCalled() {
        Transfers transfers = conductor.workflowStub(Transfers.class, WAIT);
        assertTrue(assertThrows(UnsupportedOperationException.class, transfers::cancel)
                .getMessage().contains("WorkflowHandle"));
    }

    @Test
    void aStubCalledInWorkflowCodeFailsWithTheAlternative() {
        Nested.stub = conductor.workflowStub(Transfers.class, WAIT);
        WorkflowFailedException e = assertThrows(
                WorkflowFailedException.class, () -> conductor.execute(Nested::run, WAIT));
        assertTrue(e.getMessage().contains("Conductor.child(Transfers::transfer"), e.getMessage());
        assertEquals(0, MOVED.get());
    }

    @Test
    void classesThatCannotHaveAStub() {
        assertTrue(assertThrows(IllegalStateException.class, () -> conductor.workflowStub(Final.class))
                .getMessage().contains("is final"));
        assertTrue(assertThrows(IllegalStateException.class, () -> conductor.workflowStub(FinalMethod.class))
                .getMessage().contains("run is final"));
        assertThrows(IllegalArgumentException.class, () -> conductor.workflowStub(Tasks.class));
    }
}
