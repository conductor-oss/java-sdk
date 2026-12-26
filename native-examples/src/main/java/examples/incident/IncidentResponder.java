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
import java.util.Optional;

import org.conductoross.conductor.sdk.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import examples.incident.infrastructure.*;

public class IncidentResponder {

    private static final Logger LOGGER = LoggerFactory.getLogger(IncidentResponder.class);

    public record AlertFiredEvent(String serviceName, Duration acknowledgeWait) {}

    public record IncidentResponse(boolean acknowledged, Optional<PagerDuty.Incident> incident) {}

    public static class IncidentWorkflow {

        @Variable
        private boolean acknowledged;

        @Signal("acknowledge")
        public void acknowledge() {
            acknowledged = true;
        }

        @Workflow(name = "incident_response_on_alert")
        public IncidentResponse on(AlertFiredEvent event) {
            // 1. Asynchronously fetch the incident context...
            final var logs = Conductor.async(() -> fetchLogs(event.serviceName));
            final var metrics = Conductor.async(() -> fetchMetrics(event.serviceName));
            final var deployments = Conductor.async(() -> fetchDeployments(event.serviceName));
            Conductor.join(logs, metrics, deployments);

            // 2. Use the incident context to diagnose it using the built-in Conductor LLM call...
            final var diagnosis = diagnoseIncident(logs.resultNow(), metrics.resultNow(), deployments.resultNow());

            PagerDuty.Incident incident = null;

            // 3. Fetch the on-call list by using the built-in Conductor HTTP call...
            for (PagerDuty.OnCall onCall : fetchOncalls()) {
                // 4. Page this person with the built-in Conductor HTTP call...
                if (incident == null) {
                    incident = createIncident(event.serviceName, diagnosis, onCall);
                } else {
                    reassignIncident(incident.id(), onCall);
                }

                // 5. Tell the team on Slack with the built-in Conductor HTTP call...
                postToIncidentsChannel(IncidentMessages.get("slack.paging",
                        event.serviceName, incident.incidentNumber(), onCall.user().summary(),
                        onCall.escalationLevel(), diagnosis, incident.htmlUrl()));

                // 6. Race the acknowledgement signal against a durable timer...
                final var acknowledgedInTime = Conductor.awaitCondition(() -> acknowledged, event.acknowledgeWait);

                // 7a. If acknowledged, post to Slack and return the incident.
                if (acknowledgedInTime) {
                    postToIncidentsChannel(IncidentMessages.get("slack.acknowledged",
                            event.serviceName, incident.incidentNumber(), onCall.user().summary(),
                            onCall.escalationLevel(), incident.htmlUrl()));
                    return new IncidentResponse(acknowledged, Optional.of(incident));
                }
            }

            // 7b. If nobody acknowledged, post to Slack and return the incident.
            if (incident != null) { // null only when nobody was on call, so nobody was paged
                postToIncidentsChannel(IncidentMessages.get("slack.unacknowledged",
                        event.serviceName, incident.incidentNumber(), incident.htmlUrl()));
            }
            return new IncidentResponse(acknowledged, Optional.ofNullable(incident));
        }

        @WorkerTask("fetch_logs")
        Loki.QueryRangeResponse fetchLogs(String serviceName) {
            final var queryTemplate = "{service=\"%s\", level=\"error\"}";
            final var pathTemplate = "/loki/api/v1/query_range?query=%s&limit=100";

            return ConductorUtils.getResponseWithEncodedQuery(
                    serviceName, queryTemplate, pathTemplate, Loki.QueryRangeResponse.class);
        }

        @WorkerTask("fetch_metrics")
        Prometheus.QueryResponse fetchMetrics(String serviceName) {
            final var queryTemplate = "sum(rate(http_requests_total{service=\"%s\",status=~\"5..\"}[5m]))";
            final var pathTemplate = "/prometheus/api/v1/query?query=%s&limit=100";

            return ConductorUtils.getResponseWithEncodedQuery(
                    serviceName, queryTemplate, pathTemplate, Prometheus.QueryResponse.class);
        }

        List<GitHub.Deployment> fetchDeployments(String serviceName) {
            final var pathTemplate = "/github/repos/acme/%s/deployments?environment=production";
            final var url = ConductorUtils.DEFAULT_HOST.concat(String.format(pathTemplate, serviceName));

            final var deployments = Conductor.http("fetch_deployments").get(url)
                    .header("Accept", "application/vnd.github+json")
                    .header("Authorization", "Bearer fake.github.token")
                    .as(GitHub.Deployment[].class);

            return List.of(deployments);
        }

