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
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.OutputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.repeatUntil;

public class RepeatUntilOutputParam {

    public record ReportStatus(boolean done, int checks) {}

    public static class Report {

        private final AtomicInteger checks = new AtomicInteger();

        @WorkerTask("report_status")
        public @OutputParam("status") ReportStatus reportStatus(String report) {
            int n = checks.incrementAndGet();
            return new ReportStatus(n >= 2, n);
        }

        @Workflow(name = "report_wait")
        public int waitForReport(String report) {
            return repeatUntil(
                            () -> reportStatus(report),
                            ReportStatus::done,
                            Backoff.every(Duration.ofSeconds(1)).attempts(5))
                    .checks();
        }
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(Report.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            Report report = conductor.proxy(Report.class);
            WorkflowHandle<Integer> run = conductor.start(() -> report.waitForReport("sales"));
            System.out.println("execution: " + run.workflowId());
            System.out.println("checks:    " + run.result(Duration.ofSeconds(60)));
        } finally {
            client.shutdown();
        }
    }
}
