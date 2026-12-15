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
package teardown;

import java.time.Duration;

import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.InputParam;

import static org.conductoross.conductor.sdk.Conductor.awaitCondition;

/**
 * A wait whose code is unwound while a message is handled. After a message's handler has run, the
 * worker runs the code again to find the waits whose condition now holds, and drops that copy of
 * the code: the lane at the wait is unwound, and the code around the wait runs on. Each workflow
 * here changes, on its way out of the wait, something the wait's condition reads. A message that
 * changes nothing must leave it waiting. {@code TeardownServerTest} runs them on a server.
 */
public class TeardownWait {

    @Variable
    boolean approved;

    @Signal
    public void approve() {
        approved = true;
    }

    /** A message that changes nothing. An update, so that its sender knows when it has been handled. */
    @Update
    public String nudge() {
        return "nudged";
    }

    /** Waits to be approved. A finally block notes that the code left the wait, and the condition reads the note. */
    @Workflow(name = "td_wait_noting_it_left")
    public String waitNotingItLeft(@InputParam("order") String order) {
        boolean[] left = {false};
        try {
            return awaitCondition(() -> approved || left[0], Duration.ofMinutes(5)) ? "approved" : "not approved";
        } finally {
            left[0] = true;
        }
    }

    /** The same with a catch: anything thrown at the wait counts as a withdrawal, which the condition reads. */
    @Workflow(name = "td_wait_catching")
    public String waitCatching(@InputParam("order") String order) {
        boolean[] withdrawn = {false};
        try {
            return awaitCondition(() -> approved || withdrawn[0], Duration.ofMinutes(5)) ? "approved" : "not approved";
        } catch (Throwable t) {
            withdrawn[0] = true;
            throw t;
        }
    }
}
