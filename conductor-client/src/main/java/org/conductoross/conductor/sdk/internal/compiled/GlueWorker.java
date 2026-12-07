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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;

import com.netflix.conductor.client.worker.Worker;
import com.netflix.conductor.common.metadata.tasks.Task;
import com.netflix.conductor.common.metadata.tasks.TaskResult;

/**
 * Runs a compiled workflow's glue tasks: the Java the server cannot compute. Each task runs the
 * workflow method from the top with the outputs of the calls the execution already made, and stops
 * at the next call, a return or a throw: its output says which ({@code path}) and carries the call's
 * input, the workflow's output, or the error. A Java exception is an answer, not a failure of the task.
 */
public final class GlueWorker implements Worker {

    private final Compiler.Compiled compiled;
    private final int pollingInterval;

    public GlueWorker(Compiler.Compiled compiled, int pollingInterval) {
        this.compiled = compiled;
        this.pollingInterval = pollingInterval;
    }

    @Override
    public String getTaskDefName() {
        return compiled.glueType;
    }

    @Override
    public int getPollingInterval() {
        return pollingInterval;
    }

    @Override
    @SuppressWarnings("unchecked")
    public TaskResult execute(Task task) {
        TaskResult result = new TaskResult(task);
        Map<String, Object> in = task.getInputData();
        if (in.containsKey("check")) {
            return check(result, String.valueOf(in.get("check")), in.get("value"));
        }
        String at = String.valueOf(in.get("at"));
        Evaluator.GluePoint point = compiled.gluePoints.get(at);
        if (point == null) {
            result.setStatus(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR);
            result.setReasonForIncompletion("this host's build has no glue step " + at + " for " + compiled.glueType);
            return result;
        }
        Map<String, Object> outputs = in.get("outputs") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Map<String, Object> input = in.get("input") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        GlueEngine engine = new GlueEngine(compiled, point, outputs, String.valueOf(in.get("workflowId")));
        Map<String, Object> out = new LinkedHashMap<>();
        WorkflowSpec spec = compiled.spec;
        Engine before = Engine.CURRENT.get();
        Engine.CURRENT.set(engine);
        try {
            Method method = spec.method;
            Object[] args = WorkflowSpec.decodeInput(method, input);
            Object returned = method.invoke(spec.newInstance(), args);
            try {
                engine.checkNothingSkipped();
            } catch (GlueEngine.Divergence d) {
                // the same answer on every retry: the workflow fails now, saying why
                return diverged(result, d);
            }
            if (!point.mayReturn) {
                // the graph ends here only where Java throws: Java returned
                return diverged(result, new GlueEngine.Divergence("compiled decision disagreed with Java at " + at
                        + ": the compiled workflow expects the code to throw or call a task there, and the code returns"));
            }
            out.put("path", "return");
            out.put("output", Json.encodeOutput(returned));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof GlueEngine.Frontier f) {
                try {
                    engine.checkNothingSkipped();
                } catch (GlueEngine.Divergence d) {
                    return diverged(result, d);
                }
                out.put("path", f.ref);
                out.put("name", f.command.name);
                out.put("input", Json.plain(f.command.input));
            } else if (cause instanceof GlueEngine.Divergence d) {
                return diverged(result, d);
            } else {
                out.put("path", "throw");
                out.put("error", errorOf(cause, method(spec)));
            }
        } catch (IllegalArgumentException e) {
            // the input does not decode into the method's parameters: as the native engine fails it
            out.put("path", "throw");
            out.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        } catch (ReflectiveOperationException e) {
            result.setStatus(TaskResult.Status.FAILED);
            result.setReasonForIncompletion("cannot run " + spec.method + ": " + e);
            return result;
        } finally {
            if (before == null) {
                Engine.CURRENT.remove();
            } else {
                Engine.CURRENT.set(before);
            }
        }
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(out);
        return result;
    }

    /**
     * A value decoded into its Java type and encoded again, as a native run receives it; a value
     * the decoder refuses fails the task, and the workflow, as it fails a native run.
     */
    @SuppressWarnings("unchecked")
    private TaskResult check(TaskResult result, String id, Object value) {
        if (!compiled.checks.containsKey(id)) {
            result.setStatus(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR);
            result.setReasonForIncompletion("this host's build has no check " + id + " for " + compiled.glueType);
            return result;
        }
        org.conductoross.conductor.sdk.internal.Command cmd = compiled.checks.get(id);
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> map = value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            if (cmd == null) {
                Method method = compiled.spec.method;
                Object[] args = WorkflowSpec.decodeInput(method, map);
                out.put("value", args.length == 0 ? Map.of() : WorkflowSpec.encodeInput(method, args));
            } else {
                Object decoded = GlueEngine.decode(cmd, map);
                out.put("value", Json.plain(decoded));
            }
        } catch (IllegalArgumentException | ClassCastException e) {
            result.setStatus(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR);
            result.setReasonForIncompletion(e.getClass().getSimpleName() + ": " + e.getMessage());
            return result;
        }
        result.setStatus(TaskResult.Status.COMPLETED);
        result.setOutputData(out);
        return result;
    }

    private static Method method(WorkflowSpec spec) {
        return spec.method;
    }

    private static TaskResult diverged(TaskResult result, GlueEngine.Divergence d) {
        result.setStatus(TaskResult.Status.FAILED_WITH_TERMINAL_ERROR);
        result.setReasonForIncompletion(d.getMessage());
        return result;
    }

    /** The reason the workflow fails with, as the native engine words it. */
    static String errorOf(Throwable t, Method method) {
        if (t instanceof WorkflowFailedException || t instanceof TaskFailure) {
            return t.getMessage();
        }
        if (!(t instanceof RuntimeException) && !(t instanceof Error)) {
            // a checked exception out of the workflow method
            return t.toString();
        }
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}
