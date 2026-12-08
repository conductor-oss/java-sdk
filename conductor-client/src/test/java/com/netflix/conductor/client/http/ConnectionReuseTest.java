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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Many threads polling through one client, as a worker host does with a thread per task type and
 * per hosted workflow, keep their connections between polls instead of opening new ones.
 */
class ConnectionReuseTest {

    private static final int POLLERS = 40;

    private MockWebServer server;
    private final CountDownLatch allIn = new CountDownLatch(POLLERS);

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                allIn.countDown();
                allIn.await(10, TimeUnit.SECONDS); // every poller holds a connection at once
                return new MockResponse().setResponseCode(204);
            }
        });
        server.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void pollersKeepTheirConnectionsBetweenPolls() throws Exception {
        ConductorClient client = new ConductorClient(server.url("/api").toString());
        ExecutorService pool = Executors.newFixedThreadPool(POLLERS);
        try {
            for (int round = 0; round < 3; round++) {
                List<Future<?>> polls = new ArrayList<>();
                CountDownLatch go = new CountDownLatch(1);
                for (int i = 0; i < POLLERS; i++) {
                    polls.add(pool.submit(() -> {
                        go.await();
                        return client.execute(ConductorClientRequest.builder()
                                .method(ConductorClientRequest.Method.GET).path("/tasks/poll/x").build());
                    }));
                }
                go.countDown();
                for (Future<?> f : polls) {
                    f.get(20, TimeUnit.SECONDS);
                }
                if (round == 0) {
                    Thread.sleep(200); // the pool evicts idle connections over its limit right away
                    assertEquals(POLLERS, client.okHttpClient.connectionPool().idleConnectionCount(),
                            "the connections of the first round are kept for the next");
                }
            }
            // the later rounds reused the first round's connections: none was opened after it
            assertEquals(POLLERS, client.okHttpClient.connectionPool().connectionCount());
            assertEquals(3 * POLLERS, server.getRequestCount());
        } finally {
            pool.shutdownNow();
            client.shutdown();
        }
    }
}
