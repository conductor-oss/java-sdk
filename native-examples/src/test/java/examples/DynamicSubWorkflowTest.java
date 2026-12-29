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
package examples;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import examples.DynamicSubWorkflow.Fulfilled;
import examples.DynamicSubWorkflow.Order;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamicSubWorkflowTest {

    @Test
    void asksTheRulesThenRunsTheBuiltChildWithTheOrdersDetails() {
        // the child is a JSON workflow the code built: no workflow code to run here, so it is stubbed
        DurableTestEnvironment env = DurableTestEnvironment.inMemory()
                .workflows(DynamicSubWorkflow.class)
                .child("fulfilment").respond(new Fulfilled("A-100", "shipped parcel-A-100 to US",
                        List.of("check_age", "reserve_stock", "pack_order", "ship_order")));

        TestRun<Fulfilled> run = env.start(DynamicSubWorkflow::fulfil,
                new Order("A-100", "sam@example.com", "US", List.of("boots"), false, "Happy birthday"));

        assertEquals("shipped parcel-A-100 to US", run.result().delivery());
        assertEquals(List.of("fulfilment_rules", "fulfilment"), run.ranTasks());
        assertEquals(Map.of("orderId", "A-100", "customer", "sam@example.com", "country", "US", "items", List.of("boots")),
                run.inputOf("fulfilment"));
    }
}
