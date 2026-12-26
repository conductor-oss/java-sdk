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
package callforms;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Functions;
import org.conductoross.conductor.sdk.LlmCall;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every SDK call that takes code accepts a method that returns nothing, and a lambda that does what
 * a method reference does, where it once took only a method reference of a method with a result.
 */
class CallFormsTest {

    public record Status(boolean done) {}

    public static class Forms {
        @WorkerTask("cft_process")
        public void process(@InputParam("item") String item) {}

        @WorkerTask("cft_label")
        public String label(@InputParam("item") String item) {
            return "label:" + item;
        }

        @WorkerTask("cft_check")
        public Status check(@InputParam("id") String id) {
            return new Status(true);
        }

        @Workflow(name = "cft_child_void")
        public void childVoid(@InputParam("x") String x) {
            process("child-" + x);
        }

        @Workflow(name = "cft_child_value")
        public String childValue(@InputParam("x") String x) {
            return label(x);
        }

        @Workflow(name = "cft_main")
        public String run(@InputParam("in") String in) {
            forEach("fe_void_ref", List.of("a", "b"), this::process);
            List<String> labels = forEach("fe_lambda", List.of("c"), item -> label(item));
            Future<Void> f = async(() -> process("async-void"));
            Future<String> g = async(() -> label("async-value"));
            join(f, g);
            fanOutEach("fan_void", List.of("d", "e"), item -> process(item));
            List<String> fan = fanOut("fan_value", List.of("f"), item -> label(item));
            once("once_void", () -> {});
            child(Forms::childVoid, "x");
            String cv = child((Forms w, String s) -> w.childValue(s), "y");
            startWorkflow(Forms::childVoid, "z");
            Status st = repeatUntil(() -> check("j"), s -> s.done(), Backoff.every(Duration.ofSeconds(1)).attempts(3));
            return labels + " " + g.resultNow() + " " + fan + " " + cv + " " + st.done();
        }

        @Workflow(name = "cft_each_in_code")
        public String eachInCode(@InputParam("in") String in) {
            forEach("process_some", List.of("apples", "oranges", "banana"), item -> {
                if (item.equals("apples")) {
                    process(item);
                }
            });
            return "done";
        }

        @Workflow(name = "cft_void_main")
        public void runVoid(@InputParam("in") String in) {
            process(in);
        }
    }

    @Test
    void everyFormRunsOnTheServer() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(Forms.class);
            TestRun<String> run = env.start(Forms::run, "in");
            assertEquals("[label:c] label:async-value [label:f] label:y true", run.result());
            List<String> ran = run.ranTasks();
            for (String ref : List.of("fe_void_ref", "fe_lambda", "fork", "fork_join", "fan_void", "fan_value",
                    "cft_child_void", "cft_child_value", "start_cft_child_void", "poll")) {
                assertTrue(ran.contains(ref), ref + " in " + ran);
            }
            // fanOutEach ran a lane per item, after the async lane's cft_process
            assertTrue(ran.contains("cft_process_2") && ran.contains("cft_process_3"), String.valueOf(ran));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void aForEachBodyThatIsCodeIsALoopOfTheCodeWithAPassPerItem() {
        // 02-protocol.md §9: a forEach whose body is code runs it here once per item, as doWhile does
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(Forms.class);
            TestRun<String> run = env.start(Forms::eachInCode, "in");
            assertEquals("done", run.result());
            assertEquals(List.of("cft_process"), run.ranTasks()); // only the first item's pass calls it
            WorkflowTask entry = new WorkflowClient(env.conductor().client()).getWorkflow(run.workflowId(), false)
                    .getWorkflowDefinition().getTasks().get(0);
            assertEquals("cft_process", entry.getTaskReferenceName());
            assertEquals(List.of("process_some"), entry.getMetadata().get("loops"));
            assertEquals(List.of(1), entry.getMetadata().get("passes"));
            assertEquals(Map.of("process_some", 3), entry.getMetadata().get("loopItems"), "three passes, two of them empty");
        }
    }

    @Test
    void aLambdaStartsTheWorkflowItCalls() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(Forms.class);
            TestRun<String> run = env.start((Forms w, String s) -> w.run(s), "in");
            assertEquals("[label:c] label:async-value [label:f] label:y true", run.result());
        }
    }

    @Test
    void aWorkflowThatReturnsNothingStarts() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            env.workflows(Forms.class);
            TestRun<Void> run = env.start(Forms::runVoid, "v");
            assertEquals(null, run.result());
            assertEquals(List.of("cft_process"), run.ranTasks());
        }
    }

    public static class Handlers {
        public void add(Integer n) {}

        public Integer bump(Integer n) {
            return n;
        }

        public Integer count() {
            return 0;
        }
    }

    @Test
    void aLambdaThatOnlyCallsAMethodIsThatMethod() throws Exception {
        assertEquals(Handlers.class.getMethod("add", Integer.class),
                MethodRefs.resolve((Functions.Proc1<Handlers, Integer>) (Handlers h, Integer n) -> h.add(n)));
        assertEquals(Handlers.class.getMethod("bump", Integer.class),
                MethodRefs.resolve((Functions.Fn1<Handlers, Integer, Integer>) (Handlers h, Integer n) -> h.bump(n)));
        assertEquals(Handlers.class.getMethod("count"),
                MethodRefs.resolve((Functions.Fn0<Handlers, Integer>) h -> h.count()));
        assertEquals(Status.class.getMethod("done"), MethodRefs.resolve((Functions.Pred<Status>) st -> st.done()));
        // a lambda that does more than call the method names no one method
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MethodRefs.resolve((Functions.Fn1<Handlers, Integer, Integer>) (Handlers h, Integer n) -> h.bump(n + 1)));
        assertTrue(e.getMessage().contains("got a lambda that does more"), e.getMessage());
    }

    @Test
    void aToolIsATaskThatReturnsNothingOrALambda() {
        assertEquals("cft_process", LlmCall.Tool.of(Forms::process, "process an item").name());
        assertEquals("cft_label", LlmCall.Tool.of((Forms w, String s) -> w.label(s), "label").name());
    }
}
