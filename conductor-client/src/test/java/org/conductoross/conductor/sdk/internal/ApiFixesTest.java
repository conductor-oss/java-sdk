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
package org.conductoross.conductor.sdk.internal;

import java.time.Duration;

import org.conductoross.conductor.sdk.Backoff;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Small API fixes found in review. */
class ApiFixesTest {

    public record JobStatus(boolean isDone) {}

    public static class Status {
        public boolean isReady() {
            return true;
        }
    }

    public static class Tasks {
        @WorkerTask("af_step")
        public String step(@InputParam("x") String x) {
            return x;
        }

        @Override
        public String toString() {
            return "Tasks";
        }
    }

    @Test
    void anExplicitMaxSurvivesAFactorSetAfterIt() {
        Backoff b = Backoff.every(Duration.ofSeconds(10)).max(Duration.ofSeconds(10)).factor(2);
        assertEquals(Duration.ofSeconds(10), b.delay(4));
        assertEquals(Duration.ofSeconds(10), b.max());
        // and the defaults: the interval while waits do not grow, else a day
        assertEquals(Duration.ofSeconds(10), Backoff.every(Duration.ofSeconds(10)).max());
        assertEquals(Duration.ofDays(1), Backoff.every(Duration.ofSeconds(10)).factor(2).max());
    }

    @Test
    void aRecordPropertyIsNamedAsJacksonWritesIt() throws Exception {
        assertEquals("isDone", MethodRefs.propertyName(JobStatus.class.getMethod("isDone")));
        assertEquals("ready", MethodRefs.propertyName(Status.class.getMethod("isReady")));
    }

    @Test
    void aTaskStubKeepsItsClassesToString() {
        assertEquals("Tasks", TaskStubs.stub(Tasks.class).toString());
    }
}
