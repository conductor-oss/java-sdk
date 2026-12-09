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
package examples.deterministic;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.startWorkflow;

/**
 * Customer onboarding: a deterministic workflow made of sub-workflows.
 *
 * <p>The parent, {@code onboard_customer}, is compiled ({@code compiled = true}). Each {@code child}
 * call is a SUB_WORKFLOW task, and its result is the child's output, read like any task's:
 *
 * <ul>
 *   <li>{@code verify_identity} is a compiled child: its decision and its early return are a SWITCH and
 *       a TERMINATE, and the parent decides on what it returns;
 *   <li>{@code provision_account} is a <b>native</b> child: its loop over the services is not compiled
 *       yet, so it runs as code, and a compiled parent calls it all the same. A child is a child,
 *       whichever kind it is;
 *   <li>{@code welcome_series} is started with {@code startWorkflow} and not waited for (a
 *       START_WORKFLOW task): the parent completes while the emails go out over days.
 * </ul>
 *
 * <p>The native counterpart, where the parent waits for two children at once with {@code async}, is
 * {@link examples.SubWorkflows}.
 */
public class CustomerOnboarding {

    public record Applicant(String id, String name, String country, List<String> services) {}

    public record Identity(boolean verified, String reason) {}

    public record Account(String accountId, List<String> provisioned) {}

    public record Onboarded(String status, String accountId, List<String> services) {}

    public static class Tasks {

        /** A fraud bureau stand-in: higher is riskier. */
        @WorkerTask("risk_score")
        public int riskScore(String applicantId, String country) {
            return country.equals("XX") ? 90 : applicantId.length() * 5;
        }

        @WorkerTask("check_documents")
        public String checkDocuments(String applicantId) {
            return applicantId.startsWith("bad") ? "expired" : "valid";
        }

        @WorkerTask("notify_rejection")
        public String notifyRejection(String applicantId, String reason) {
            return "told " + applicantId + ": " + reason;
        }

        @WorkerTask("open_account")
        public String openAccount(String applicantId) {
            return "ACC-" + applicantId;
        }

        @WorkerTask("enable_service")
        public String enableService(String accountId, String service) {
            return service + " on " + accountId;
        }

        @WorkerTask("send_welcome_email")
        public String sendWelcomeEmail(String applicantId, String template) {
            return template + " sent to " + applicantId;
        }
    }

    /** A compiled child: is the applicant who they say they are. */
    public static class IdentityCheck {
        private final Tasks tasks;

        public IdentityCheck(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "verify_identity", version = 1, compiled = true)
        public Identity verify(Applicant applicant) {
            int risk = tasks.riskScore(applicant.id(), applicant.country());
            if (risk > 70) {
                return new Identity(false, "risk score " + risk);
            }
            String documents = tasks.checkDocuments(applicant.id());
            return new Identity(documents.equals("valid"), "documents " + documents);
        }
    }

    /** A native child: one task per service, in a plain Java loop. */
    public static class Provisioning {
        private final Tasks tasks;

        public Provisioning(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "provision_account", version = 1)
        public Account provision(Applicant applicant) {
            String accountId = tasks.openAccount(applicant.id());
            List<String> provisioned = new ArrayList<>();
            for (String service : applicant.services()) {
                provisioned.add(tasks.enableService(accountId, service));
            }
            return new Account(accountId, provisioned);
        }
    }

    /** A compiled child started and not waited for: a welcome, and a follow-up later. */
    public static class Welcome {
        private final Tasks tasks;

        public Welcome(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "welcome_series", version = 1, compiled = true)
        public String welcome(Applicant applicant) {
            tasks.sendWelcomeEmail(applicant.id(), "welcome");
            sleep(Duration.ofSeconds(2)); // days, in a real series
            return tasks.sendWelcomeEmail(applicant.id(), "getting started");
        }
    }

    private final Tasks tasks;

    public CustomerOnboarding(Tasks tasks) {
        this.tasks = tasks;
    }

    @Workflow(name = "onboard_customer", version = 1, compiled = true)
    public Onboarded onboard(Applicant applicant) {
        Identity identity = child(IdentityCheck::verify, applicant);
        if (!identity.verified()) {
            tasks.notifyRejection(applicant.id(), identity.reason());
            return new Onboarded("rejected: " + identity.reason(), null, List.of());
        }
        Account account = child(Provisioning::provision, applicant);
        startWorkflow(Welcome::welcome, applicant);
        return new Onboarded("active", account.accountId(), account.provisioned());
    }

    public static void main(String[] args) throws InterruptedException {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(CustomerOnboarding.class, IdentityCheck.class, Provisioning.class, Welcome.class)
                    .tasks(new Tasks())
                    .start();
            for (Applicant a : List.of(new Applicant("ana", "Ana", "PT", List.of("checking", "cards")),
                    new Applicant("bad-bo", "Bo", "PT", List.of("checking")),
                    new Applicant("cy", "Cy", "XX", List.of("savings")))) {
                WorkflowHandle<Onboarded> run = conductor.start(CustomerOnboarding::onboard, a);
                System.out.println(a.id() + ": " + run.result(Duration.ofSeconds(60)) + "  (" + run.workflowId() + ")");
            }
            // the welcome series was started, not waited for: keep the workers up while it runs
            Thread.sleep(4_000);
        }
        client.shutdown();
    }
}
