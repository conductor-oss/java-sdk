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
package examples.incident.infrastructure;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

public class PagerDuty {

    public record OnCalls(List<OnCall> oncalls) {
    }

    public record OnCall(@JsonProperty("escalation_level") int escalationLevel, UserReference user) {
    }

    public record UserReference(String id, String type, String summary) {
    }

    public record IncidentResponse(Incident incident) {
    }

    public record Incident(String id, @JsonProperty("incident_number") int incidentNumber, String title, String status,
                           String urgency, @JsonProperty("html_url") String htmlUrl, List<Assignment> assignments) {
    }

    public record Assignment(String at, UserReference assignee) {
    }

    public record IncidentRequest(IncidentFields incident) {
    }

    public record IncidentFields(String type, String title, ServiceReference service, String urgency, IncidentBody body,
                                 List<Assignment> assignments, String status) {
    }

    public record ServiceReference(String id, String type) {
    }

    public record IncidentBody(String type, String details) {
    }
}
