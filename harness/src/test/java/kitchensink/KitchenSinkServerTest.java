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
package kitchensink;

import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import servertest.LiveServer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The kitchensink against a real server: its odd, even and failing executions, with every check
 * {@code ./gradlew :harness:kitchensink} makes (signals, updates and queries, the human task and
 * the callback answered, MCP and A2A calls to the stub, the HTTP retries, the drawing of every
 * decision and loop).
 */
@Tag("server")
@Isolated("it starts a server of its own, which does not start in two minutes while the other suites run")
class KitchenSinkServerTest {

    @Test
    void everyCheckPassesOnTheOddEvenAndFailingPaths() throws Exception {
        // every construct at once, many executions: a server of its own
        LiveServer server = LiveServer.own();
        try (LiveServer.Hosted hosted = server.conductor()) {
            Worker.host(hosted.conductor());
            hosted.awaitDefinitions(KitchenSinkWorkflow.class, SubFlow.class);
            assertEquals(List.of(), Main.runAll(hosted.conductor(), server.aiUrl(), true), "failed checks");
        }
    }
}
