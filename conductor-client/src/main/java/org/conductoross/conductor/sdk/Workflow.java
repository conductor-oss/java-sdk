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

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as a native workflow. Any method of any class can be a workflow: its body is
 * ordinary Java. Calls to tasks and to the server steps of {@link Conductor} (sleep, child
 * workflows, HTTP, human tasks, ...) show in the workflow graph; {@code once}, {@code now}, {@code
 * random} and {@code workflowId} are recorded values, not steps.
 *
 * <p>The class must have a no-argument constructor, a sole constructor whose parameters are task
 * classes (each gets a stub that schedules its tasks), or be registered with a factory. A new
 * instance serves each execution.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Workflow {

    /**
     * Workflow name, as {@code @Workflow("incident")}; defaults to the method name in snake case.
     * The same as {@link #name}: give one of them.
     */
    String value() default "";

    /** Workflow name; defaults to the method name in snake case. The same as {@link #value}. */
    String name() default "";

    int version() default 1;

    String ownerEmail() default "native@conductor.local";

    /**
     * Compiles the method into a regular workflow definition the server runs on its own, with no
     * code host for its decisions: its calls become tasks, its decisions SWITCHes, and Java the
     * server cannot compute exactly runs in glue tasks on a host with this code. A method that has
     * what is not compiled yet (loops that call tasks, async, handlers...) is refused when the host
     * starts, with each line and why. Overridden by {@code conductor.workflow.<name>.compiled}, else
     * {@code conductor.workflow.all.compiled}. Compiling a name and version already registered as a
     * native workflow is refused: give the compiled workflow a new version.
     */
    boolean compiled() default false;

    /** Execution timeout as an ISO-8601 duration such as {@code PT2H} or {@code P3D}; empty for none. */
    String timeout() default "";

    String description() default "";

    /**
     * A workflow started when this one fails or times out, with the failed execution's id, status
     * and reason as input. Any registered workflow, native or JSON.
     */
    String failureWorkflow() default "";

    /** Version of the failure workflow; 0 means the latest. */
    int failureWorkflowVersion() default 0;

    /**
     * How many continuations of this workflow a host runs at once. The property {@code
     * conductor.workflow.<name>.threadCount}, else {@code conductor.workflow.all.threadCount},
     * overrides it.
     */
    int threadCount() default 20;

    /**
     * Milliseconds a host waits before polling again after a poll found nothing. Overridden by
     * {@code conductor.workflow.<name>.pollingInterval}, else {@code conductor.workflow.all.pollingInterval}.
     */
    int pollingInterval() default 100;

    /**
     * Milliseconds a poll waits on the server for a continuation (long poll). Overridden by
     * {@code conductor.workflow.<name>.pollTimeout}, else {@code conductor.workflow.all.pollTimeout}.
     */
    int pollTimeout() default 500;
}
