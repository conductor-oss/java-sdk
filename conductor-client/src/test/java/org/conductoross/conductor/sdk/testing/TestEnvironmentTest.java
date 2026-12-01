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
package org.conductoross.conductor.sdk.testing;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;
import com.netflix.conductor.sdk.workflow.task.WorkflowInstanceIdInputParam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test environment behaves as a server does, on both engines. */
class TestEnvironmentTest {

    public static class Kid {
        @Workflow(name = "te_kid")
        public String run(@InputParam("x") String x) {
            if (x.isEmpty()) {
                throw new IllegalArgumentException("empty");
            }
            return "kid(" + x + ")";
        }
    }

    public static class Parent {
        @Workflow(name = "te_parent")
        public String run(@InputParam("x") String x) {
            try {
                return Conductor.child(Kid::run, x);
            } catch (TaskFailure e) {
                return "fallback: " + e.getReason();
            }
        }
    }

    public static class Charges {
        @Workflow(name = "te_charges")
        public String run(@InputParam("x") String x) {
            String a = Conductor.task("te_charge").ref("charge_eu").input("x", x).as(String.class);
            String b = Conductor.task("te_charge").ref("charge_eu").input("x", x).as(String.class);
            return a + "+" + b;
        }
    }

    public static class Slow {
        static volatile java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(0);

        @WorkerTask(value = "te_slow", responseTimeoutSeconds = 60)
        public String slow(@InputParam("x") String x) {
            try {
                held.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "slow(" + x + ")";
        }
    }

    public static class UsesSlow {
        private final Slow slow;

        public UsesSlow(Slow slow) {
            this.slow = slow;
        }

        @Workflow(name = "te_uses_slow")
        public String run(@InputParam("x") String x) {
            return slow.slow(x);
        }
    }

    public static class Gate {
        private boolean open;

        @Signal
        public void open() {
            open = true;
        }

        @Workflow(name = "te_gate")
        public String run(@InputParam("x") String x) {
            return Conductor.awaitCondition(() -> open, java.time.Duration.ofMinutes(1)) ? "opened" : "timed out";
        }
    }

    public static class Whose {
        @WorkerTask("te_whose")
        public String whose(@WorkflowInstanceIdInputParam String workflowId, @InputParam("x") String x) {
            return x + "@" + workflowId;
        }

        @Workflow(name = "te_whose_run")
        public String run(@InputParam("x") String x) {
            return Conductor.task("te_whose").input("x", x).as(String.class);
        }
    }

    public static class CallsWhose {
        private final Whose whose;

        public CallsWhose(Whose whose) {
            this.whose = whose;
        }

        @Workflow(name = "te_calls_whose")
        public String run(@InputParam("x") String x) {
            return whose.whose(null, x);
        }
    }

    @Test
    void aTaskParameterMarkedForTheWorkflowIdGetsTheExecutionsIdOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Whose.class, CallsWhose.class).tasks(new Whose());
                TestRun<String> byName = env.start(Whose::run, "a");
                assertEquals("a@" + byName.workflowId(), byName.result());

                // called on the task's stub: the id is not sent as input, the worker fills it
                TestRun<String> byStub = env.start(CallsWhose::run, "b");
                assertEquals("b@" + byStub.workflowId(), byStub.result());
                assertEquals(java.util.Map.of("x", "b"), byStub.inputOf("te_whose"));
            }
        }
    }

    @Test
    void aChildThatFailsReachesTheParentAsATaskFailureOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Parent.class, Kid.class);
                assertEquals("kid(a)", env.start(Parent::run, "a").result());
                assertEquals("fallback: IllegalArgumentException: empty", env.start(Parent::run, "").result());
            }
        }
    }

    @Test
    void aStubForTheReferenceNameInTheCodeAnswersEveryCallOnBothEngines() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Charges.class);
                env.task("charge_eu").answer(input -> "eu-" + input.get("x"));
                assertEquals("eu-1+eu-1", env.start(Charges::run, "1").result());
            }
        }
    }

    @Test
    void inMemoryASignalAfterTheRunHasRunIsRefusedNotDropped() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(Gate.class);
            TestRun<String> run = env.start(Gate::run, "x");
            assertEquals("timed out", run.result());
            assertThrows(IllegalStateException.class, () -> run.signal(Gate::open));

            TestRun<String> signalled = env.start(Gate::run, "x");
            String id = signalled.workflowId(); // does not run it
            signalled.signal(Gate::open);
            assertEquals("opened", signalled.result());
            assertEquals(id, signalled.workflowId());
        }
    }

    @Test
    void whatACutOffHostHoldsIsTakenOverWhenItsLeaseRunsOut() {
        Slow.held = new java.util.concurrent.CountDownLatch(1);
        try (DurableTestEnvironment env =
                DurableTestEnvironment.inMemoryServer().hosts(2).workflows(UsesSlow.class).tasks(new Slow())) {
            env.host(1).kill(); // host-0 alone takes the task
            InMemoryServer server = env.server();
            TestRun<String> run = env.start(UsesSlow::run, "a");
            long until = System.currentTimeMillis() + 10_000;
            while (server.call(() -> server.engine.runs.get(run.workflowId()).rows.stream()
                    .noneMatch(r -> r.ref.equals("te_slow") && "IN_PROGRESS".equals(r.status)))) {
                assertTrue(System.currentTimeMillis() < until, "host-0 took the task");
                Thread.onSpinWait();
            }
            env.host(0).partition(); // it holds the task and cannot answer
            env.host(1).start();
            Slow.held.countDown();

            // the task's 60 s response timeout ran out in the server's time, and host-1 ran it
            assertEquals("slow(a)", run.result());
            env.host(0).heal();
        }
    }
}