        List<PagerDuty.OnCall> fetchOncalls() {
            final var url = ConductorUtils.DEFAULT_HOST.concat("/pagerduty/oncalls?escalation_policy_ids[]=PEP42QZ");

            return Conductor.http("fetch_oncalls").get(url)
                    .header("Accept", "application/vnd.pagerduty+json;version=2")
                    .header("Authorization", "Token token=fake.pagerdutuy.token")
                    .as(PagerDuty.OnCalls.class)
                    .oncalls();
        }

        PagerDuty.Incident createIncident(String serviceName, String diagnosis, PagerDuty.OnCall onCall) {
            final var url = ConductorUtils.DEFAULT_HOST.concat("/pagerduty/incidents");
            final var request = new PagerDuty.IncidentRequest(new PagerDuty.IncidentFields(
                    "incident",
                    serviceName + ": error rate and latency alert",
                    new PagerDuty.ServiceReference("PSVC123", "service_reference"),
                    "high",
                    new PagerDuty.IncidentBody("incident_body", diagnosis),
                    List.of(new PagerDuty.Assignment(
                            null, new PagerDuty.UserReference(onCall.user().id(), "user_reference", null))),
                    null));

            return Conductor.http("create_incident").post(url)
                    .header("Accept", "application/vnd.pagerduty+json;version=2")
                    .header("Authorization", "Token token=fake.pagerduty.token")
                    .header("From", "oncall-bot@example.com")
                    .body(request)
                    .as(PagerDuty.IncidentResponse.class)
                    .incident();
        }

        void reassignIncident(String incidentId, PagerDuty.OnCall onCall) {
            final var url = ConductorUtils.DEFAULT_HOST.concat("/pagerduty/incidents/" + incidentId);
            final var request = new PagerDuty.IncidentRequest(new PagerDuty.IncidentFields(
                    "incident_reference", null, null, null, null,
                    List.of(new PagerDuty.Assignment(
                            null, new PagerDuty.UserReference(onCall.user().id(), "user_reference", null))),
                    null));

            Conductor.http("reassign_incident").put(url)
                    .header("Accept", "application/vnd.pagerduty+json;version=2")
                    .header("Authorization", "Token token=fake.pagerduty.token")
                    .header("From", "oncall-bot@example.com")
                    .body(request)
                    .asJson();
        }

        void postToIncidentsChannel(String text) {
            final var url = ConductorUtils.DEFAULT_HOST.concat("/slack/api/chat.postMessage");
            final var request = new Slack.PostMessageRequest("#incidents", text, null);

            final var response = Conductor.http("post_to_slack").post(url)
                    .header("Authorization", "Bearer fake.slack.token")
                    .body(request)
                    .as(Slack.PostMessageResponse.class);
            if (!response.ok()) {
                throw new TaskFailure("post_to_slack", "FAILED", "Slack refused the message: " + response.error());
            }
        }

        String diagnoseIncident(
                Loki.QueryRangeResponse logs, Prometheus.QueryResponse metrics, List<GitHub.Deployment> deployments) {
            String prompt = IncidentMessages.get("diagnosis.prompt",
                    ConductorUtils.JSON.writeValueAsString(logs),
                    ConductorUtils.JSON.writeValueAsString(metrics),
                    ConductorUtils.JSON.writeValueAsString(deployments));

            return Conductor.llm("diagnose_incident")
                    .model("litellm/sre-diagnoser")
                    .system(IncidentMessages.get("diagnosis.instructions"))
                    .prompt(prompt)
                    .as(String.class);
        }
    }

    public static void main(String[] args) {
        // 1. Get a Conductor client...
        final var client = ConductorClient.fromEnvironment();

        try (final var conductor = Conductor.of(client)) {
            // 2. Register and deploy your workflows. With Spring, you would use dependency injection for this...
            conductor.host().workflows(IncidentWorkflow.class).startHosting();

            // 3. Acquire a stub representing the definition for the workflow you want to invoke...
            final var incidentWorkflow = conductor.proxy(IncidentWorkflow.class);

            // 4. If your workflow accepts inputs, prepare them...
            final var alertFiredEvent = new AlertFiredEvent("conductor", Duration.ofMinutes(1));

            // 5. Use the workflow stub to invoke an execution...
            final var incidentWorkflowExecution = conductor.start(() -> incidentWorkflow.on(alertFiredEvent));

            // 6. Don't forget to handle any WorkflowFailedException when attempting to read execution results.
            try {
                final var incidentResponse = incidentWorkflowExecution.result(Duration.ofMinutes(15));
                LOGGER.info("Successfully routed an incident for service name {}, these are the details {}",
                        alertFiredEvent.serviceName, incidentResponse);
            } catch (WorkflowFailedException e) {
                LOGGER.error(e.getMessage());
            }

        } finally {
            client.shutdown();
        }
    }
}
