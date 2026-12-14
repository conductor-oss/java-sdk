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

public class TryWithoutTask {

    public static class Tasks {

        @WorkerTask("reserve_stock")
        public String reserve(String item, int count) {
            return count + " x " + item + " reserved";
        }
    }

    public static class Stock {

        private final Tasks tasks;

        public Stock(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "try_without_task", compiled = true)
        public String reserve(String item, String quantity) {
            boolean exact = true;
            try {
                Integer.parseInt(quantity);
            } catch (NumberFormatException e) {
                exact = false;
            }
            if (exact) {
                return tasks.reserve(item, Integer.parseInt(quantity));
            }
            return tasks.reserve(item, 1);
        }
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(Stock.class).tasks(new Tasks()).start();
            WorkflowHandle<String> run = conductor.start(Stock::reserve, "chair", "a few");
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        }
        client.shutdown();
    }
}
