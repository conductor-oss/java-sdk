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
package feedback;

import java.time.Duration;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a workflow is declared and where its calls are valid: the {@code @Workflow} name as its
 * value, a {@code @Workflow} method that is not public, and a workflow call made outside workflow
 * code.
 */
class WorkflowDeclarationTest {

    public static class ByValue {
        @Workflow("incident")
        public String on(Map<String, Object> input) {
            return "x";
        }
    }

    public static class ByName {
        @Workflow(name = "incident")
        public String on(Map<String, Object> input) {
            return "x";
        }
    }

    public static class Both {
        @Workflow(value = "incident", name = "outage")
        public String on(Map<String, Object> input) {
            return "x";
        }
    }

    public static class Unnamed {
        @Workflow
        public String onCall(Map<String, Object> input) {
            return "x";
        }
    }

    public static class NotPublic {
        @Workflow("incident")
        String on(Map<String, Object> input) {
            return "x";
        }
    }

    public static class NotPublicBesideAPublicOne {
        @Workflow("incident")
        public String on(Map<String, Object> input) {
            return "x";
        }

        @Workflow("follow_up")
        protected String followUp(Map<String, Object> input) {
            return "y";
        }
    }

    public static class Tasks {
        @WorkerTask("page_on_call")
        public String page(String service) {
            // a workflow call in a worker task: it runs on the worker, not as workflow code
            return Conductor.http("notify").get("http://example.com/" + service).as(String.class);
        }

        public void notWorkflowCode() {
            Conductor.sleep(Duration.ofSeconds(1));
        }
    }

    @Test
    void theWorkflowIsNamedByTheAnnotationsValueAsByItsName() {
        assertEquals("incident", WorkflowSpec.of(ByValue.class).get(0).name);
        assertEquals("incident", WorkflowSpec.of(ByName.class).get(0).name);
        assertEquals("on_call", WorkflowSpec.of(Unnamed.class).get(0).name);
    }

    @Test
    void aWorkflowNamedTwiceDifferentlyIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> WorkflowSpec.of(Both.class));
        assertTrue(e.getMessage().contains("names its workflow twice"), e.getMessage());
    }

    @Test
    void aWorkflowMethodThatIsNotPublicIsRefusedNotSkipped() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> WorkflowSpec.of(NotPublic.class));
        assertEquals("NotPublic.on is annotated @Workflow but is not public: make it public", e.getMessage());

        IllegalArgumentException beside = assertThrows(IllegalArgumentException.class,
                () -> WorkflowSpec.of(NotPublicBesideAPublicOne.class));
        assertTrue(beside.getMessage().startsWith("NotPublicBesideAPublicOne.followUp is annotated @Workflow"),
                beside.getMessage());
    }

    /** A private workflow method that calls itself as a child, by a method reference only its class can make. */
    public record Order(String id) {}

    public static class PrivateChild {
        @Workflow("parent")
        public String parent(Order order) {
            return Conductor.child(PrivateChild::child, order);
        }

        @Workflow("private_child")
        private String child(Order order) {
            return order.id();
        }
    }

    @Test
    void aMethodReferenceToAWorkflowMethodThatIsNotPublicIsRefused() throws Exception {
        java.lang.reflect.Method child = PrivateChild.class.getDeclaredMethod("child", Order.class);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> WorkflowSpec.of(child));
        assertEquals("PrivateChild.child is annotated @Workflow but is not public: make it public", e.getMessage());

        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            Throwable run = assertThrows(Throwable.class, () -> env.start(PrivateChild::parent, new Order("o-1")).result());
            assertTrue(String.valueOf(run.getMessage()).contains("is annotated @Workflow but is not public"),
                    run.toString());
        }
    }

    @Test
    void aWorkflowCallInAWorkerTaskSaysSo() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new Tasks().page("checkout"));
        assertTrue(e.getMessage().startsWith("HttpCall.as(...) was called in Tasks.page (WorkflowDeclarationTest.java:"),
                e.getMessage());
        assertTrue(e.getMessage().contains("a @WorkerTask method. A worker task runs as ordinary Java on the worker"),
                e.getMessage());
    }

    @Test
    void aWorkflowCallOutsideWorkflowCodeNamesTheCallAndWhere() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new Tasks().notWorkflowCode());
        assertTrue(e.getMessage().startsWith("Conductor.sleep(...) was called in Tasks.notWorkflowCode ("), e.getMessage());
        assertTrue(e.getMessage().contains("only valid inside a @Workflow method that Conductor runs"), e.getMessage());
    }
}
