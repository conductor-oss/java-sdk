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

import java.time.Duration;

import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClientRequest;

import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A retry of an execution whose code threw, on a real server ({@link RetryThrow}): the retry runs the
 * code again, which redraws what it drew before it threw and fails again where it threw.
 */
@Tag("server")
class RetryThrowServerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);

    private static LiveServer.Hosted hosted;

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        hosted.conductor().host().workflows(RetryThrow.class).tasks(new RetryThrow.Tasks()).startHosting();
        hosted.awaitDefinitions(RetryThrow.class);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    @Test
    void aRetryAfterAnIfFailsAgainWhereTheCodeThrew() throws Exception {
        failsAgainAfterARetry(hosted.conductor().start(RetryThrow::switchThenThrow, "1"));
    }

    @Test
    void aRetryAfterALaneFailsAgainWhereTheCodeThrew() throws Exception {
        failsAgainAfterARetry(hosted.conductor().start(RetryThrow::asyncThenThrow, "1"));
    }

    private static void failsAgainAfterARetry(WorkflowHandle<String> run) throws Exception {
        ServerExecution first = ServerExecution.ended(hosted.client(), run.workflowId(), WAIT);
        assertEquals("FAILED", first.status());
        assertTrue(first.reason().contains("boom"), first.reason());

        hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.POST)
                .path("/workflow/" + run.workflowId() + "/retry").build());
        ServerExecution second = ServerExecution.ended(hosted.client(), run.workflowId(), WAIT);
        assertEquals("FAILED", second.status(), "after the retry");
        assertTrue(second.reason().contains("boom"), "after the retry: " + second.reason());
    }
}
