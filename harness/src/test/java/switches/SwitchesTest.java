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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import switches.Switches.Input;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The switch edge cases {@link SwitchesServerTest} runs against a server, one test each. */
class SwitchesTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(Switches.class).tasks(new Switches.Tasks());

    @Test
    void aTakenCaseRunsItsNestedSwitch() {
        TestRun<List<String>> run = env.start(Switches::ship, new Input("fast", "eu", "box-1"));

        assertEquals(List.of("fast:eu-box-1", "sent fast:eu-box-1", "checked"), run.result());
        assertEquals(List.of("route", "region", "ship_fast", "notify", "final_check"), run.ranTasks());
        assertEquals(Map.of("item", "eu-box-1"), run.inputOf("ship_fast"));
        assertEquals(Map.of("text", "fast:eu-box-1"), run.inputOf("notify"));
    }

    @Test
    void theNestedSwitchTakesItsOtherCase() {
        assertEquals(List.of("fast:us-box-9", "sent fast:us-box-9", "checked"),
                env.start(Switches::ship, new Input("fast", "us", "box-9")).result());
    }

    @Test
    void anUnknownRegionTakesTheNestedDefault() {
        TestRun<List<String>> run = env.start(Switches::ship, new Input("fast", "apac", "box-2"));

        assertEquals(List.of("held:box-2", "sent held:box-2", "checked"), run.result());
        assertEquals(List.of("route", "region", "hold", "notify", "final_check"), run.ranTasks());
    }

    @Test
    void anEmptyCaseCallsNoTask() {
        TestRun<List<String>> run = env.start(Switches::ship, new Input("skip", "eu", "box-3"));

        assertEquals(List.of("skipped", "sent skipped", "checked"), run.result());
        assertEquals(List.of("route", "notify", "final_check"), run.ranTasks());
    }

    @Test
    void anUnknownRouteTakesTheDefaultCase() {
        TestRun<List<String>> run = env.start(Switches::ship, new Input("express", "eu", "box-4"));

        assertEquals(List.of("held:box-4", "sent held:box-4", "checked"), run.result());
        assertEquals(List.of("route", "hold", "notify", "final_check"), run.ranTasks());
    }

    @Test
    void theSlowCase() {
        assertEquals(List.of("slow:box-5", "sent slow:box-5", "checked"),
                env.start(Switches::ship, new Input("slow", "eu", "box-5")).result());
    }

    @Test
    void aValueNoCaseHandlesFailsTheWorkflow() {
        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class,
                () -> env.start(Switches::ship, new Input("slow", "eu", "bad-box")).result());

        assertEquals("switch final_check has no case for unknown", failure.getMessage());
    }
}
