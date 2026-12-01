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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class MessagesTest {

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(Messages.class).tasks(new Messages.Tasks());

    @Test
    void updatesFillTheCartAndTheCheckoutSignalPlacesTheOrder() {
        TestRun<String> cart = env.start(Messages::run, "ana");

        assertEquals(1, cart.update(Messages::add, "apple"));
        assertEquals(2, cart.update(Messages::add, "pear"));
        cart.signal(Messages::checkout);

        assertEquals("ana: order of 2", cart.result());
        assertEquals(Map.of("items", List.of("apple", "pear")), cart.inputOf("p_place_order"));
    }

    @Test
    void aCartNobodyChecksOutIsAbandoned() {
        TestRun<String> cart = env.start(Messages::run, "kim");
        cart.update(Messages::add, "apple");

        assertEquals("kim: abandoned", cart.result());
        assertFalse(cart.ran("p_place_order"));
    }
}
