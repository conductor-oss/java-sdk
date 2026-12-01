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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * {@link Held} on the good build: the run {@code good <id>} completes. The bad build and the hold
 * are about an execution recorded by one build and continued by another, which needs a server.
 */
class HeldTest {

    @Test
    void theGoodBuildCallsFirstSleepsThenCallsFirstOnItsResult() {
        assertFalse(Held.BAD, "run without -Dbuild=bad");
        DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Held.class).tasks(new Held.Tasks());

        TestRun<String> run = env.start(Held::run, "x");

        assertEquals("first:first:x", run.result());
        assertEquals(List.of("hold_first", "sleep", "hold_first_2"), run.ranTasks());
        assertEquals(Map.of("x", "x"), run.inputOf("hold_first"));
        assertEquals(Map.of("x", "first:x"), run.inputOf("hold_first_2"));
        assertFalse(run.ran("hold_other"));
    }
}
