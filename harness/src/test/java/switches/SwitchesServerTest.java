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
package switches;

import java.time.Duration;
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import servertest.LiveServer;
import servertest.ServerExecution;
import switches.Switches.Input;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The switch edge cases of {@link Switches} against a real server: each case's result, and the one no case handles. */
@Tag("server")
class SwitchesServerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);

    private static LiveServer.Hosted hosted;

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        hosted.conductor().host().workflows(Switches.class).tasks(new Switches.Tasks()).startHosting();
        hosted.awaitDefinitions(Switches.class);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    @Test
    void everyCaseOnAServer() throws Exception {
        Conductor conductor = hosted.conductor();
        // started together, then waited for
        WorkflowHandle<List<String>> nested = conductor.start(Switches::ship, new Input("fast", "eu", "box-1"));
        WorkflowHandle<List<String>> nestedDefault = conductor.start(Switches::ship, new Input("fast", "apac", "box-2"));
        WorkflowHandle<List<String>> empty = conductor.start(Switches::ship, new Input("skip", "eu", "box-3"));
        WorkflowHandle<List<String>> otherwise = conductor.start(Switches::ship, new Input("express", "eu", "box-4"));
        WorkflowHandle<List<String>> slow = conductor.start(Switches::ship, new Input("slow", "eu", "box-5"));

        assertEquals(List.of("fast:eu-box-1", "sent fast:eu-box-1", "checked"), nested.result(WAIT));
        assertEquals(List.of("held:box-2", "sent held:box-2", "checked"), nestedDefault.result(WAIT));
        assertEquals(List.of("skipped", "sent skipped", "checked"), empty.result(WAIT));
        assertEquals(List.of("held:box-4", "sent held:box-4", "checked"), otherwise.result(WAIT));
        assertEquals(List.of("slow:box-5", "sent slow:box-5", "checked"), slow.result(WAIT));
        for (WorkflowHandle<?> run : List.of(nested, nestedDefault, empty, otherwise, slow)) {
            ServerExecution.of(hosted.client(), run.workflowId()).assertReplays(Switches.class);
        }
    }

    @Test
    void aValueNoCaseHandlesFailsTheWorkflow() throws Exception {
        WorkflowHandle<List<String>> run = hosted.conductor().start(Switches::ship, new Input("slow", "eu", "bad-box"));
        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, () -> run.result(WAIT));
        assertTrue(failure.getMessage().contains("switch final_check has no case for unknown"), failure.getMessage());
        ServerExecution.of(hosted.client(), run.workflowId()).assertReplays(Switches.class);
    }
}
