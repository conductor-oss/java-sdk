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
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

public class MultiLineTask {

    public record Parcel(String id, boolean fragile) {}

    public record Label(String parcel, String carrier) {}

    public static class Shipping {

        @WorkerTask("print_label")
        public Label printLabel(@InputParam("parcel") String parcel, @InputParam("carrier") String carrier) {
            return new Label(parcel, carrier);
        }

        @WorkerTask("wrap_parcel")
        public String wrap(String parcel) {
            return parcel + " wrapped";
        }

        @WorkerTask("ship_parcel")
        public String ship(String parcel, String carrier) {
            return parcel + " shipped via " + carrier;
        }

        @Workflow(name = "label_ship")
        public String ship(Parcel parcel) {
            Label label = Conductor.task("print_label")
                    .input("parcel", parcel.id())
                    .input("carrier", "truck")
                    .as(Label.class);
            if (parcel.fragile()) {
                wrap(parcel.id());
            }
            return ship(label.parcel(), label.carrier());
        }
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(Shipping.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            Shipping shipping = conductor.proxy(Shipping.class);
            WorkflowHandle<String> run = conductor.start(() -> shipping.ship(new Parcel("lamp", false)));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        } finally {
            client.shutdown();
        }
    }
}
