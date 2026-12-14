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
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

public class ListFilledByHelper {

    public static class Tasks {

        @WorkerTask("label_lines")
        public String label(List<String> lines) {
            return lines.size() + " lines";
        }

        @WorkerTask("pack_lines")
        public String pack(List<String> lines) {
            return "packed " + lines;
        }
    }

    public static class Packing {

        private final Tasks tasks;

        public Packing(Tasks tasks) {
            this.tasks = tasks;
        }

        static boolean addLines(List<String> lines, String item) {
            lines.add(item);
            return lines.add("gift wrap");
        }

        @Workflow(name = "list_filled_by_helper", compiled = true)
        public String pack(String item) {
            List<String> lines = new ArrayList<>();
            addLines(lines, item);
            tasks.label(lines);
            return tasks.pack(lines);
        }
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(Packing.class).tasks(new Tasks()).start();
            WorkflowHandle<String> run = conductor.start(Packing::pack, "mug");
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        }
        client.shutdown();
    }
}
