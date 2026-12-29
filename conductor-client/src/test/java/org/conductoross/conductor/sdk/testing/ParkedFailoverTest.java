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
package org.conductoross.conductor.sdk.testing;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workers;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Executions kept in memory between continuations, and handed over when the host that keeps one
 * goes quiet: the SDK's real workers and parking against the in-memory server, with the server's
 * clock skipped instead of waited out. The server offers a pinned execution's continuation to the
 * host that keeps it, and to any host once the pin timeout (5 s) has passed; a host that answers
 * after another took over is refused, and its copy in memory is never used again.
 */
class ParkedFailoverTest {

    /** Each workflow method run from its first line, by execution: 1 when every continuation came from memory. */
    static final Map<String, AtomicInteger> FROM_THE_TOP = new ConcurrentHashMap<>();
    /** Each step run, by its input: every step runs once, whatever happens to the hosts. */
    static final Map<String, AtomicInteger> STEPS = new ConcurrentHashMap<>();
    /** Steps held until the test lets them end, by their number. */
    static final Map<Integer, CountDownLatch> HELD = new ConcurrentHashMap<>();

    public static class StepTasks {
        @WorkerTask(value = "fo_step", retryCount = 0)
        public String step(@InputParam("in") String in, @InputParam("n") int n) {
            CountDownLatch held = HELD.get(n);
            if (held != null) {
                try {
                    held.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            STEPS.computeIfAbsent(in + "#" + n, k -> new AtomicInteger()).incrementAndGet();
            return in + "+" + n;
        }
    }

    public static class Steps {
        private final StepTasks tasks;

        public Steps(StepTasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "fo_steps")
        public String run(@InputParam("order") String order) {
            FROM_THE_TOP.computeIfAbsent(Conductor.workflowId(), k -> new AtomicInteger()).incrementAndGet();
            String a = tasks.step(order, 1);
            String b = tasks.step(a, 2);
            return tasks.step(b, 3);
        }
    }

    private DurableTestEnvironment env;
    private InMemoryServer server;
    private final List<AutoCloseable> hosts = new ArrayList<>();

    @BeforeEach
    void start() {
        FROM_THE_TOP.clear();
        STEPS.clear();
        HELD.clear();
        env = DurableTestEnvironment.inMemoryServer();
        server = env.server();
    }

    @AfterEach
    void stop() throws Exception {
        HELD.values().forEach(CountDownLatch::countDown);
        for (AutoCloseable host : hosts) {
            host.close();
        }
        env.close();
    }

    private static String fast(String key) {
        return key.endsWith(".pollingInterval") ? "10" : null;
    }

    private Conductor client() {
        Conductor conductor = Conductor.of(ConductorClient.builder().basePath(server.url()).build());
        hosts.add(conductor);
        return conductor;
    }

    /** A host of the workflow code only, so a fault on it leaves the tasks running. */
    private Conductor codeHost(String workerId) {
        Conductor conductor = client();
        Workers w = conductor.host().workflows(Steps.class).workerId(workerId).settings(ParkedFailoverTest::fast).startHosting();
        hosts.add(0, w);
        return conductor;
    }

    private void taskHost() {
        Workers w = client().host().tasks(new StepTasks()).workerId("tasks").settings(ParkedFailoverTest::fast).startHosting();
        hosts.add(0, w);
    }

    /** Waits until the execution is pinned to the host; says what the server holds when it is not. */
    private void awaitPinned(String id, String host) {
        try {
            await(host + " keeps the execution", () -> pinnedTo(id) != null && pinnedTo(id).startsWith("pin-" + host));
        } catch (AssertionError e) {
            throw new AssertionError(e.getMessage() + "; pinned to " + pinnedTo(id) + "\n" + server.describe(id)
                    + "\n" + server.call(() -> server.engine.events.toString()), e);
        }
    }

    private ServerEngine.Run run(String id) {
        return server.call(() -> server.engine.runs.get(id));
    }

    private String pinnedTo(String id) {
        return server.call(() -> server.engine.runs.get(id).pinnedTo);
    }

    private List<ServerEngine.Event> events(String id, String kind) {
        return server.call(() -> server.engine.events.stream()
                .filter(e -> e.workflowId().equals(id) && e.kind().equals(kind)).toList());
    }

    private static void hold(int step) {
        HELD.put(step, new CountDownLatch(1));
    }

    private static void release(int step) {
        HELD.get(step).countDown();
    }

    /** Waits, letting the server's clock skip idle time meanwhile, as a test waiting for a result does. */
    private void awaitSkipping(String what, BooleanSupplier condition) {
        server.waitingForResult(true);
        try {
            await(what, condition);
        } finally {
            server.waitingForResult(false);
        }
    }

    private void await(String what, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out waiting until " + what + "; the server's events:\n"
                        + server.call(() -> String.join("\n", server.engine.events.stream().map(Object::toString).toList()))
                        + "\nproblems: " + server.call(() -> server.engine.problems.toString()));
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    /** Waits for the result while the server's clock may skip idle time. */
    private String result(WorkflowHandle<String> handle) {
        server.waitingForResult(true);
        try {
            return handle.result(Duration.ofSeconds(30));
        } finally {
            server.waitingForResult(false);
        }
    }

    private int fetches(String id) {
        AtomicInteger n = server.fetches.get(id);
        return n == null ? 0 : n.get();
    }

    @Test
    void oneHostContinuesEveryContinuationFromMemory() {
        env.workflows(Steps.class).tasks(new StepTasks());
        TestRun<String> run = env.start(Steps::run, "o");

        assertEquals("o+1+2+3", run.result());
        String id = run.workflowId();
        assertEquals(1, FROM_THE_TOP.get(id).get(), "the code ran from the top once, then continued in memory");
        assertEquals(1, fetches(id), "only the start read the execution; nothing was fetched to replay");
        assertEquals(4, events(id, "applied").size()); // the start and one continuation per step
    }

    @Test
    void withoutParkingEveryContinuationReplays() {
        env.workflows(Steps.class).tasks(new StepTasks()).setting("conductor.workflow.all.parkTimeout", "0");
        TestRun<String> run = env.start(Steps::run, "o");

        assertEquals("o+1+2+3", run.result());
        String id = run.workflowId();
        assertEquals(4, FROM_THE_TOP.get(id).get(), "the start, then a replay per continuation");
        assertEquals(4, fetches(id));
    }

    @Test
    void aContinuationPinnedToASilentHostIsHandedOverWhenThePinTimeoutPasses() {
        taskHost();
        Conductor a = codeHost("host-a");
        hold(1);
        WorkflowHandle<String> handle = a.start(Steps::run, "o");
        String id = handle.workflowId();
        awaitPinned(id, "host-a");

        server.fault("host-a", InMemoryServer.Fault.PARTITION); // host-a goes quiet, the execution pinned to it
        codeHost("host-b");
        release(1);

        assertEquals("o+1+2+3", result(handle));
        // the continuation after the first step: offered to host-a's queue, taken by host-b on the
        // shared queue once the pin timeout passed, not before
        ServerEngine.Event offer = events(id, "offer").get(1);
        assertTrue(offer.queue().startsWith("pin-host-a"), offer.toString());
        ServerEngine.Event lease = events(id, "lease").stream()
                .filter(e -> e.messageId().equals(offer.messageId())).findFirst().orElseThrow();
        assertEquals("host-b", lease.workerId(), "the quiet host was handed nothing");
        assertEquals("fo_steps.v1.code", lease.queue());
        long handover = lease.at() - offer.at();
        assertTrue(handover >= 5000 && handover < 5000 + 200, "handed over after " + handover + " ms");
        List<ServerEngine.Event> offers = events(id, "offer");
        assertTrue(offers.get(2).queue().startsWith("pin-host-b"), "host-b keeps it now: " + offers.get(2));
        assertEquals(2, fetches(id), "the start read it, host-b replayed once, then continued from memory");
        STEPS.values().forEach(n -> assertEquals(1, n.get()));
    }

    @Test
    void aZombieHostsLateCompletionIsRefusedAndRunsNothing() {
        taskHost();
        Conductor a = codeHost("host-a");
        hold(1);
        WorkflowHandle<String> handle = a.start(Steps::run, "o");
        String id = handle.workflowId();
        awaitPinned(id, "host-a");

        // host-a takes the next continuation and stalls before its answer reaches the server
        server.fault("host-a", InMemoryServer.Fault.HOLD_CONTINUATIONS);
        release(1);
        await("host-a took the continuation", () -> events(id, "lease").stream().anyMatch(
                e -> "host-a".equals(e.workerId()) && e.queue().startsWith("pin-host-a")));
        server.fault("host-a", InMemoryServer.Fault.PARTITION); // and stalls whole: it polls nothing more
        codeHost("host-b");
        env.skip(Duration.ofSeconds(5)); // the pin timeout passes: any host may take it now
        await("host-b applied it", () -> events(id, "applied").stream().anyMatch(e -> "host-b".equals(e.workerId())));

        server.heal("host-a"); // host-a's answer arrives, late
        await("host-a's answer was refused", () -> !events(id, "refused").isEmpty());

        assertEquals("o+1+2+3", result(handle));
        assertEquals("host-a", events(id, "refused").get(0).workerId());
        assertFalse(events(id, "applied").stream().skip(1).anyMatch(e -> "host-a".equals(e.workerId())),
                "nothing host-a sent after the handover applied");
        STEPS.values().forEach(n -> assertEquals(1, n.get(), "every step ran once"));
        assertEquals(3, STEPS.size());
    }

    @Test
    void aHostThatComesBackAfterAHandoverReplaysInsteadOfUsingItsCopy() {
        taskHost();
        Conductor a = codeHost("host-a");
        hold(1);
        hold(2);
        WorkflowHandle<String> handle = a.start(Steps::run, "o");
        String id = handle.workflowId();
        awaitPinned(id, "host-a");
        codeHost("host-b");

        server.fault("host-a", InMemoryServer.Fault.PARTITION);
        release(1);
        awaitSkipping("host-b took over", () -> pinnedTo(id).startsWith("pin-host-b"));
        // and back: host-a returns while host-b goes quiet; host-a's copy is from before host-b's turn
        server.heal("host-a");
        server.fault("host-b", InMemoryServer.Fault.PARTITION);
        int fetchedBefore = fetches(id);
        release(2);

        assertEquals("o+1+2+3", result(handle));
        List<ServerEngine.Event> leases = events(id, "lease");
        assertEquals("host-a", leases.get(leases.size() - 1).workerId(), leases.toString());
        assertEquals(fetchedBefore + 1, fetches(id), "host-a replayed: it did not continue its old copy");
        STEPS.values().forEach(n -> assertEquals(1, n.get()));
        assertEquals(3, STEPS.size());
        server.heal("host-b");
    }
}
