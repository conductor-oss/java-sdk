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
package replaybugs;

import java.time.Duration;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Workflows that take no input, and terminating an execution. */
class NoInputAndTerminateTest {

    public static class Tasks {
        @WorkerTask("ni_count")
        public int count(@InputParam("table") String table) {
            return table.length();
        }
    }

    /** A workflow with no input: a nightly report. */
    public static class Nightly {
        private final Tasks tasks;

        public Nightly(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ni_nightly")
        public String report() {
            return "orders=" + tasks.count("orders");
        }
    }

    /** Runs the no-input workflow as a child, with no input either. */
    public static class Weekly {
        @Workflow(name = "ni_weekly")
        public String report() {
            return "week: " + Conductor.child(Nightly::report);
        }
    }

    public static class Waits {
        @Workflow(name = "ni_waits")
        public String run() {
            Conductor.sleep(Duration.ofDays(30));
            return "woke";
        }
    }

    @Test
    void aWorkflowWithNoInputIsStartedRunAsAChildAndAttachedTo() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Nightly.class, Weekly.class).tasks(new Tasks());
                assertEquals("orders=6", env.start(Nightly::report).result());
                assertEquals("week: orders=6", env.start(Weekly::report).result());
            }
        }
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(Nightly.class).tasks(new Tasks());
            Conductor conductor = env.conductor();
            String id = conductor.start(Nightly::report).workflowId();
            assertEquals("orders=6", conductor.attach(Nightly::report, id).result(Duration.ofSeconds(10)));
            assertEquals("orders=6", conductor.execute(Nightly::report, Duration.ofSeconds(10)));
            assertEquals("orders=6",
                    conductor.newExecution(Nightly::report).correlationId("nightly-1").start().result(Duration.ofSeconds(10)));
        }
    }

    @Test
    void aTerminatedExecutionEndsAndItsResultSaysWhy() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Waits.class);
                TestRun<String> run = env.start(Waits::run).terminate("no longer needed");
                WorkflowFailedException e = assertThrows(WorkflowFailedException.class, run::result);
                assertEquals("no longer needed", e.getMessage());
            }
        }
    }
}
