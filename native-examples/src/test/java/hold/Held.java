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
package hold;

import java.time.Duration;

import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.sleep;

/**
 * A bad deploy and its rollback: the execution is started on good code, a build with incompatible
 * code holds it without failing it, and the good build continues it. {@link HeldServerTest} plays
 * the three builds against a server in Docker ({@code ./gradlew :native-examples:serverTest}).
 */
public class Held {

    // Conductor passes a stand-in whose calls schedule the tasks; the real Tasks runs on the workers.
    private final Tasks tasks;

    public Held(Tasks tasks) {
        this.tasks = tasks;
    }

    /** Which build this is: the bad one calls another task first. A test switches builds with it. */
    static volatile boolean badBuild;

    public static class Tasks {
        @WorkerTask("hold_first")
        public String first(@InputParam("x") String x) {
            return "first:" + x;
        }

        @WorkerTask("hold_other")
        public String other(@InputParam("x") String x) {
            return "other:" + x;
        }
    }

    @Workflow(name = "held_on_divergence")
    public String run(String x) {
        String a = badBuild ? tasks.other(x) : tasks.first(x); // the incompatible change
        sleep(Duration.ofSeconds(1));
        return tasks.first(a);
    }
}
