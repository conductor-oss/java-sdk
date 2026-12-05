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
import java.util.List;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.OutputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Replay fixes found in review, through the real worker path. */
class ReplayFixesTest {

    public static class Tasks {
        @WorkerTask("rf_archive")
        public String archive(@InputParam("id") String id) {
            try {
                Thread.sleep(300); // finishes after the charge
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "archived " + id;
        }

        @WorkerTask("rf_charge")
        public String charge(@InputParam("id") String id) {
            return "charged " + id;
        }
    }

    public static class Audit {
        private final Tasks tasks;

        public Audit(Tasks tasks) {
            this.tasks = tasks;
        }

        /** A joined branch that returned at once, leaving a lane of its own running. */
        @Workflow(name = "rf_audit")
        public String run(@InputParam("id") String id) {
            Future<String> audit = async(() -> {
                async(() -> tasks.archive(id));
                return "queued";
            });
            Future<String> pay = async(() -> tasks.charge(id));
            join(audit, pay);
            return audit.resultNow() + "/" + pay.resultNow();
        }
    }

    public static class Inventory {
        @WorkerTask("rf_hosts")
        public @OutputParam("hosts") List<String> hosts(@InputParam("region") String region) {
            return List.of(region + "-1", region + "-2");
        }
    }

    public static class Fleet {
        private final Inventory inventory;

        public Fleet(Inventory inventory) {
            this.inventory = inventory;
        }

        @Workflow(name = "rf_fleet")
        public String run(@InputParam("region") String region) {
            return String.join(",", inventory.hosts(region));
        }
    }

    /** A workflow and a handler declared in a superclass; the handler not public. */
    public abstract static class Approvals {
        @org.conductoross.conductor.sdk.Variable
        boolean approved;

        @org.conductoross.conductor.sdk.Signal
        void approve() {
            approved = true;
        }

        @Workflow(name = "rf_approvals")
        public String run(@InputParam("item") String item) {
            boolean ok = Conductor.awaitCondition(() -> approved, Duration.ofHours(1));
            return label() + ":" + item + ":" + (ok ? "approved" : "timed out");
        }

        abstract String label();
    }

    public static class PurchaseApprovals extends Approvals {
        @Override
        String label() {
            return "purchase";
        }
    }

    public enum Region {
        EU,
        US;

        @Override
        public String toString() {
            return name().toLowerCase();
        }
    }

    public static class Routing {
        @Workflow(name = "rf_routing")
        public String run(@InputParam("region") Region region) {
            return Conductor.switchOn("region", region)
                    .when(Region.EU, () -> "to Frankfurt")
                    .when(Region.US, () -> "to Ohio")
                    .otherwise(() -> "nowhere")
                    .get();
        }
    }

    @Test
    void aJoinOnABranchThatLeftALaneRunningWaitsForThatLaneToo() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()
                .workflows(Audit.class)
                .tasks(new Tasks())
                .resultTimeout(Duration.ofSeconds(20))) {
            assertEquals("queued/charged a", env.start(Audit::run, "a").result());
        }
    }

    @Test
    void anEnumWithItsOwnToStringTakesItsCase() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Routing.class);
                assertEquals("to Frankfurt", env.start(Routing::run, Region.EU).result());
                assertEquals("to Ohio", env.start(Routing::run, Region.US).result());
            }
        }
    }

    @Test
    void aResultNamedWithOutputParamReachesTheCode() {
        for (DurableTestEnvironment env : new DurableTestEnvironment[] {
            DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()
        }) {
            try (env) {
                env.workflows(Fleet.class).tasks(new Inventory());
                assertEquals("eu-1,eu-2", env.start(Fleet::run, "eu").result());
            }
        }
    }

    @Test
    void aWorkflowAndANonPublicSignalInheritedFromASuperclassWork() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().workflows(PurchaseApprovals.class)) {
            var run = env.start(PurchaseApprovals::run, "laptop");
            run.signal(PurchaseApprovals::approve);
            assertEquals("purchase:laptop:approved", run.result());
        }
    }
}
