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
package startapi;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Workflows of two to four parameters are started, run as children and attached to; updates of every shape. */
class StartAndUpdateShapesTest {

    public record Order(String id, int quantity) {}

    public static class Tasks {
        @WorkerTask("sa_join")
        public String join(@InputParam("parts") List<String> parts) {
            return String.join("|", parts);
        }
    }

    public static class Transfer {
        private final Tasks tasks;

        public Transfer(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "sa_transfer")
        public String run(@InputParam("from") String from, @InputParam("to") String to) {
            return tasks.join(List.of(from, to));
        }
    }

    public static class Three {
        @Workflow(name = "sa_three")
        public String run(@InputParam("name") String name, @InputParam("count") int count, @InputParam("rush") boolean rush) {
            return name + "x" + count + (rush ? "!" : "");
        }
    }

    public static class Four {
        @Workflow(name = "sa_four")
        public String run(@InputParam("a") String a, @InputParam("b") String b, @InputParam("c") String c,
                @InputParam("order") Order order) {
            return a + b + c + ":" + order.id() + "/" + order.quantity();
        }
    }

    /** Runs the others as children, with their arguments as given. */
    public static class Parent {
        @Workflow(name = "sa_parent")
        public String run(@InputParam("x") String x) {
            Conductor.startWorkflow(Three::run, x, 1, false); // not waited for
            return Conductor.child(Transfer::run, x, "vault") + " " + Conductor.child(Three::run, x, 2, true) + " "
                    + Conductor.child(Four::run, "a", "b", "c", new Order(x, 4));
        }
    }

    public static class Cart {
        @Variable private List<String> items = new ArrayList<>();
        @Variable private String note = "";
        @Variable private boolean checkedOut;

        @Update
        public int add(String item) {
            items.add(item);
            return items.size();
        }

        @Update
        public int clear() {
            int had = items.size();
            items.clear();
            return had;
        }

        @Update
        public void note(String text) {
            if (text.isBlank()) {
                throw new IllegalArgumentException("blank note");
            }
            note = text;
        }

        @Update
        public void checkout() {
            checkedOut = true;
        }

        @Workflow(name = "sa_cart")
        public String run() {
            Conductor.awaitCondition(() -> checkedOut, Duration.ofHours(1));
            return items + " " + note;
        }
    }

    private static DurableTestEnvironment[] bothEngines() {
        return new DurableTestEnvironment[] {DurableTestEnvironment.inMemory(), DurableTestEnvironment.inMemoryServer()};
    }

    @Test
    void workflowsOfTwoToFourParametersStartAndRunAsChildrenOnBothEngines() {
        for (DurableTestEnvironment env : bothEngines()) {
            try (env) {
                env.workflows(Transfer.class, Three.class, Four.class, Parent.class).tasks(new Tasks());
                assertEquals("acct-1|acct-2", env.start(Transfer::run, "acct-1", "acct-2").result());
                assertEquals("mugx3!", env.start(Three::run, "mug", 3, true).result());
                assertEquals("abc:o-1/2", env.start(Four::run, "a", "b", "c", new Order("o-1", 2)).result());
                assertEquals("p|vault px2! abc:p/4", env.start(Parent::run, "p").result());
                // a null argument is null in the workflow, as for a one-parameter workflow
                assertEquals("nullx0", env.start(Three::run, null, 0, false).result());
            }
        }
    }

    @Test
    void theClientStartsExecutesAndAttachesToWorkflowsOfSeveralParameters() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(Transfer.class, Three.class, Four.class).tasks(new Tasks());
            Conductor conductor = env.conductor();
            Duration wait = Duration.ofSeconds(10);

            WorkflowHandle<String> started = conductor.start(Transfer::run, "a", "b");
            assertEquals("a|b", conductor.attach(Transfer::run, started.workflowId()).result(wait));
            assertEquals("nx1", conductor.execute(Three::run, "n", 1, false, wait));
            assertEquals("xyz:o/1", conductor.execute(Four::run, "x", "y", "z", new Order("o", 1), wait));

            WorkflowHandle<String> keyed = conductor.newExecution(Transfer::run).idempotencyKey("t-1").correlationId("c-1")
                    .start("c", "d");
            assertEquals("c|d", keyed.result(wait));
            // Conductor's start ignores the key: the same key starts another execution
            assertNotEquals(keyed.workflowId(),
                    conductor.newExecution(Transfer::run).idempotencyKey("t-1").start("c", "d").workflowId());
            assertEquals("kx2", conductor.newExecution(Three::run).priority(5).start("k", 2, false).result(wait));
            assertEquals("123:o/9",
                    conductor.newExecution(Four::run).start("1", "2", "3", new Order("o", 9)).result(wait));
        }
    }

    @Test
    void updatesWithNoArgumentOrNoValueReachTheirHandlersOnBothEngines() {
        for (DurableTestEnvironment env : bothEngines()) {
            try (env) {
                env.workflows(Cart.class);
                TestRun<String> cart = env.start(Cart::run);
                assertEquals(1, cart.update(Cart::add, "mug"));
                assertEquals(2, cart.update(Cart::add, "pen"));
                assertEquals(2, cart.update(Cart::clear)); // no argument, a value
                cart.update(Cart::add, "lamp");
                cart.update(Cart::note, "gift"); // an argument, no value
                IllegalStateException failed = assertThrows(IllegalStateException.class, () -> cart.update(Cart::note, " "));
                assertTrue(failed.getMessage().contains("blank note"), failed.getMessage());
                cart.update(Cart::checkout); // neither
                assertEquals("[lamp] gift", cart.result());
            }
        }
    }
}
