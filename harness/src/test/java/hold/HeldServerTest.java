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
package hold;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClient;

import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A bad deploy and its rollback, against a real server: three builds of {@link Held} in turn, each
 * a host of its own. The good build starts the execution; the bad build, whose code calls another
 * task first, finds the code diverged from the recording, and the server holds the execution
 * (RUNNING, the reason saying it diverged) rather than fail it; the good build, back, continues it
 * to its result.
 */
@Tag("server")
class HeldServerTest {

    @Test
    void aBadBuildHoldsTheExecutionAndTheGoodBuildContinuesIt() throws Exception {
        LiveServer server = LiveServer.get();
        String id;
        try (LiveServer.Hosted good = host(server, false)) {
            id = good.conductor().start(Held::run, "x").workflowId();
            awaitFirstContinuation(good.client(), id); // the sleep and its continuation are for the next build
        }

        try (LiveServer.Hosted bad = host(server, true)) {
            ServerExecution held = awaitDiverged(bad.client(), id, Duration.ofSeconds(60));
            assertEquals("RUNNING", held.status(), "held, not failed");
            assertTrue(held.reason().startsWith("diverged: "), held.reason());
        } finally {
            Held.badBuild = false;
        }

        try (LiveServer.Hosted good = host(server, false)) {
            assertEquals("first:first:x", good.conductor().attach(Held::run, id).result(Duration.ofSeconds(90)));
            assertTrue(!ServerExecution.of(good.client(), id).refs().contains("hold_other"), "the bad build ran no task");
        }
    }

    private static LiveServer.Hosted host(LiveServer server, boolean bad) {
        Held.badBuild = bad;
        LiveServer.Hosted hosted = server.conductor();
        hosted.conductor().host().workflows(Held.class).tasks(new Held.Tasks()).startHosting();
        return hosted.awaitDefinitions(Held.class);
    }

    /** Until the first continuation is applied: leaving earlier strands a lease for the next build to wait out. */
    @SuppressWarnings("unchecked")
    private static void awaitFirstContinuation(ConductorClient client, String id) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            ServerExecution execution = ServerExecution.of(client, id);
            if (!execution.tasks().isEmpty() && execution.tasks().get(0).get("continuation") instanceof Map<?, ?> c
                    && c.get("endTime") != null) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the first continuation was not applied");
    }

    private static ServerExecution awaitDiverged(ConductorClient client, String id, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            ServerExecution execution = ServerExecution.of(client, id);
            if (execution.reason().startsWith("diverged: ") || !"RUNNING".equals(execution.status())
                    || System.nanoTime() > deadline) {
                return execution;
            }
            Thread.sleep(100);
        }
    }
}
