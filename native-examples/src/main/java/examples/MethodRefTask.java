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

import java.time.Duration;
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

public class MethodRefTask {

    public static class ShipRef {

        @WorkerTask("ship")
        public String ship(String item) {
            return item + " via " + (Math.random() < 0.5 ? "truck" : "van");
        }

        @Workflow(name = "ship_ref")
        public int ship(List<String> items) {
            items.forEach(this::ship);
            return items.size();
        }
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(ShipRef.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            ShipRef shipRef = conductor.proxy(ShipRef.class);
            WorkflowHandle<Integer> run = conductor.start(() -> shipRef.ship(List.of("book", "lamp", "mug")));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        } finally {
            client.shutdown();
        }
    }
}
