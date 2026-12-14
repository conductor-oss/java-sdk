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

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

public class FieldSetInArms {

    public static class Tasks {

        @WorkerTask("book_carrier")
        public String book(String item, String carrier) {
            return item + " booked with " + carrier;
        }
    }

    public static class Shipping {

        private final Tasks tasks;
        private String carrier;

        public Shipping(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "field_set_in_arms", compiled = true)
        public String ship(String item, int weight) {
            if (weight > 20) {
                this.carrier = "freight";
            } else {
                this.carrier = "parcel";
            }
            return tasks.book(item, this.carrier);
        }
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(Shipping.class).tasks(new Tasks()).start();
            WorkflowHandle<String> run = conductor.start(Shipping::ship, "lamp", 5);
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        }
        client.shutdown();
    }
}
