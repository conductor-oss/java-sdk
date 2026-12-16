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

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClientRequest;
import com.netflix.conductor.client.http.ConductorClientRequest.Method;
import com.netflix.conductor.client.http.ConductorClientResponse;

import io.orkes.conductor.client.ApiClient;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import tools.jackson.core.type.TypeReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the PLG (JWT pre-auth + regional routing) exchange: the first mint
 * goes to {@code POST /oauth2/token} as a form-encoded {@code client_credentials}
 * request with no auth header, and once the response carries a non-blank
 * {@code endpoint}, every later request carries {@code Authorization: Bearer <jwt>}
 * (never {@code X-Authorization}) and is routed to the host from that endpoint
 * rather than the original base path.
 */
public class PlgExchangeTest {

    private static final TypeReference<String> STRING_TYPE = new TypeReference<>() {
    };

    private MockWebServer controlPlane;
    private MockWebServer regionalEndpoint;

    @AfterEach
    public void tearDown() throws IOException {
        if (controlPlane != null) {
            controlPlane.shutdown();
        }
        if (regionalEndpoint != null) {
            regionalEndpoint.shutdown();
        }
    }

    private static class PlgDispatcher extends Dispatcher {
        final RecordedRequest[] oauth2Request = new RecordedRequest[1];
        final String endpointUrl;

        PlgDispatcher(String endpointUrl) {
            this.endpointUrl = endpointUrl;
        }

        @NotNull
        @Override
        public MockResponse dispatch(@NotNull RecordedRequest request) {
            String path = request.getPath() == null ? "" : request.getPath();
            if (path.endsWith("/oauth2/token") && "POST".equals(request.getMethod())) {
                oauth2Request[0] = request;
                return new MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("{\"access_token\":\"plg-jwt-1\",\"token_type\":\"Bearer\","
                                + "\"expires_in\":600,\"endpoint\":\"" + endpointUrl + "\"}");
            }
            return new MockResponse().setResponseCode(500).setBody("unexpected request to control plane: " + path);
        }
    }

    private static class RegionalDispatcher extends Dispatcher {
        final RecordedRequest[] businessRequest = new RecordedRequest[1];

        @NotNull
        @Override
        public MockResponse dispatch(@NotNull RecordedRequest request) {
            businessRequest[0] = request;
            return new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain")
                    .setBody("ok");
        }
    }

    @Test
    public void mintsViaOauth2AndRoutesToRegionalEndpoint() throws IOException {
        regionalEndpoint = new MockWebServer();
        RegionalDispatcher regionalDispatcher = new RegionalDispatcher();
        regionalEndpoint.setDispatcher(regionalDispatcher);
        regionalEndpoint.start();
        String endpointUrl = regionalEndpoint.url("/").toString();
        // Strip the trailing slash the way a real base path would be configured.
        String endpointBase = endpointUrl.substring(0, endpointUrl.length() - 1);

        controlPlane = new MockWebServer();
        PlgDispatcher controlDispatcher = new PlgDispatcher(endpointBase);
        controlPlane.setDispatcher(controlDispatcher);
        controlPlane.start();

        ApiClient client = ApiClient.builder()
                .basePath(controlPlane.url("/api").toString())
                .credentials("test-key-id", "test-key-secret")
                .build();

        // --- Assert the /oauth2/token exchange itself ---
        RecordedRequest oauth2Request = controlDispatcher.oauth2Request[0];
        assertTrue(oauth2Request != null, "ApiClient init must mint via POST /oauth2/token");
        assertEquals("application/x-www-form-urlencoded", oauth2Request.getHeader("Content-Type"));
        assertNull(oauth2Request.getHeader("Authorization"), "the mint request must carry no auth header");
        assertNull(oauth2Request.getHeader("X-Authorization"), "the mint request must carry no auth header");

        String body = oauth2Request.getBody().readUtf8();
        assertTrue(body.startsWith("grant_type=client_credentials&"),
                "body must be form-encoded client_credentials: " + body);
        assertTrue(body.contains("client_id=" + urlEncode("test-key-id")),
                "body must url-encode client_id: " + body);
        assertTrue(body.contains("client_secret=" + urlEncode("test-key-secret")),
                "body must url-encode client_secret: " + body);

        // --- Assert a later business call is routed to the regional endpoint, Bearer-authed ---
        ConductorClientResponse<String> response = client.execute(
                ConductorClientRequest.builder()
                        .method(Method.GET)
                        .path("/ping")
                        .build(),
                STRING_TYPE);

        assertEquals(200, response.getStatusCode());
        assertEquals("ok", response.getData());

        RecordedRequest businessRequest = regionalDispatcher.businessRequest[0];
        assertTrue(businessRequest != null,
                "the business request must have been sent to the regional endpoint host");
        assertEquals("Bearer plg-jwt-1", businessRequest.getHeader("Authorization"));
        assertNull(businessRequest.getHeader("X-Authorization"),
                "PLG mode must not send the legacy X-Authorization header");
    }

    private static String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
