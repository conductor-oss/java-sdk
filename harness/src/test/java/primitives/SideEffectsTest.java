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

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import primitives.SideEffects.Seen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SideEffectsTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(SideEffects.class).tasks(new SideEffects.Tasks());

    @Test
    void valuesAreRecordedOnceAndComeBackUnchanged() {
        TestRun<Seen> run = env.start(SideEffects::run, "ord");
        Seen v = run.result();

        assertTrue(v.id().matches("ord-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"), v.id());
        assertEquals(v.id(), v.id2()); // the task echoed the value once returned
        assertTrue(v.roll() >= 0 && v.roll() < 1, String.valueOf(v.roll()));
        assertTrue(v.roll2() >= 0 && v.roll2() < 1, String.valueOf(v.roll2()));
        assertFalse(v.at2().isBefore(v.at()), v.at() + " then " + v.at2());
        assertEquals(List.of("order_id", "random", "now", "p_echo", "random_2", "now_2"), run.ranTasks());
        assertEquals(Map.of("text", v.id()), run.inputOf("p_echo"));
    }

    @Test
    void eachRunHasItsOwnWorkflowIdAndItsOwnOnceValue() {
        Seen first = env.start(SideEffects::run, "ord").result();
        Seen second = env.start(SideEffects::run, "ord").result();

        assertFalse(first.workflowId().isBlank());
        assertNotEquals(first.workflowId(), second.workflowId());
        assertNotEquals(first.id(), second.id());
    }
}
