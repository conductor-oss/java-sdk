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
package examples;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.LlmCall;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.*;

/** Every SDK call that takes code, given a void method and a lambda where it once needed a method reference. */
public class CallForms {

    public record Status(boolean done) {}

    @WorkerTask("cf_process")
    public void process(String item) {
        System.out.println("cf_process " + item);
    }

    @WorkerTask("cf_label")
    public String label(String item) {
        return "label:" + item;
    }

    @WorkerTask("cf_check")
    public Status check(String id) {
        return new Status(true);
    }

    @Workflow(name = "cf_child_void")
    public void childVoid(String x) {
        process("child-" + x);
    }

    @Workflow(name = "cf_child_value")
    public String childValue(String x) {
        return label(x);
    }

    @Workflow(name = "cf_main")
    public String run(String in) {
        forEach("fe_void_ref", List.of("a", "b"), this::process);
        List<String> labels = forEach("fe_lambda", List.of("c"), item -> label(item));
        Future<Void> f = async(() -> process("async-void"));
        Future<String> g = async(() -> label("async-value"));
        join(f, g);
        fanOutEach("fan_void", List.of("d", "e"), item -> process(item));
        List<String> fan = fanOut("fan_value", List.of("f"), item -> label(item));
        once("once_void", () -> System.out.println("once side effect"));
        child(CallForms::childVoid, "x");
        String cv = child((CallForms w, String s) -> w.childValue(s), "y");
        startWorkflow(CallForms::childVoid, "z");
        Status st = repeatUntil(() -> check("j"), s -> s.done(), Backoff.every(Duration.ofSeconds(1)).attempts(3));
        return labels + " " + g.resultNow() + " " + fan + " " + cv + " " + st.done();
    }

    @Workflow(name = "cf_void_main")
    public void runVoid(String in) {
        process(in);
    }

    public static void main(String[] args) throws Exception {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(CallForms.class).startHosting();
            Duration t = Duration.ofMinutes(2);
            WorkflowHandle<String> main = conductor.start(CallForms::run, "in");
            System.out.println("PROOF cf_main " + main.workflowId() + " -> " + main.result(t));
            WorkflowHandle<String> byLambda = conductor.start((CallForms w, String s) -> w.run(s), "in2");
            System.out.println("PROOF start(lambda) " + byLambda.workflowId() + " -> " + byLambda.result(t));
            WorkflowHandle<Void> v = conductor.start(CallForms::runVoid, "v1");
            v.result(t);
            System.out.println("PROOF start(void) " + v.workflowId());
            conductor.execute(CallForms::runVoid, "v2", t);
            System.out.println("PROOF execute(void) done");
            WorkflowHandle<Void> nv = conductor.newExecution(CallForms::runVoid).correlationId("cf-void").start("v3");
            nv.result(t);
            System.out.println("PROOF newExecution(void) " + nv.workflowId());
            System.out.println("PROOF search(void) " + conductor.search(CallForms::runVoid).correlationId("cf-void").limit(1).list().size());
            WorkflowHandle<Void> attached = conductor.attach(CallForms::runVoid, nv.workflowId());
            System.out.println("PROOF attach(void) " + attached.workflowId());
            System.out.println("PROOF Tool.of(void) " + LlmCall.Tool.of(CallForms::process, "process an item").name());
            System.out.println("PROOF Tool.of(lambda) " + LlmCall.Tool.of((CallForms w, String s) -> w.label(s), "label").name());
        }
    }
}
