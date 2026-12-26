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

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.ConductorClient;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A server gets what a handle sends and gives no answer in time: it can have applied it, so a
 * signal, an update and the completion of a task are sent once.
 */
class WorkflowHandleUnknownOutcomeTest {

    /** Long enough for an answer the server gives at once, also on a slow machine. */
    private static final long READ_TIMEOUT_MILLIS = 500;

    public static class Approval {
        @Signal("approve")
        public void approve(String by) {}

        @Update("rename")
        public String rename(String name) {
            return name;
        }

        @Workflow(name = "unknown_outcome_test", version = 1)
        public String run(String input) {
            return input;
        }
    }

    private MockWebServer server;
    private WorkflowHandle<String> handle;

    @BeforeEach
    void start() throws Exception {
        server = new MockWebServer();
        server.start();
        handle = Conductor.of(ConductorClient.builder().basePath(server.url("/api").toString())
                        .readTimeout(READ_TIMEOUT_MILLIS).retryWaits(1, 1, 1).build())
                .attach(Approval::run, "wf-1");
    }

    @AfterEach
    void stop() throws Exception {
        server.shutdown();
    }

    /** The server takes the request, and answers after the client stopped waiting. */
    private void answeredTooLate() {
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/plain").setBody("ok")
                .setHeadersDelay(READ_TIMEOUT_MILLIS * 4, TimeUnit.MILLISECONDS));
    }

    /** Safe to repeat: the message carries an id, and the workflow applies each id once. */
    @Test
    void aSignalIsSentAgainAsTheSameMessage() throws Exception {
        for (int i = 0; i < 4; i++) {
            answeredTooLate();
        }
        ConductorClientException e = assertThrows(ConductorClientException.class, () -> handle.signal(Approval::approve, "ann"));
        assertEquals(0, e.getStatus());
        assertEquals(4, server.getRequestCount());
        String first = server.takeRequest().getBody().readUtf8();
        assertTrue(first.contains("\"id\""), first);
        for (int i = 1; i < 4; i++) {
            assertEquals(first, server.takeRequest().getBody().readUtf8());
        }
    }

    @Test
    void anUpdateIsSentAgain() {
        for (int i = 0; i < 4; i++) {
            answeredTooLate();
        }
        assertThrows(ConductorClientException.class, () -> handle.update(Approval::rename, "x"));
        assertEquals(4, server.getRequestCount());
    }

    /** Not safe to repeat: the server completes the task of this name that is pending at that time. */
    @Test
    void theCompletionOfATaskIsSentOnce() throws Exception {
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                .setBody("{\"workflowId\":\"wf-1\",\"status\":\"RUNNING\",\"tasks\":[{\"taskType\":\"HUMAN\","
                        + "\"referenceTaskName\":\"review\",\"status\":\"IN_PROGRESS\"}]}"));
        for (int i = 0; i < 4; i++) {
            answeredTooLate();
        }
        assertThrows(ConductorClientException.class, () -> handle.completeTask("review", "yes", Duration.ofSeconds(5)));

        assertEquals(2, server.getRequestCount());
        assertEquals("GET", server.takeRequest().getMethod());
        assertEquals("/api/tasks/wf-1/review/COMPLETED", server.takeRequest().getPath());
    }
}
