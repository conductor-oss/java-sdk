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
package examples.incident;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import examples.incident.IncidentResponder.AlertFiredEvent;
import examples.incident.IncidentResponder.IncidentResponse;
import examples.incident.IncidentResponder.IncidentWorkflow;
import examples.incident.infrastructure.Loki;
import examples.incident.infrastructure.Prometheus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IncidentResponderTest {

    private static final AlertFiredEvent ALERT = new AlertFiredEvent("checkout", Duration.ofMinutes(5));

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory();

    @BeforeEach
    void setUp() {
        answerOutsideCalls(env.workflows(IncidentWorkflow.class));
    }

    @SuppressWarnings("resource")
    private static void answerOutsideCalls(DurableTestEnvironment env) {
        env.task("fetch_logs").respond(new Loki.QueryRangeResponse("success", new Loki.Data("streams", List.of(
                new Loki.Stream(Map.of("service", "checkout", "level", "error"),
                        List.of(List.of("1797967236096035072", "Connection is not available")))))));
        env.task("fetch_metrics").respond(new Prometheus.QueryResponse("success", new Prometheus.Data("vector",
                List.of(new Prometheus.Sample(Map.of("service", "checkout"), List.of(1797967715.1, "0.274"))))));
        env.http("fetch_deployments").respond("[]");
        env.llm("diagnose_incident").respond("Likely cause: deploy v2.14.0 cut the connection pool. Roll back.");

        // PagerDuty and Slack
        env.http("fetch_oncalls").respond("""
                {"oncalls": [
                  {"escalation_level": 1,
                   "user": {"id": "PU7Q2KX", "type": "user_reference", "summary": "Maya Chen"}},
                  {"escalation_level": 2,
                   "user": {"id": "PB4M9TR", "type": "user_reference", "summary": "Jordan Ruiz"}},
                  {"escalation_level": 3,
                   "user": {"id": "PZ1H6LD", "type": "user_reference", "summary": "Sam Okafor"}}
                ]}""");
        env.http("create_incident").respond("""
                {"incident": {"id": "Q1", "incident_number": 7, "status": "triggered",
                              "html_url": "https://example.pagerduty.com/incidents/Q1"}}""");
        env.http("reassign_incident").respond("""
                {"incident": {"id": "Q1", "incident_number": 7, "status": "triggered"}}""");
        env.http("post_to_slack").respond("""
                {"ok": true, "channel": "C05INCDNTS", "ts": "1797967732.995894"}""");
    }

    @Test
    void theFirstPersonOnCallAcknowledges() {
        TestRun<IncidentResponse> run = env.start(IncidentWorkflow::on, ALERT);
        run.signal(IncidentWorkflow::acknowledge);

        IncidentResponse response = run.result();

        assertTrue(response.acknowledged());
        assertEquals("Q1", response.incident().orElseThrow().id());
        assertFalse(run.ran("reassign_incident"), "nobody is escalated to");
        assertEquals(2, run.tasks("post_to_slack").size(), "the page, then the acknowledgement");
    }

    @Test
    void nobodyAcknowledgesSoTheWholeChainIsPaged() {
        TestRun<IncidentResponse> run = env.start(IncidentWorkflow::on, ALERT);

        IncidentResponse response = run.result();

        assertFalse(response.acknowledged());
        assertEquals("Q1", response.incident().orElseThrow().id());
        assertEquals(2, run.tasks("reassign_incident").size(), "escalated to Jordan, then Sam");
        assertEquals(4, run.tasks("post_to_slack").size(), "three pages, then nobody acknowledged");
    }

    @Test
    void escalatesOnceThenTheSecondPersonAcknowledges() throws InterruptedException {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer()) {
            answerOutsideCalls(server.workflows(IncidentWorkflow.class));
            TestRun<IncidentResponse> run = server.start(IncidentWorkflow::on, ALERT);

            awaitTasks(run, "post_to_slack", 1); // Maya is paged
            server.skip(ALERT.acknowledgeWait());
            awaitTasks(run, "post_to_slack", 2); // her wait ran out: Jordan is paged
            run.signal(IncidentWorkflow::acknowledge);

            IncidentResponse response = run.result();

            assertTrue(response.acknowledged());
            assertEquals(1, run.tasks("reassign_incident").size(), "escalated to Jordan only");
            assertEquals(3, run.tasks("post_to_slack").size(), "Maya's page, Jordan's page, the acknowledgement");
        }
    }

    /**
     * Waits until the server has completed {@code count} calls of {@code task}. Reads describe(), which
     * shows the run as it is now; tasks(...) and ran(...) would first run it to its end.
     */
    private static void awaitTasks(TestRun<?> run, String task, int count) throws InterruptedException {
        // 60 s, as other in-memory-server tests budget for a loaded CI runner (see
        // harness TeardownWaitServerTest.awaitTask); 10 s was too tight and flaked there.
        for (int i = 0; i < 1200 && completed(run, task) < count; i++) {
            Thread.sleep(50);
        }
        assertEquals(count, completed(run, task), task + " calls completed so far\n" + run.describe());
    }

    private static long completed(TestRun<?> run, String task) {
        return run.describe().lines()
                .filter(line -> line.matches("\\s*" + task + "(_\\d+)?\\b.*") && line.contains("COMPLETED"))
                .count();
    }
}
