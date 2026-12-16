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

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClient;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the non-PLG fallback: when {@code POST /oauth2/token} is unsupported
 * (404, or 200 without an {@code endpoint}), the client mints via the legacy
 * {@code POST /token} (JSON body) and sends {@code X-Authorization} on later
 * requests, against the original base URL, unchanged.
 */
public class LegacyFallbackTest {

    private static final TypeReference<String> STRING_TYPE = new TypeReference<>() {
    };

    private MockWebServer server;

    @AfterEach
    public void tearDown() throws IOException {
        if (server != null) {
            server.shutdown();
        }
    }

    private static class LegacyDispatcher extends Dispatcher {
        final RecordedRequest[] oauth2Request = new RecordedRequest[1];
        final RecordedRequest[] tokenRequest = new RecordedRequest[1];
        final RecordedRequest[] businessRequest = new RecordedRequest[1];
        final String oauth2Body;

        LegacyDispatcher(String oauth2Body) {
            this.oauth2Body = oauth2Body;
        }

        @NotNull
        @Override
        public MockResponse dispatch(@NotNull RecordedRequest request) {
            String path = request.getPath() == null ? "" : request.getPath();
            if (path.endsWith("/oauth2/token") && "POST".equals(request.getMethod())) {
                oauth2Request[0] = request;
                return new MockResponse()
                        .setResponseCode(oauth2Body == null ? 404 : 200)
                        .setHeader("Content-Type", "application/json")
                        .setBody(oauth2Body == null ? "not found" : oauth2Body);
            }
            if (path.endsWith("/token") && "POST".equals(request.getMethod())) {
                tokenRequest[0] = request;
                return new MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("{\"token\":\"legacy-tok\"}");
            }
            businessRequest[0] = request;
            return new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain")
                    .setBody("ok");
        }
    }

    private ApiClient buildClient(LegacyDispatcher dispatcher) throws IOException {
        server = new MockWebServer();
        server.setDispatcher(dispatcher);
        server.start();
        return ApiClient.builder()
                .basePath(server.url("/api").toString())
                .credentials("test-key-id", "test-key-secret")
                .build();
    }

    @Test
    public void oauth2NotFoundFallsBackToLegacyTokenMint() throws IOException {
        LegacyDispatcher dispatcher = new LegacyDispatcher(null);
        buildClient(dispatcher);

        RecordedRequest oauth2Request = dispatcher.oauth2Request[0];
        assertTrue(oauth2Request != null, "the client must try POST /oauth2/token first");

        RecordedRequest tokenRequest = dispatcher.tokenRequest[0];
        assertTrue(tokenRequest != null, "a 404 from /oauth2/token must fall back to POST /token");
        assertEquals("POST", tokenRequest.getMethod());
        assertTrue(tokenRequest.getPath() != null && tokenRequest.getPath().endsWith("/token"));

        String body = tokenRequest.getBody().readUtf8();
        assertTrue(body.contains("\"keyId\":\"test-key-id\""), "body must carry keyId: " + body);
        assertTrue(body.contains("\"keySecret\":\"test-key-secret\""), "body must carry keySecret: " + body);
    }

    @Test
    public void laterCallCarriesXAuthorizationOnly() throws IOException {
        LegacyDispatcher dispatcher = new LegacyDispatcher(null);
        ApiClient client = buildClient(dispatcher);

        ConductorClientResponse<String> response = client.execute(
                ConductorClientRequest.builder()
                        .method(Method.GET)
                        .path("/ping")
                        .build(),
                STRING_TYPE);

        assertEquals(200, response.getStatusCode());
        assertEquals("ok", response.getData());

        RecordedRequest businessRequest = dispatcher.businessRequest[0];
        assertTrue(businessRequest != null, "the business request must have reached the mock server");
        assertEquals("legacy-tok", businessRequest.getHeader("X-Authorization"));
        assertNull(businessRequest.getHeader("Authorization"),
                "legacy mode must not send the PLG Authorization header");
    }

    @Test
    public void baseUrlUnchangedAndAuthReportsLegacyMode() throws IOException {
        LegacyDispatcher dispatcher = new LegacyDispatcher(null);
        server = new MockWebServer();
        server.setDispatcher(dispatcher);
        server.start();

        OrkesAuthentication auth = new OrkesAuthentication("test-key-id", "test-key-secret");
        ConductorClient client = ConductorClient.builder()
                .basePath(server.url("/api").toString())
                .addHeaderSupplier(auth)
                .configureOkHttp(b -> b.addInterceptor(new TokenRefreshInterceptor(auth)))
                .build();

        client.execute(
                ConductorClientRequest.builder()
                        .method(Method.GET)
                        .path("/ping")
                        .build(),
                STRING_TYPE);

        RecordedRequest businessRequest = dispatcher.businessRequest[0];
        assertTrue(businessRequest != null, "the business request must have reached the mock server");
        assertEquals(server.getPort(), businessRequest.getRequestUrl().port(),
                "no reroute must happen; the request must stay on the original mock server");

        assertFalse(auth.isPlgMode(), "legacy mode must report isPlgMode() == false");
        assertEquals("X-Authorization", auth.getAuthHeaderName());
    }

    @Test
    public void oauth2OkWithoutEndpointAlsoFallsBackToLegacy() throws IOException {
        LegacyDispatcher dispatcher = new LegacyDispatcher("{\"access_token\":\"ignored\",\"token_type\":\"Bearer\",\"expires_in\":600}");
        server = new MockWebServer();
        server.setDispatcher(dispatcher);
        server.start();

        OrkesAuthentication auth = new OrkesAuthentication("test-key-id", "test-key-secret");
        ConductorClient client = ConductorClient.builder()
                .basePath(server.url("/api").toString())
                .addHeaderSupplier(auth)
                .configureOkHttp(b -> b.addInterceptor(new TokenRefreshInterceptor(auth)))
                .build();

        RecordedRequest tokenRequest = dispatcher.tokenRequest[0];
        assertTrue(tokenRequest != null,
                "a 200 from /oauth2/token without an endpoint must also fall back to POST /token");

        client.execute(
                ConductorClientRequest.builder()
                        .method(Method.GET)
                        .path("/ping")
                        .build(),
                STRING_TYPE);

        RecordedRequest businessRequest = dispatcher.businessRequest[0];
        assertEquals("legacy-tok", businessRequest.getHeader("X-Authorization"));
        assertNull(businessRequest.getHeader("Authorization"));

        assertFalse(auth.isPlgMode());
    }
}
