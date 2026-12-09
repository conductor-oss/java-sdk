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
package gluefixture;

import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * A compiled workflow whose result Java computes after one call: a glue task that may return. In a
 * package of its own, as workflow code is: a call site is found outside the SDK's packages.
 */
public class Returns {

    public static class Tasks {
        @WorkerTask("gw_greet")
        public String greet(@InputParam("name") String name) {
            return "Hello, " + name;
        }

        @WorkerTask("gw_shout")
        public String shout(@InputParam("text") String text) {
            return text.toUpperCase();
        }
    }

    private static final Pattern VOWELS = Pattern.compile("[aeiou]");
    private final Tasks tasks;

    public Returns(Tasks tasks) {
        this.tasks = tasks;
    }

    @Workflow(name = "gw_returns")
    public String run(@InputParam("name") String name) {
        String reply = tasks.greet(name);
        return VOWELS.matcher(reply).replaceAll("_");
    }
}
