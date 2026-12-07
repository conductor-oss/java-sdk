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
package org.conductoross.conductor.sdk.internal.compiled;

import java.util.LinkedHashMap;
import java.util.Map;

import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;

import gluefixture.Returns;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A glue task runs the workflow's Java against the calls the execution made, and says where it went. */
class GlueWorkerTest {

    private static Compiler.Compiled compiled() {
        return Compiler.compile(WorkflowSpec.of(Returns.class).get(0));
    }

    private static TaskResult glue(Compiler.Compiled c, Map<String, Object> outputs) {
        Evaluator.GluePoint point = c.gluePoints.values().stream().filter(p -> p.mayReturn).findFirst()
                .orElseThrow(() -> new AssertionError("no glue step that returns: " + c.gluePoints.keySet()));
        Task task = new Task();
        task.setTaskId("t1");
        task.setWorkflowInstanceId("w1");
        task.setStatus(Task.Status.IN_PROGRESS);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("at", point.ref);
        in.put("input", Map.of("name", "Ana"));
        in.put("outputs", outputs);
        in.put("workflowId", "w1");
        task.setInputData(in);
        return new GlueWorker(c, 100).execute(task);
    }

    @Test
    void javaThatReturnsGivesTheWorkflowsOutput() {
        Compiler.Compiled c = compiled();
        TaskResult r = glue(c, Map.of("gw_greet", Map.of("result", "Hello, Ana")));
        assertEquals(TaskResult.Status.COMPLETED, r.getStatus(), r.getReasonForIncompletion());
        assertEquals("return", r.getOutputData().get("path"));
        assertEquals(Map.of("result", "H_ll_, An_"), r.getOutputData().get("output"));
    }

    @Test
    void javaThatReturnsAfterSkippingACallTheExecutionMadeFailsTheWorkflowAtOnce() {
        // the execution ran gw_shout, which this code never calls: no retry gives another answer
        Compiler.Compiled c = compiled();
        Map<String, Object> outputs = new LinkedHashMap<>();
        outputs.put("gw_greet", Map.of("result", "Hello, Ana"));
        outputs.put("gw_shout", Map.of("result", "HELLO, ANA"));
        TaskResult r = glue(c, outputs);
        assertEquals(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR, r.getStatus());
        assertTrue(r.getReasonForIncompletion().contains("compiled decision disagreed with Java")
                && r.getReasonForIncompletion().contains("gw_shout"), r.getReasonForIncompletion());
    }
}
