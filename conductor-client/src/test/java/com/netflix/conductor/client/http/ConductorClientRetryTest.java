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
package com.netflix.conductor.client.http;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.ConductorClientRequest.Method;
import com.netflix.conductor.client.http.ConductorClientRequest.Retry;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.core.type.TypeReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request that says so is sent again when the server did not apply it, as many times as the
 * client has waits; any other request, and any request the server answered, is sent once.
 */
class ConductorClientRetryTest {

    private HttpServer server;
    /** The statuses the server answers with, one a request; 200 once they are used up. */
    private final List<Integer> answers = new CopyOnWriteArrayList<>();
    private final AtomicInteger requests = new AtomicInteger();
    private ConductorClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            int n = requests.getAndIncrement();
            int status = n < answers.size() ? answers.get(n) : 200;
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            if (status == 503) {
                // a busy Conductor server says when to come back
                exchange.getResponseHeaders().add("Retry-After", "1");
            }
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        client = client(1, 2, 3);
    }

    @AfterEach
    void stop() {
        client.shutdown();
        server.stop(0);
    }

    private ConductorClient client(long... waits) {
        return ConductorClient.builder()
                .basePath("http://localhost:" + server.getAddress().getPort())
                .retryWaits(waits)
                .build();
    }

    private String send(ConductorClientRequest.Builder request) {
        return client.execute(request.path("/thing").build(), new TypeReference<String>() {}).getData();
    }

    private static ConductorClientRequest.Builder request(Method method) {
        return ConductorClientRequest.builder().method(method);
    }

    @Test
    void aRequestThatIsSafeToRepeatIsSentAgainUntilTheServerAnswers() {
        answers.addAll(List.of(503, 429));
        assertEquals("ok", send(request(Method.PUT).retry(Retry.IF_NOT_APPLIED)));
        assertEquals(3, requests.get());
    }

    @Test
    void itIsSentThreeMoreTimesAtMost() {
        answers.addAll(List.of(503, 503, 503, 503, 503));
        ConductorClientException e = assertThrows(ConductorClientException.class, () -> send(request(Method.GET).retry(Retry.IF_NOT_APPLIED)));
        assertEquals(503, e.getStatus());
        assertEquals(4, requests.get());
    }

    @Test
    void anyOtherRequestIsSentOnce() {
        for (Method method : Method.values()) {
            requests.set(0);
            answers.clear();
            answers.add(503);
            assertThrows(ConductorClientException.class, () -> send(request(method)), method.name());
            assertEquals(1, requests.get(), method.name());
        }
    }

    @Test
    void theWorkflowClientRepeatsWhatIsSafeToRepeatAndNothingElse() {
        WorkflowClient workflows = new WorkflowClient(client);
        List<Runnable> repeated = List.of(() -> workflows.pauseWorkflow("w"), () -> workflows.resumeWorkflow("w"),
                () -> workflows.terminateWorkflow("w", "why"));
        for (Runnable call : repeated) {
            requests.set(0);
            answers.clear();
            answers.add(503);
            call.run();
            assertEquals(2, requests.get());
        }
        List<Runnable> once = List.of(() -> workflows.restart("w", false), () -> workflows.retryLastFailedTask("w", false),
                () -> workflows.rerunWorkflow("w", new com.netflix.conductor.common.metadata.workflow.RerunWorkflowRequest()));
        for (Runnable call : once) {
            requests.set(0);
            answers.clear();
            answers.add(503);
            assertThrows(ConductorClientException.class, call::run);
            assertEquals(1, requests.get());
        }
    }

    @Test
    void anAnswerOfTheServerIsNotAskedForAgain() {
        for (int status : List.of(400, 404, 409, 500)) {
            requests.set(0);
            answers.clear();
            answers.add(status);
            ConductorClientException e = assertThrows(ConductorClientException.class, () -> send(request(Method.GET).retry(Retry.IF_NOT_APPLIED)));
            assertEquals(status, e.getStatus());
            assertEquals(1, requests.get(), "status " + status);
            assertEquals(status < 500, ConductorClient.isRefusal(e), "status " + status);
        }
    }

    @Test
    void aClientWithNoWaitsSendsEveryRequestOnce() {
        client.shutdown();
        client = client();
        answers.add(503);
        assertThrows(ConductorClientException.class, () -> send(request(Method.GET).retry(Retry.IF_NOT_APPLIED)));
        assertEquals(1, requests.get());
    }

    @Test
    void aServerThatCannotBeReachedIsTriedAgainAndIsNotARefusal() {
        server.stop(0);
        long before = System.nanoTime();
        ConductorClientException e = assertThrows(ConductorClientException.class, () -> send(request(Method.GET).retry(Retry.IF_NOT_APPLIED)));
        assertTrue(System.nanoTime() - before >= 6_000_000L, "it waited 1 + 2 + 3 ms between its attempts");
        assertFalse(ConductorClient.isRefusal(e));
    }
}
