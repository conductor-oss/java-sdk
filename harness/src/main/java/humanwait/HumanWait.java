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
package humanwait;

import java.time.Duration;
import java.util.Map;

import org.conductoross.conductor.sdk.HumanOutcome;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.human;

/**
 * An approval that a withdrawal ends, and then a task: the code goes on after the condition ended
 * the human task's wait. The server closes the human task as SKIPPED and must still schedule the
 * task the code calls next. {@code HumanWaitServerTest} runs it on a server.
 */
public class HumanWait {

    public static class Tasks {
        @WorkerTask("hw_notify")
        public String notify(@InputParam("x") String x) {
            return "notified(" + x + ")";
        }
    }

    private final Tasks tasks;

    @Variable
    boolean withdrawn;

    public HumanWait(Tasks tasks) {
        this.tasks = tasks;
    }

    @Signal
    public void withdraw() {
        withdrawn = true;
    }

    @Workflow(name = "hw_approve_then_notify")
    public String run(@InputParam("item") String item) {
        HumanOutcome<Map> o = human("approve").awaitUnless(Map.class, Duration.ofHours(1), () -> withdrawn);
        return tasks.notify(item + ":" + o.ended());
    }
}
