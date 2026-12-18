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
import java.util.Map;

import org.conductoross.conductor.sdk.internal.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.ConductorClient;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A server answers 503 while it works on the same execution: what a handle sends is sent again. */
class WorkflowHandleBusyServerTest {

    public static class Approval {
        @Signal("approve")
        public void approve(String by) {}

        @Update("rename")
        public String rename(String name) {
            return name;
        }

        @Workflow(name = "busy_server_test", version = 1)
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
        handle = Conductor.of(ConductorClient.builder().basePath(server.url("/api").toString()).retryWaits(1, 1, 1).build())
                .attach(Approval::run, "wf-1");
    }

    @AfterEach
    void stop() throws Exception {
        server.shutdown();
    }

    private void busy() {
        server.enqueue(new MockResponse().setResponseCode(503).setHeader("Content-Type", "text/plain")
                .setHeader("Retry-After", "1").setBody("Workflow wf-1 is busy; retry the message"));
    }

    private void accepted() {
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/plain").setBody("ok"));
    }

    private void execution(String fields) {
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                .setBody("{\"workflowId\":\"wf-1\",\"status\":\"RUNNING\"," + fields + "}"));
    }

    private Map<?, ?> sent(String path) throws Exception {
        RecordedRequest request = server.takeRequest();
        assertEquals("POST", request.getMethod());
        assertEquals(path, request.getPath());
        return Json.MAPPER.readValue(request.getBody().readUtf8(), Map.class);
    }

    @Test
    void aSignalIsSentAgainAsTheSameMessage() throws Exception {
        busy();
        busy();
        accepted();
        handle.signal(Approval::approve, "ann");

        assertEquals(3, server.getRequestCount());
        Map<?, ?> first = sent("/api/workflow/wf-1/messages");
        assertNotNull(first.get("id")); // the handler lane applies each id once
        assertEquals(first, sent("/api/workflow/wf-1/messages"));
        assertEquals(first, sent("/api/workflow/wf-1/messages"));
    }

    @Test
    void anUpdateTheServerDidNotTakeFailsAfterTheLastAttempt() {
        for (int i = 0; i < 4; i++) {
            busy();
        }
        ConductorClientException e = assertThrows(ConductorClientException.class, () -> handle.update(Approval::rename, "x"));
        assertEquals(503, e.getStatus());
        assertEquals(4, server.getRequestCount());
    }

    @Test
    void aMessageTheServerRefusesIsSentOnce() {
        server.enqueue(new MockResponse().setResponseCode(409).setHeader("Content-Type", "text/plain")
                .setBody("Workflow wf-1 is not in RUNNING state"));
        assertThrows(ConductorClientException.class, () -> handle.signal(Approval::approve, "ann"));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void theCompletionOfATaskIsSentAgain() throws Exception {
        execution("\"tasks\":[{\"taskType\":\"HUMAN\",\"referenceTaskName\":\"review\",\"status\":\"IN_PROGRESS\"}]");
        busy();
        accepted();
        handle.completeTask("review", "yes", Duration.ofSeconds(5));

        assertEquals(3, server.getRequestCount());
        assertEquals("GET", server.takeRequest().getMethod());
        assertEquals(Map.of("result", "yes"), sent("/api/tasks/wf-1/review/COMPLETED"));
        assertEquals(Map.of("result", "yes"), sent("/api/tasks/wf-1/review/COMPLETED"));
    }
}
