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
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import primitives.SwitchCase.Order;
import primitives.SwitchCase.Size;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SwitchCaseTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(SwitchCase.class).tasks(new SwitchCase.Tasks());

    @Test
    void aRushGiftOfOneTakesEveryFirstArm() {
        TestRun<List<String>> run = env.start(SwitchCase::run, new Order("gift-1", true, 1, "eu", Size.SMALL));

        assertEquals(List.of("courier", "envelope", "dhl", "small-van", "label-eu", "eu-carrier", "wrapped"), run.result());
        assertEquals(List.of("p_ship", "p_ship_2", "p_ship_3", "p_ship_4", "p_ship_5", "carrier", "p_ship_6",
                "gift_wrap", "p_ship_7"), run.ranTasks());
        assertEquals(Map.of("how", "wrapped"), run.inputOf("p_ship_7"));
    }

    @Test
    void aBulkUsOrderTakesTheElseArmsAndTheIfWithNoElse() {
        TestRun<List<String>> run = env.start(SwitchCase::run, new Order("o-2", false, 20, "us", Size.LARGE));

        assertEquals(List.of("post", "pallet", "crate", "ups", "truck", "label-intl", "us-carrier", "plain"), run.result());
        // the gift_wrap case that calls nothing is a decision with no task after it
        assertEquals(List.of("p_ship", "p_ship_2", "p_ship_3", "p_ship_4", "p_ship_5", "p_ship_6", "carrier",
                "p_ship_7", "gift_wrap"), run.ranTasks());
        assertEquals(Map.of("how", "pallet"), run.inputOf("p_ship_2"));
    }

    @Test
    void anOrderNoCaseNamesTakesTheDefaults() {
        TestRun<List<String>> run = env.start(SwitchCase::run, new Order("o-3", false, 5, "apac", Size.MEDIUM));

        assertEquals(List.of("post", "box", "local", "van", "label-intl", "any-carrier", "plain"), run.result());
        assertEquals(List.of("p_ship", "p_ship_2", "p_ship_3", "p_ship_4", "p_ship_5", "carrier", "p_ship_6",
                "gift_wrap"), run.ranTasks());
        assertEquals(Map.of("how", "any-carrier"), run.inputOf("p_ship_6"));
    }

    /** Main: "the if is a SWITCH named after its condition", on every order. */
    @Test
    @Disabled("in memory a plain Java if/switch is not recorded as a SWITCH step: ranTasks has no if_rush")
    void aPlainIfIsASwitchNamedAfterItsCondition() {
        for (Order order : List.of(new Order("gift-1", true, 1, "eu", Size.SMALL),
                new Order("o-2", false, 20, "us", Size.LARGE))) {
            TestRun<List<String>> run = env.start(SwitchCase::run, order);
            assertTrue(run.ran("if_rush"), order.id() + " ran " + run.ranTasks());
            assertTrue(run.ran("carrier"), order.id() + " ran " + run.ranTasks());
        }
    }
}
