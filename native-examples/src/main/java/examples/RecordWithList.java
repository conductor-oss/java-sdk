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
import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

public class RecordWithList {

    public record Order(String id, List<String> tags) {}

    public static class Tasks {

        @WorkerTask("order_review")
        public String review(String id) {
            return id + " reviewed";
        }

        @WorkerTask("order_approve")
        public String approve(String id) {
            return id + " approved";
        }

        @WorkerTask("order_pack")
        public String pack(@InputParam("tags") List<String> tags) {
            return "packed " + tags;
        }

        @WorkerTask("order_ship")
        public String ship(@InputParam("order") Order order) {
            return order.id() + " shipped with " + order.tags();
        }
    }

    public static class Orders {

        private final Tasks tasks;

        public Orders(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "record_with_list", compiled = true)
        public String handle(String id, int total) {
            List<String> tags = new ArrayList<>();
            Order order;
            if (total > 100) {
                tags.add("large");
                order = new Order(id, tags);
                tasks.review(id);
            } else {
                tags.add("small");
                order = new Order(id, tags);
                tasks.approve(id);
            }
            tags.add("checked");
            tasks.pack(tags);
            return tasks.ship(order);
        }
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(Orders.class).tasks(new Tasks()).start();
            WorkflowHandle<String> run = conductor.start(Orders::handle, "order-7", 250);
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        }
        client.shutdown();
    }
}
