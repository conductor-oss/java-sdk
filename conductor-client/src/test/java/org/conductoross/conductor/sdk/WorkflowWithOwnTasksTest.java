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
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One class with {@code @Workflow} and {@code @WorkerTask} methods: the workflow calls its tasks directly. */
class WorkflowWithOwnTasksTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final AtomicInteger RAN = new AtomicInteger();

    public static class Base {
        @WorkerTask("own_audit")
        protected String audit(@InputParam("text") String text) {
            RAN.incrementAndGet();
            return "audited " + text;
        }
    }

    public static class Transfer extends Base {
        private final String prefix = "txn-";

        @WorkerTask("own_withdraw")
        public int withdraw(@InputParam("cents") int cents) {
            RAN.incrementAndGet();
            return cents;
        }

        @WorkerTask("own_deposit")
        String deposit(@InputParam("to") String to, @InputParam("cents") int cents) {
            RAN.incrementAndGet();
            return to + ":" + cents;
        }

        @Workflow(name = "own_transfer", version = 1)
        public String run(@InputParam("to") String to, @InputParam("cents") int cents) {
            int taken = withdraw(cents);
            Conductor.sleep(Duration.ofSeconds(1));
            return prefix + inner(to, taken) + " " + audit(to);
        }

        /** A helper runs in the workflow, and calls tasks from it. */
        private String inner(String to, int cents) {
            return this.deposit(to, cents);
        }

        @Workflow(name = "own_parallel", version = 1)
        public String parallel(@InputParam("to") String to) throws Exception {
            Future<String> a = Conductor.async(() -> deposit(to, 1));
            Future<String> b = Conductor.async(() -> deposit(to, 2));
            Conductor.join(a, b);
            return a.get() + " " + b.get();
        }
    }

    public static class Compiled {
        @WorkerTask("own_compiled_greet")
        public String greet(@InputParam("name") String name) {
            RAN.incrementAndGet();
            return "hello " + name;
        }

        @Workflow(name = "own_compiled", version = 1, compiled = true)
        public String run(@InputParam("name") String name) {
            return greet(name);
        }
    }

    public static class Others {
        @WorkerTask("own_other")
        public String other() {
            RAN.incrementAndGet();
            return "other";
        }
    }

    public static class Mixed {
        private final Others others;

        public Mixed(Others others) {
            this.others = others;
        }

        @WorkerTask("own_mixed")
        public String mine() {
            RAN.incrementAndGet();
            return "mine";
        }

        @Workflow(name = "own_mixed_wf", version = 1)
        public String run() {
            return mine() + " " + others.other();
        }
    }

    public static class PrivateTask {
        @WorkerTask("own_private")
        private String hidden() {
            return "";
        }

        @Workflow(name = "own_private_wf", version = 1)
        public String run() {
            return hidden();
        }
    }

    public static final class FinalClass {
        @WorkerTask("own_final")
        public String task() {
            return "";
        }

        @Workflow(name = "own_final_wf", version = 1)
        public String run() {
            return task();
        }
    }

    @BeforeEach
    void reset() {
        RAN.set(0);
    }

    private static DurableTestEnvironment server() {
        return DurableTestEnvironment.inMemoryServer();
    }

    @Test
    void theWorkflowSchedulesItsOwnTasks() {
        try (DurableTestEnvironment env = server().workflows(Transfer.class)) {
            Transfer transfer = env.conductor().workflowStub(Transfer.class, WAIT);
            assertEquals("txn-ada:5 audited ada", transfer.run("ada", 5));
            assertEquals(3, RAN.get());
        }
    }

    @Test
    void aReplayDoesNotRunTheTasksAgain() {
        try (DurableTestEnvironment env = server()
                .setting("conductor.workflow.all.parkTimeout", "0") // nothing kept: each continuation replays
                .workflows(Transfer.class)) {
            assertEquals("txn-ada:5 audited ada", env.conductor().workflowStub(Transfer.class, WAIT).run("ada", 5));
            assertEquals(3, RAN.get());
        }
    }

    @Test
    void theTasksRunInParallelLanes() throws Exception {
        try (DurableTestEnvironment env = server().workflows(Transfer.class)) {
            assertEquals("ada:1 ada:2", env.conductor().workflowStub(Transfer.class, WAIT).parallel("ada"));
            assertEquals(2, RAN.get());
        }
    }

    @Test
    void inMemoryTheTasksRunToo() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()
                .workflows(Transfer.class)) {
            assertEquals("txn-ada:5 audited ada", env.start(Transfer::run, "ada", 5).result());
            assertEquals(3, RAN.get());
        }
    }

    @Test
    void theDefinitionDrawsTheTasks() {
        String definitions = Conductor.definitions(Transfer.class).toString();
        assertTrue(definitions.contains("own_withdraw"), definitions);
        assertTrue(definitions.contains("own_deposit"), definitions);
        assertTrue(definitions.contains("own_audit"), definitions);
    }

    @Test
    void aCompiledWorkflowCompilesToItsOwnTask() {
        String definition = Conductor.definitions(Compiled.class).toString();
        assertTrue(definition.contains("type=SIMPLE") && definition.contains("own_compiled_greet"), definition);
        assertEquals(0, RAN.get());
    }

    @Test
    void ownTasksAndInjectedOnes() {
        try (DurableTestEnvironment env = server().workflows(Mixed.class).tasks(new Others())) {
            assertEquals("mine other", env.conductor().workflowStub(Mixed.class, WAIT).run());
            assertEquals(2, RAN.get());
        }
    }

    @Test
    void whatCannotBeOverriddenFailsWhenHosted() {
        assertTrue(hosting(PrivateTask.class).contains("hidden is private"));
        assertTrue(hosting(FinalClass.class).contains("is final"));
    }

    private static String hosting(Class<?> type) {
        try (DurableTestEnvironment env = server().workflows(type)) {
            return assertThrows(RuntimeException.class, env::conductor).getMessage();
        }
    }

    @Test
    void aFactoryThatCreatesOneIsRefused() {
        try (DurableTestEnvironment env = server().workflows(Transfer.class, Transfer::new)) {
            assertTrue(assertThrows(RuntimeException.class, env::conductor).getMessage().contains("created by a factory"));
        }
    }

    @Test
    void aWorkflowStubIsNotATaskObject() {
        try (DurableTestEnvironment env = server().workflows(Transfer.class)) {
            Conductor conductor = env.conductor();
            Transfer stub = conductor.workflowStub(Transfer.class);
            assertTrue(assertThrows(IllegalArgumentException.class, () -> conductor.tasks(stub))
                    .getMessage().contains("new Transfer(...)"));
        }
    }

    /** A task object set up by the application, with a result of its own. */
    public static class Rich extends Transfer {
        @Override
        @WorkerTask("own_withdraw")
        public int withdraw(@InputParam("cents") int cents) {
            return 1000;
        }
    }

    public static class Withdrawals {
        @WorkerTask("own_withdraw")
        public int take(@InputParam("cents") int cents) {
            return 7;
        }
    }

    @Test
    void aRegisteredInstanceRunsTheTasksInstead() {
        try (DurableTestEnvironment env = server().workflows(Transfer.class).tasks(new Rich())) {
            assertEquals("txn-ada:1000 audited ada", env.conductor().workflowStub(Transfer.class, WAIT).run("ada", 5));
        }
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Transfer.class).tasks(new Rich())) {
            assertEquals("txn-ada:1000 audited ada", env.start(Transfer::run, "ada", 5).result());
        }
    }

    @Test
    void anotherClassRunsTheTaskItHasAndTheRestAreDiscovered() {
        try (DurableTestEnvironment env = server().workflows(Transfer.class).tasks(new Withdrawals())) {
            assertEquals("txn-ada:7 audited ada", env.conductor().workflowStub(Transfer.class, WAIT).run("ada", 5));
            assertEquals(2, RAN.get());
        }
    }

    @Test
    void aTestAnswersATaskOfTheWorkflow() {
        for (DurableTestEnvironment env : List.of(server(), DurableTestEnvironment.inMemory())) {
            try (env) {
                env.workflows(Transfer.class).task("own_withdraw").respond(9);
                assertEquals("txn-ada:9 audited ada", env.start(Transfer::run, "ada", 5).result());
            }
        }
    }

    @Test
    void discoveryCanBeTurnedOff() {
        try (DurableTestEnvironment env = server().workflows(Silent.class)) {
            Conductor conductor = env.conductor();
            try (Workers workers = conductor.workflows(Transfer.class).discoverTasks(false).init()) {
                WorkflowHandle<String> handle = conductor.start(Transfer::run, "ada", 5);
                assertThrows(WorkflowTimeoutException.class, () -> handle.result(Duration.ofSeconds(1)));
                assertEquals(0, RAN.get());
                handle.terminate("test over");
            }
        }
    }

    public static class Silent {
        @Workflow(name = "own_silent", version = 1)
        public void run() {}
    }
}
