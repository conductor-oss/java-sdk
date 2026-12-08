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
package startapi;

import java.io.IOException;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.InputParam;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A start whose answer is lost is not sent again, with an idempotency key or without: the server
 * may have created the execution, and Conductor's start ignores the key, so a second start would
 * create a second execution.
 */
class StartNotRepeatedTest {

    public static class Greet {
        @Workflow(name = "snr_greet")
        public String greet(@InputParam("name") String name) {
            return name;
        }
    }

    private MockWebServer server;
    private ConductorClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"message\":\"unavailable\"}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("second-execution"));
        server.start();
        client = new ConductorClient(server.url("/api").toString());
    }

    @AfterEach
    void tearDown() throws IOException {
        client.shutdown();
        server.shutdown();
    }

    @Test
    void aKeyedStartIsSentOnce() throws Exception {
        Conductor conductor = Conductor.of(client);
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> conductor.newExecution(Greet::greet).idempotencyKey("order-1").start("ana"));
        assertEquals(1, server.getRequestCount(), String.valueOf(e));
        // the key goes to the server, for a server that starts by key
        String body = server.takeRequest().getBody().readUtf8();
        assertEquals(true, body.contains("\"idempotencyKey\":\"order-1\""), body);
    }

    @Test
    void anUnkeyedStartIsSentOnce() {
        Conductor conductor = Conductor.of(client);
        RuntimeException e = assertThrows(RuntimeException.class, () -> conductor.start(Greet::greet, "ana"));
        assertEquals(1, server.getRequestCount(), String.valueOf(e));
    }
}
