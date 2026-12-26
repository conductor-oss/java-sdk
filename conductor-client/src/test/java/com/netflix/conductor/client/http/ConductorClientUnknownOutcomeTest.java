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
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.SocketFactory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.ConductorClientRequest.Method;
import com.netflix.conductor.client.http.ConductorClientRequest.Retry;

import com.sun.net.httpserver.HttpServer;
import okhttp3.Request;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import tools.jackson.core.type.TypeReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request that changes state is sent again only when the server did not apply it. A server that
 * got the request and gave no answer in time can have applied it: the request is sent once. A
 * request that only reads is sent again in both cases.
 */
class ConductorClientUnknownOutcomeTest {

    /** Long, so that an answer the server gives at once is in time also on a slow machine. */
    private static final long PATIENT_READ_TIMEOUT_MILLIS = 5_000;
    /** Short, for the answers that must come too late. */
    private static final long READ_TIMEOUT_MILLIS = 300;

    private HttpServer server;
    private ExecutorService handlers;
    /** The statuses the server answers with, one a request; 200 once they are used up. */
    private final List<Integer> answers = new CopyOnWriteArrayList<>();
    /** How long the server works on a request after it applied it, before it answers. */
    private volatile long answerAfterMillis;
    /** Whether a 503 has a Retry-After header, as that of a busy Conductor server has. */
    private volatile boolean a503SaysWhenToComeBack = true;
    /** The requests the server got: each of them is one it applied. */
    private final AtomicInteger applied = new AtomicInteger();
    /** One permit for each request the server got. */
    private final Semaphore arrived = new Semaphore(0);
    private ConductorClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.createContext("/", exchange -> {
            int n = applied.getAndIncrement();
            arrived.release();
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
                if (status == 503 && a503SaysWhenToComeBack) {
                    exchange.getResponseHeaders().add("Retry-After", "1");
                }
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            } catch (IOException e) {
                // the client gave up on this answer
            } finally {
                exchange.close();
            }
        });
        server.start();
        client = clientThatWaits(PATIENT_READ_TIMEOUT_MILLIS);
        // the first request to a new server is slow: it is not one of those a test counts
        send(request(Method.GET));
        noRequestsYet();
    }

    private ConductorClient clientThatWaits(long readTimeoutMillis) {
        return ConductorClient.builder()
                .basePath("http://localhost:" + server.getAddress().getPort())
                .readTimeout(readTimeoutMillis)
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
        client.shutdown();
        client = clientThatWaits(READ_TIMEOUT_MILLIS);
    }

    /** A request that the client gave up on can reach the server a moment later: waits for it. */
    private void assertApplied(int requests, String what) {
        try {
            arrived.tryAcquire(requests, 5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertEquals(requests, applied.get(), what);
    }

    /** Starts the count of the requests the server got again. */
    private void noRequestsYet() {
        applied.set(0);
        arrived.drainPermits();
    }

    private void send(ConductorClientRequest.Builder request) {
        client.execute(request.path("/thing").build(), new TypeReference<Object>() {});
    }

    private static ConductorClientRequest.Builder request(Method method) {
        return ConductorClientRequest.builder().method(method);
    }

    /** Also a pause: one that arrives late pauses again an execution that another caller resumed in between. */
    @Test
    void pauseResumeAndTerminateAreSentOnceWhenTheServerGivesNoAnswerInTime() {
        theServerAnswersTooLate();
        WorkflowClient workflows = new WorkflowClient(client);
        List<Runnable> changes = List.of(() -> workflows.pauseWorkflow("w"), () -> workflows.resumeWorkflow("w"),
                () -> workflows.terminateWorkflow("w", "why"),
                () -> workflows.terminateWorkflowWithFailure("w", "why", true));
        for (int i = 0; i < changes.size(); i++) {
            noRequestsYet();
            ConductorClientException e = assertThrows(ConductorClientException.class, changes.get(i)::run);
            assertEquals(0, e.getStatus());
            assertEquals(1, applied.get(), "request " + i + " reached the server");
        }
    }

    @Test
    void aRequestThatChangesStateIsSentOnceWhenTheServerGivesNoAnswerInTime() {
        theServerAnswersTooLate();
        for (Method method : List.of(Method.PUT, Method.POST, Method.DELETE)) {
            noRequestsYet();
            assertThrows(ConductorClientException.class, () -> send(request(method).retry(Retry.IF_NOT_APPLIED)), method.name());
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
            noRequestsYet();
            assertThrows(ConductorClientException.class, reads.get(i)::run);
            assertApplied(4, "read " + i);
        }
    }

    @Test
    void aRequestThatChangesStateIsSentOnceWhenAProxyGotNoAnswerFromTheServer() {
        for (int status : List.of(502, 504)) {
            noRequestsYet();
            answers.clear();
            answers.add(status);
            ConductorClientException e =
                    assertThrows(ConductorClientException.class, () -> send(request(Method.PUT).retry(Retry.IF_NOT_APPLIED)));
            assertEquals(status, e.getStatus());
            assertEquals(1, applied.get(), "status " + status);
        }
    }

    @Test
    void aReadIsSentAgainWhenAProxyGotNoAnswerFromTheServer() {
        for (int status : List.of(502, 504)) {
            noRequestsYet();
            answers.clear();
            answers.add(status);
            send(request(Method.GET).retry(Retry.ALSO_IF_UNKNOWN));
            assertEquals(2, applied.get(), "status " + status);
        }
    }

    @Test
    void aRequestThatChangesStateIsSentAgainWhenTheServerSaysItDidNotApplyIt() {
        for (int status : List.of(408, 425, 429, 503)) {
            noRequestsYet();
            answers.clear();
            answers.add(status);
            send(request(Method.PUT).retry(Retry.IF_NOT_APPLIED));
            assertEquals(2, applied.get(), "status " + status);
        }
    }

    /** A proxy answers 503 when the server behind it broke the connection: the server might have applied the request. */
    @Test
    void a503ThatDoesNotSayWhenToComeBackIsNotProofThatTheServerDidNothing() {
        a503SaysWhenToComeBack = false;
        answers.add(503);
        ConductorClientException e =
                assertThrows(ConductorClientException.class, () -> send(request(Method.PUT).retry(Retry.IF_NOT_APPLIED)));
        assertEquals(503, e.getStatus());
        assertEquals(1, applied.get());

        noRequestsYet();
        answers.clear();
        answers.add(503);
        send(request(Method.GET).retry(Retry.ALSO_IF_UNKNOWN));
        assertEquals(2, applied.get());
    }

    /** The mark that the connection was made is read from the call's own request: an interceptor that makes a new request does not lose it. */
    @Test
    void aRequestThatAnInterceptorReplacedIsStillSentOnce() {
        theServerAnswersTooLate();
        client.shutdown();
        client = ConductorClient.builder()
                .basePath("http://localhost:" + server.getAddress().getPort())
                .readTimeout(READ_TIMEOUT_MILLIS)
                .retryWaits(1, 2, 3)
                .configureOkHttp(b -> b.addInterceptor(chain -> chain.proceed(new Request.Builder()
                        .url(chain.request().url())
                        .method(chain.request().method(), chain.request().body())
                        .headers(chain.request().headers())
                        .build())))
                .build();
        assertThrows(ConductorClientException.class, () -> send(request(Method.PUT).retry(Retry.IF_NOT_APPLIED)));
        assertEquals(1, applied.get());
    }

    /** The name of the server does not resolve: no connection is made, so the server did not get the request. */
    @Test
    void aRequestThatChangesStateIsSentAgainWhenTheServerIsNotFound() {
        AtomicInteger lookups = new AtomicInteger();
        client.shutdown();
        client = ConductorClient.builder()
                .basePath("http://no-such-server.invalid:8080")
                .retryWaits(1, 2, 3)
                .configureOkHttp(b -> b.dns(hostname -> {
                    lookups.incrementAndGet();
                    throw new UnknownHostException(hostname);
                }))
                .build();
        ConductorClientException e =
                assertThrows(ConductorClientException.class, () -> send(request(Method.PUT).retry(Retry.IF_NOT_APPLIED)));
        assertEquals(0, e.getStatus());
        assertEquals(4, lookups.get());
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
                assertThrows(ConductorClientException.class, () -> send(request(Method.PUT).retry(Retry.IF_NOT_APPLIED)));
        assertEquals(0, e.getStatus());
        assertTrue(System.nanoTime() - before >= 120_000_000L, "it waited 3 times 40 ms between its 4 attempts");
    }

    /**
     * The failure says "Failed to connect", and the server applied the request: the request went
     * out on a pooled connection, the server got it and the connection broke, and the attempt that
     * OkHttp then makes on its own found no server. The error is that of the last attempt. The
     * request is sent once, because it was written, whatever the error says.
     */
    @Test
    void aRequestThatChangesStateIsSentOnceWhenItWasWrittenAndTheFailureSaysFailedToConnect() throws IOException {
        AtomicBoolean refuseTheNextConnection = new AtomicBoolean();
        try (MockWebServer killed = new MockWebServer()) {
            killed.enqueue(new MockResponse().setBody("{}")); // puts the connection in the pool
            killed.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            killed.enqueue(new MockResponse().setBody("{}")); // served only if the request is sent again
            killed.start(InetAddress.getByName("127.0.0.1"), 0);
            ConductorClient pooled = ConductorClient.builder()
                    .basePath("http://127.0.0.1:" + killed.getPort())
                    .retryWaits(1, 2, 3)
                    .configureOkHttp(b -> b.socketFactory(new RefusingOnce(refuseTheNextConnection)))
                    .build();
            try {
                pooled.execute(request(Method.GET).path("/thing").build(), new TypeReference<Object>() {});
                refuseTheNextConnection.set(true);

                ConductorClientException e = assertThrows(ConductorClientException.class,
                        () -> pooled.execute(request(Method.PUT).retry(Retry.IF_NOT_APPLIED).path("/thing").build(),
                                new TypeReference<Object>() {}));

                assertInstanceOf(ConnectException.class, e.getCause(), "the failure of the last attempt: " + e);
                assertFalse(refuseTheNextConnection.get(), "OkHttp made a second attempt, which found no server");
                assertEquals(2, killed.getRequestCount(), "the request that pooled the connection, and one PUT");
            } finally {
                pooled.shutdown();
            }
        }
    }

    /** Makes sockets as usual, but the one made while the flag is set cannot connect: no server is there. */
    private static final class RefusingOnce extends SocketFactory {
        private final AtomicBoolean refuse;

        RefusingOnce(AtomicBoolean refuse) {
            this.refuse = refuse;
        }

        @Override
        public Socket createSocket() {
            if (!refuse.compareAndSet(true, false)) {
                return new Socket();
            }
            return new Socket() {
                @Override
                public void connect(SocketAddress endpoint, int timeout) throws IOException {
                    throw new ConnectException("Connection refused");
                }
            };
        }

        @Override
        public Socket createSocket(String host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) {
            throw new UnsupportedOperationException();
        }
    }
}
