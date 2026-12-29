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
package loops;

import java.time.Duration;
import java.util.List;

import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Every loop shape of {@link LoopShapes}, in plain Java and with its construct, against a real server. */
@Tag("server")
class LoopShapesServerTest {

    @Test
    void everyShapeMakesTheSameCallsOnAServer() throws Exception {
        try (LiveServer.Hosted hosted = LiveServer.get().conductor()) {
            hosted.conductor().host().workflows(LoopShapes.class).tasks(new LoopShapes.Tasks()).startHosting();
            hosted.awaitDefinitions(LoopShapes.class);
            WorkflowHandle<List<String>> run = hosted.conductor().start(LoopShapes::run, 2);
            assertEquals(LoopShapes.EXPECTED, run.result(Duration.ofMinutes(2)));
            ServerExecution.of(hosted.client(), run.workflowId()).assertReplays(LoopShapes.class);
        }
    }
}
