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
package primitives;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TaskCallsTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(TaskCalls.class).tasks(new TaskCalls.Tasks());

    @Test
    void callsTasksByStubAndByName() {
        TestRun<String> run = env.start(TaskCalls::run, "eu");

        assertEquals("1250+125/10", run.result());
        // a second call of a task is its own step (p_quote_2); tax_check is the reference name given
        assertEquals(List.of("p_quote", "p_quote_2", "p_total", "p_audit", "p_tax", "tax_check", "p_audit_2"),
                run.ranTasks());
        assertEquals(Map.of("item", "pear", "qty", 3), run.inputOf("p_quote_2"));
        assertEquals(Map.of("quotes", List.of(
                        Map.of("item", "apple", "qty", 2, "cents", 500),
                        Map.of("item", "pear", "qty", 3, "cents", 750))),
                run.inputOf("p_total"));
        assertEquals(Map.of("text", "quoted 1250"), run.inputOf("p_audit"));
        assertEquals(Map.of("cents", 1250, "region", "eu"), run.inputOf("p_tax"));
        assertEquals(Map.of("cents", 100, "region", "eu"), run.inputOf("tax_check"));
        assertEquals(Map.of("text", "tax 125"), run.inputOf("p_audit_2"));
    }

    @Test
    void aTaskAnotherWorkerServesIsAnsweredByItsStubAndExtraOutputIsIgnored() {
        env.task("p_tax").answer(input -> Map.of(
                "tax", ((Number) input.get("cents")).intValue() / 5, "region", input.get("region"), "rate", "20%"));

        TestRun<String> run = env.start(TaskCalls::run, "us");

        assertEquals("1250+250/20", run.result());
        assertEquals(Map.of("cents", 1250, "region", "us"), run.inputOf("p_tax"));
        assertEquals(Map.of("cents", 100, "region", "us"), run.inputOf("tax_check"));
    }

    @Test
    void theReferenceNameOfYourChoosingAnswersThatCallOnly() {
        env.task("tax_check").respond(Map.of("tax", 7));

        assertEquals("1250+125/7", env.start(TaskCalls::run, "eu").result());
    }

    @Test
    void aTaskThatFailsForGoodFailsTheRun() {
        env.task("p_tax").terminal("region not served");

        TestRun<String> run = env.start(TaskCalls::run, "mars");

        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, run::result);
        assertEquals("task p_tax FAILED_WITH_TERMINAL_ERROR: region not served", failure.getMessage());
    }
}
