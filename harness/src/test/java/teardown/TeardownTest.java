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
package teardown;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Teardown} through the worker and the replay, with the server in the test's process: what
 * {@code TeardownServerTest} checks on a real server. The worker keeps no execution in memory, so
 * every continuation ends with the lanes torn down.
 */
@Timeout(120)
class TeardownTest {

    private DurableTestEnvironment env;

    @BeforeEach
    void host() {
        env = DurableTestEnvironment.inMemoryServer().workflows(Teardown.class).tasks(new Teardown.Tasks())
                .setting("conductor.workflow.all.parkTimeout", "0");
    }

    @AfterEach
    void stop() {
        env.close();
    }

    @Test
    void codeThatCatchesAnyThrowableAroundACallMakesTheCallOnce() throws Exception {
        assertRunsAsCodeThatCatchesNothing(Teardown::retryOnThrowable, "charged %s", Map.of("td_charge", 1));
        assertRunsAsCodeThatCatchesNothing(Teardown::wrapAndRethrow, "charged %s", Map.of("td_charge", 1));
        assertRunsAsCodeThatCatchesNothing(Teardown::fallback, "charged %s", Map.of("td_charge", 1));
        assertRunsAsCodeThatCatchesNothing(Teardown::undoAtEveryLevel, "charged %s", Map.of("td_charge", 1));
    }

    @Test
    void aDoWhileWhoseBodyOrConditionCatchesAnyThrowableGoesRoundOnce() throws Exception {
        assertRunsAsCodeThatCatchesNothing(Teardown::doWhileBodyCatches, "charged %s", Map.of("td_charge", 1));
        assertRunsAsCodeThatCatchesNothing(Teardown::doWhileConditionCatches, "settled after 1 pass", Map.of("td_status", 1));
    }

    @Test
    void aWaitWhoseConditionCatchesAnyThrowableAsksOnce() throws Exception {
        assertRunsAsCodeThatCatchesNothing(Teardown::waitConditionCatches, "settled", Map.of("td_status", 1));
    }

    @Test
    void aLaneThatRetriesOnAnyThrowableRunsBesideOneThatCatchesNothing() throws Exception {
        assertRunsAsCodeThatCatchesNothing(Teardown::twoLanes, "charged %1$s, noted %1$s", Map.of("td_charge", 1, "td_note", 1));
    }

    @Test
    void aFailedChargeIsTheOnlyThingTheCodeTakesForAFailure() {
        String declined = "declined-" + UUID.randomUUID();
        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class,
                () -> env.start(Teardown::wrapAndRethrow, declined).result());
        assertTrue(failure.getMessage().contains("could not charge " + declined), failure.getMessage());
        assertEquals(Map.of("td_charge", 1), Teardown.runs(declined));

        String other = "declined-" + UUID.randomUUID();
        assertEquals("not charged", env.start(Teardown::fallback, other).result());
        assertEquals(Map.of("td_charge", 1), Teardown.runs(other));
    }

    /** The result and the tasks run are those of code that catches only its tasks' failures, and no lane runs on. */
    private void assertRunsAsCodeThatCatchesNothing(Fn1<Teardown, String, String> workflow, String result,
                                                     Map<String, Integer> runs) throws InterruptedException {
        String order = "order-" + UUID.randomUUID();
        assertEquals(String.format(result, order), env.start(workflow, order).result());
        assertEquals(runs, Teardown.runs(order));
        List<Thread> lanes = Teardown.threads(order);
        assertTrue(lanes.size() >= 2, "the code ran from the top " + lanes.size() + " time(s): no lane was torn down");
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (lanes.stream().anyMatch(lane -> lane.getState() == Thread.State.RUNNABLE) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(lanes.stream().anyMatch(lane -> lane.getState() == Thread.State.RUNNABLE),
                "a lane runs on: " + lanes.stream().map(Thread::getState).toList());
    }
}
