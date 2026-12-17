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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.ConductorClientRequest.Method;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.core.type.TypeReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request that changes state is sent again only when the server did not apply it. A server that
 * got the request and gave no answer in time can have applied it: the request is sent once. A
 * request that only reads is sent again in both cases.
 */
class ConductorClientUnknownOutcomeTest {

    private static final long READ_TIMEOUT_MILLIS = 150;

    private HttpServer server;
    private ExecutorService handlers;
    /** The statuses the server answers with, one a request; 200 once they are used up. */
    private final List<Integer> answers = new CopyOnWriteArrayList<>();
    /** How long the server works on a request after it applied it, before it answers. */
    private volatile long answerAfterMillis;
    /** The requests the server got: each of them is one it applied. */
    private final AtomicInteger applied = new AtomicInteger();
    private ConductorClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.createContext("/", exchange -> {
            int n = applied.getAndIncrement();
            int status = n < answers.size() ? answers.get(n) : 200;
            exchange.getRequestBody().readAllBytes();
            try {
                Thread.sleep(answerAfterMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            } catch (IOException e) {
                // the client gave up on this answer
            } finally {
                exchange.close();
            }
        });
        server.start();
        client = ConductorClient.builder()
                .basePath("http://localhost:" + server.getAddress().getPort())
                .readTimeout(READ_TIMEOUT_MILLIS)
                .retryWaits(1, 2, 3)
                .build();
    }

    @AfterEach
    void stop() {
        client.shutdown();
        server.stop(0);
        handlers.shutdownNow();
    }

    /** The server applies each request, and answers after the client stopped waiting. */
    private void theServerAnswersTooLate() {
        answerAfterMillis = READ_TIMEOUT_MILLIS * 4;
    }

    private void send(ConductorClientRequest.Builder request) {
        client.execute(request.path("/thing").build(), new TypeReference<Object>() {});
    }

    private static ConductorClientRequest.Builder request(Method method) {
        return ConductorClientRequest.builder().method(method);
    }

    @Test
    void pauseResumeAndTerminateAreSentOnceWhenTheServerGivesNoAnswerInTime() {
        theServerAnswersTooLate();
        WorkflowClient workflows = new WorkflowClient(client);
        List<Runnable> changes = List.of(() -> workflows.pauseWorkflow("w"), () -> workflows.resumeWorkflow("w"),
                () -> workflows.terminateWorkflow("w", "why"),
                () -> workflows.terminateWorkflowWithFailure("w", "why", true));
        for (int i = 0; i < changes.size(); i++) {
            applied.set(0);
            ConductorClientException e = assertThrows(ConductorClientException.class, changes.get(i)::run);
            assertEquals(0, e.getStatus());
            assertEquals(1, applied.get(), "request " + i + " reached the server");
        }
    }

    @Test
    void aRequestThatChangesStateIsSentOnceWhenTheServerGivesNoAnswerInTime() {
        theServerAnswersTooLate();
        for (Method method : List.of(Method.PUT, Method.POST, Method.DELETE)) {
            applied.set(0);
            assertThrows(ConductorClientException.class, () -> send(request(method).retried(true)), method.name());
            assertEquals(1, applied.get(), method.name());
        }
    }

    @Test
    void aReadIsSentAgainWhenTheServerGivesNoAnswerInTime() {
        theServerAnswersTooLate();
        WorkflowClient workflows = new WorkflowClient(client);
        List<Runnable> reads = List.of(() -> workflows.getWorkflow("w", false), () -> workflows.searchV2("q"),
                () -> workflows.search(0, 10, "", "*", "q"), () -> workflows.searchV2(0, 10, "", "*", "q"));
        for (int i = 0; i < reads.size(); i++) {
            applied.set(0);
            assertThrows(ConductorClientException.class, reads.get(i)::run);
            assertEquals(4, applied.get(), "read " + i);
        }
    }

    @Test
    void aRequestThatChangesStateIsSentOnceWhenAProxyGotNoAnswerFromTheServer() {
        for (int status : List.of(502, 504)) {
            applied.set(0);
            answers.clear();
            answers.add(status);
            ConductorClientException e =
                    assertThrows(ConductorClientException.class, () -> send(request(Method.PUT).retried(true)));
            assertEquals(status, e.getStatus());
            assertEquals(1, applied.get(), "status " + status);
        }
    }

    @Test
    void aReadIsSentAgainWhenAProxyGotNoAnswerFromTheServer() {
        for (int status : List.of(502, 504)) {
            applied.set(0);
            answers.clear();
            answers.add(status);
            send(request(Method.GET).retriedWhenUnknown(true));
            assertEquals(2, applied.get(), "status " + status);
        }
    }

    @Test
    void aRequestThatChangesStateIsSentAgainWhenTheServerSaysItDidNotApplyIt() {
        for (int status : List.of(408, 425, 429, 503)) {
            applied.set(0);
            answers.clear();
            answers.add(status);
            send(request(Method.PUT).retried(true));
            assertEquals(2, applied.get(), "status " + status);
        }
    }

    @Test
    void aRequestThatChangesStateIsSentAgainWhenTheConnectionIsNotMade() {
        server.stop(0);
        client.shutdown();
        client = ConductorClient.builder()
                .basePath("http://localhost:" + server.getAddress().getPort())
                .retryWaits(40, 40, 40)
                .build();
        long before = System.nanoTime();
        ConductorClientException e =
                assertThrows(ConductorClientException.class, () -> send(request(Method.PUT).retried(true)));
        assertEquals(0, e.getStatus());
        assertTrue(System.nanoTime() - before >= 120_000_000L, "it waited 3 times 40 ms between its 4 attempts");
    }
}
