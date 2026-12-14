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
package primitives;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;

import com.netflix.conductor.common.run.Workflow.WorkflowStatus;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.startWorkflow;

/**
 * Workflows calling workflows.
 *
 * <pre>
 *   child(Child::run, input)                 a SUB_WORKFLOW: start the child, wait for it, get its
 *                                            result. It is a full execution of its own.
 *   async(() -> child(...))                  children side by side: a child in each lane.
 *   startWorkflow(Child::run, input)         START_WORKFLOW: start it and carry on, no waiting.
 *   startWorkflow(name, version, input)      the same by name: any registered workflow, written in
 *                                            code or JSON.
 * </pre>
 */
public class SubWorkflows {

    public static class Tasks {
        @WorkerTask("p_double")
        public int twice(int n) {
            return n * 2;
        }
    }

    /** The child's input: a record, so starting it by name takes the same fields as a map. */
    public record Doubling(int n) {}

    /** The child: an ordinary workflow, here in the same file. */
    public static class Child {
        private final Tasks tasks;

        public Child(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "p_child")
        public int run(Doubling input) {
            return tasks.twice(input.n());
        }
    }

    /** A child that runs past its four-second workflow timeout. */
    public static class SlowChild {

        @Workflow(name = "p_slow_child", timeout = "PT4S")
        public int run(int n) {
            sleep(Duration.ofSeconds(10));
            return n;
        }
    }

    /** A child that ends as timed out, as a server reports it. */
    public static class TimedOutChild {

        @Workflow(name = "p_timed_out_child")
        public int run(int n) {
            throw new WorkflowFailedException(null, WorkflowStatus.TIMED_OUT, "child timed out");
        }
    }

    /** The parent of {@link SlowChild} and {@link TimedOutChild}: catches a child timeout. */
    @Workflow(name = "p_child_timeout")
    public String runCatchingTimeout(int n) {
        try {
            return "got: " + child(SlowChild::run, n);
        } catch (WorkflowFailedException e) {
            return "child failed: " + e.getMessage();
        }
    }

    /** The parent of a child that ends timed out: catches it the same way. */
    @Workflow(name = "p_timed_out_child_catch")
    public String runCatchingTimedOutChild(int n) {
        try {
            return "got: " + child(TimedOutChild::run, n);
        } catch (WorkflowFailedException e) {
            return "child failed: " + e.getMessage();
        }
    }

    @Workflow(name = "p_subworkflows")
    public String run(int n) {
        // wait for a child's result
        int doubled = child(Child::run, new Doubling(n));

        // two children at once
        Future<Integer> a = async(() -> child(Child::run, new Doubling(doubled)));
        Future<Integer> b = async(() -> child(Child::run, new Doubling(doubled + 1)));

        // fire and forget, typed and by name
        startWorkflow(Child::run, new Doubling(100));
        startWorkflow("p_child", 1, Map.of("n", 200));

        join(a, b);
        return doubled + "/" + a.resultNow() + "/" + b.resultNow();
    }
}
