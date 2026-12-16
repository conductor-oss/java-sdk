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
package io.orkes.conductor.client.http;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.orkes.conductor.client.ApiClient;

import okhttp3.Call;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Covers the stale-token 401 replay after a PLG (JWT) exchange: see
 * {@code .cc/design.md} ("Stale-token 401 replay") and {@link TokenRefreshInterceptor}.
 */
class StaleTokenRetryTest {

    private MockWebServer server;

    @BeforeEach
    void startServer() throws Exception {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void stopServer() throws Exception {
        server.shutdown();
    }

    private ApiClient buildPlgClient() {
        return ApiClient.builder()
                .basePath(server.url("/").toString())
                .credentials("key-id", "key-secret")
                .connectTimeout(5000)
                .readTimeout(5000)
                .build();
    }

    private static void enqueueOAuthMint(MockWebServer server, String accessToken) {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"access_token\":\"" + accessToken + "\",\"token_type\":\"Bearer\","
                        + "\"expires_in\":600,\"endpoint\":\"" + server.url("/") + "\"}"));
    }

    private static RecordedRequest takeRequired(MockWebServer server, String label) throws InterruptedException {
        RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
        if (request == null) {
            throw new AssertionError("timed out waiting for request: " + label);
        }
        return request;
    }

    @Test
    void refreshesAndReplaysExactlyOnceOnExpiredToken() throws Exception {
        enqueueOAuthMint(server, "jwt-1"); // initial PLG exchange during client construction
        server.enqueue(new MockResponse()
                .setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"error\":\"EXPIRED_TOKEN\"}"));
        enqueueOAuthMint(server, "jwt-2"); // refresh mint triggered by the interceptor
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{}"));

        ApiClient apiClient = buildPlgClient();
        try {
            Call call = apiClient.buildCall("/api/foo", "GET", List.of(), List.of(), null, Map.of());
            try (Response response = call.execute()) {
                assertEquals(200, response.code(), "the replayed request must succeed");
            }

            RecordedRequest initialMint = takeRequired(server, "initial oauth2 mint");
            assertEquals("POST", initialMint.getMethod());

            RecordedRequest firstAttempt = takeRequired(server, "first attempt with the stale token");
            assertEquals("GET", firstAttempt.getMethod());
            assertEquals("Bearer jwt-1", firstAttempt.getHeader("Authorization"));

            RecordedRequest refreshMint = takeRequired(server, "refresh mint after the 401");
            assertEquals("POST", refreshMint.getMethod());

            RecordedRequest replay = takeRequired(server, "replay with the fresh token");
            assertEquals("GET", replay.getMethod());
            assertEquals("Bearer jwt-2", replay.getHeader("Authorization"));
            assertNull(replay.getHeader("X-Authorization"),
                    "PLG mode must use Authorization, not the legacy X-Authorization header");

            RecordedRequest extra = server.takeRequest(500, TimeUnit.MILLISECONDS);
            assertNull(extra, "exactly one replay: no further request should follow");
        } finally {
            apiClient.shutdown();
        }
    }

    @Test
    void unrelatedFailureIsPassedThroughWithoutReplay() throws Exception {
        enqueueOAuthMint(server, "jwt-1"); // initial PLG exchange during client construction
        server.enqueue(new MockResponse()
                .setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"error\":\"SOME_OTHER_ERROR\"}"));

        ApiClient apiClient = buildPlgClient();
        try {
            Call call = apiClient.buildCall("/api/bar", "GET", List.of(), List.of(), null, Map.of());
            try (Response response = call.execute()) {
                assertEquals(401, response.code(), "an unrelated 401 must pass straight through");
            }

            RecordedRequest initialMint = takeRequired(server, "initial oauth2 mint");
            assertEquals("POST", initialMint.getMethod());

            RecordedRequest onlyAttempt = takeRequired(server, "the single, unreplayed attempt");
            assertEquals("GET", onlyAttempt.getMethod());
            assertEquals("Bearer jwt-1", onlyAttempt.getHeader("Authorization"));

            RecordedRequest extra = server.takeRequest(500, TimeUnit.MILLISECONDS);
            assertNull(extra, "no refresh mint and no replay for a non-token 401");
        } finally {
            apiClient.shutdown();
        }
    }
}
