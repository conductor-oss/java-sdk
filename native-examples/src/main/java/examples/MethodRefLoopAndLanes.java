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
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.doWhile;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.join;

public class MethodRefLoopAndLanes {

    public static class PackRef {

        @WorkerTask("check_stock")
        public String checkStock() {
            return Math.random() < 0.5 ? "low" : "ok";
        }

        @WorkerTask("notify_warehouse")
        public String notifyWarehouse() {
            return "notified";
        }

        @WorkerTask("label_item")
        public String label(String item) {
            return item + " labelled";
        }

        @Workflow(name = "pack_ref")
        public List<String> pack(List<String> items) {
            int[] checks = {0};
            doWhile("stock", this::checkStock, () -> ++checks[0] < 2);
            Future<String> notified = async(this::notifyWarehouse);
            join(notified);
            return fanOut(items, this::label);
        }
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(PackRef.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            PackRef packRef = conductor.proxy(PackRef.class);
            WorkflowHandle<List<String>> run = conductor.start(() -> packRef.pack(List.of("book", "lamp", "mug")));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(60)));
        } finally {
            client.shutdown();
        }
    }
}
