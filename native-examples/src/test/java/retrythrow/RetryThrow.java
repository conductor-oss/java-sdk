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
package retrythrow;


import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;

/**
 * A retry after the code threw runs it again. What the code drew in the continuation that threw
 * (an if it went past, a lane it started) is drawn again by the run after the retry: the retry
 * must not leave it behind, or the second drawing reuses its names. On the same code, the run
 * fails again where it threw. {@link RetryThrowServerTest} retries both workflows on a server in
 * Docker ({@code ./gradlew :native-examples:serverTest}).
 */
public class RetryThrow {

    public static class Tasks {
        @WorkerTask("rt_a")
        public String a(@InputParam("x") String x) {
            return "a(" + x + ")";
        }

        @WorkerTask("rt_b")
        public String b(@InputParam("x") String x) {
            return "b(" + x + ")";
        }
    }

    private final Tasks tasks;

    public RetryThrow(Tasks tasks) {
        this.tasks = tasks;
    }

    /** Throws in the continuation that went past an if: the if is drawn in the same fragment. */
    @Workflow(name = "rt_switch_then_throw")
    public String switchThenThrow(@InputParam("x") String x) {
        String r = tasks.a(x);
        if (x.equals("never")) {
            r = tasks.b(r);
        }
        if (!x.isEmpty()) {
            throw new IllegalStateException("boom");
        }
        return r;
    }

    /** Throws in the continuation that started a lane: the fork is drawn in the same fragment. */
    @Workflow(name = "rt_async_then_throw")
    public String asyncThenThrow(@InputParam("x") String x) {
        String r = tasks.a(x);
        async(() -> tasks.b(x));
        if (!x.isEmpty()) {
            throw new IllegalStateException("boom");
        }
        return r;
    }
}
