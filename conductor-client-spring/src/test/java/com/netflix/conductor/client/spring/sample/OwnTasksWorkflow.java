/*
 * Copyright 2020 Conductor Authors.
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
package com.netflix.conductor.client.spring.sample;

import org.conductoross.conductor.sdk.Workflow;
import org.springframework.core.env.Environment;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/** A workflow class with a task of its own, not a bean, that needs a task class and a dependency from the context. */
public class OwnTasksWorkflow {

    private final SampleTasks tasks;
    private final Environment environment;

    public OwnTasksWorkflow(SampleTasks tasks, Environment environment) {
        this.tasks = tasks;
        this.environment = environment;
    }

    public SampleTasks tasks() {
        return tasks;
    }

    public Environment environment() {
        return environment;
    }

    @WorkerTask("spring_own_echo")
    public String echo(String input) {
        return input;
    }

    @Workflow(name = "spring_own_tasks", version = 1)
    public String run(String input) {
        return echo(input);
    }
}
