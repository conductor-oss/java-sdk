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
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.tasks.Task;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.conductoross.conductor.sdk.Conductor.llm;

public class LoanPrequalification {

    static final String UNDERWRITER = "litellm/underwriter";
    static final int MINIMUM_SCORE = 600;
    static final int CREDIT_RETRIES = 5;

    public record Application(String id, String name, String ssn, String employer, int amount) {}

    public record Credit(int score) {}

    public record Fraud(String risk) {}

    public record Sanctions(boolean hit) {}

    public record Income(boolean verified, int annualIncome) {}

    private record Checks(Credit credit, Fraud fraud, Sanctions sanctions, Income income) {}

    public enum Decision { DECLINE, REFER }

    public record Prequalification(Decision decision, String reason, String memo) {}

    @Workflow(name = "loan_prequalification")
    public Prequalification prequalify(Application application, String vendors) {
        Future<Credit> credit = async(() -> http("credit_check").post(vendors + "/loan/credit")
                .body(Map.of("applicationId", application.id(), "ssn", application.ssn()))
                .retries(CREDIT_RETRIES, Duration.ofSeconds(1))
                .as(Credit.class));
        Future<Fraud> fraud = async(() -> http("fraud_check").post(vendors + "/loan/fraud")
                .body(Map.of("applicationId", application.id(), "name", application.name(),
                        "amount", application.amount()))
                .as(Fraud.class));
        Future<Sanctions> sanctions = async(() -> http("sanctions_check").post(vendors + "/loan/sanctions")
                .body(Map.of("name", application.name()))
                .as(Sanctions.class));
        Future<Income> income = async(() -> http("income_check").post(vendors + "/loan/income")
                .body(Map.of("applicationId", application.id(), "employer", application.employer()))
                .as(Income.class));

        join(credit, fraud, sanctions, income);
        Checks checks = new Checks(credit.resultNow(), fraud.resultNow(), sanctions.resultNow(), income.resultNow());

        if (checks.sanctions().hit()) {
            return new Prequalification(Decision.DECLINE, "sanctions hit", null);
        }
        int score = checks.credit().score();
        if (score < MINIMUM_SCORE) {
            return new Prequalification(Decision.DECLINE, "credit score " + score + " is under " + MINIMUM_SCORE, null);
        }

        String memo = llm("underwriting_memo").model(UNDERWRITER)
                .system("Write a short memo for a loan underwriter from these checks: the facts, and what to look"
                        + " at. The decision is the underwriter's, not yours.")
                .prompt(facts(application, checks))
                .as(String.class);
        return new Prequalification(Decision.REFER, "for an underwriter to decide", memo);
    }

    private static String facts(Application application, Checks checks) {
        Income income = checks.income();
        return application.name() + " asks for a loan of " + application.amount() + ".\n"
                + "Credit score: " + checks.credit().score() + ".\n"
                + "Fraud risk: " + checks.fraud().risk() + ".\n"
                + "Sanctions hit: " + (checks.sanctions().hit() ? "yes" : "no") + ".\n"
                + "Income: " + income.annualIncome() + " a year at " + application.employer()
                + (income.verified() ? ", confirmed by the employer." : ", not confirmed by the employer.");
    }

    private static Map<String, Long> attempts(ConductorClient client, String workflowId) {
        return new WorkflowClient(client).getWorkflow(workflowId, true).getTasks().stream()
                .filter(task -> task.getReferenceTaskName().endsWith("_check"))
                .collect(Collectors.groupingBy(Task::getReferenceTaskName, TreeMap::new, Collectors.counting()));
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        String vendors = System.getenv().getOrDefault("STUB_URL", "http://localhost:8765");
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(LoanPrequalification.class).startHosting();
            LoanPrequalification loans = conductor.proxy(LoanPrequalification.class);

            String stamp = String.valueOf(System.currentTimeMillis());
            Application referred = new Application("ana-" + stamp, "Ana", "000-00-0712", "Initech", 25_000);
            Application lowScore = new Application("bo-" + stamp, "Bo", "000-00-0540", "Initech", 25_000);
            Application sanctioned = new Application("mallory-" + stamp, "Mallory", "000-00-0780", "Globex", 25_000);

            for (Application application : List.of(referred, lowScore, sanctioned)) {
                WorkflowHandle<Prequalification> run = conductor.start(() -> loans.prequalify(application, vendors));
                System.out.println("execution: " + run.workflowId());
                System.out.println("result:    " + run.result(Duration.ofSeconds(60)));
                System.out.println("attempts:  " + attempts(client, run.workflowId()));
            }
        } finally {
            client.shutdown();
        }
    }
}
