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
package durability;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workers;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;

import examples.deterministic.CustomerOnboarding;
import examples.deterministic.CustomerOnboarding.Applicant;
import examples.deterministic.CustomerOnboarding.Onboarded;
import examples.deterministic.InvoiceMatching;
import examples.deterministic.LoanDecision;
import examples.deterministic.LoanDecision.Application;
import examples.deterministic.LoanDecision.Decision;
import examples.deterministic.TicketTriage;
import examples.deterministic.TicketTriage.Handled;
import examples.deterministic.TicketTriage.Ticket;

/**
 * The compiled examples ({@code @Workflow(compiled = true)}) as a suite of {@code workflow-chaos.sh}:
 * a compiled workflow runs on the server without the code, so what the faults reach are its tasks
 * on the workers, the server itself, and the native child workflow that {@code onboard_customer}
 * calls. Each case must end as the same method ends run natively in memory without faults: the
 * compiled definition, run under faults, against the Java it was compiled from.
 *
 * <pre>
 *   CHAOS_SERVER_PORT=8099 CHAOS_SUITES=durability.CompiledChaosSuite harness/workflow-chaos.sh
 * </pre>
 *
 * {@code CHAOS_COMPILED_ROUNDS} (default 1) starts every case that many times, to keep executions
 * running while the faults come.
 *
 * Ticket triage asks a model (the stub's keyword router), which the in-memory run does not have:
 * its tickets carry the routing the stub gives them.
 */
public class CompiledChaosSuite implements ChaosSuite {

    @Override
    public String name() {
        return "compiled";
    }

    @Override
    public void host(Workers workers) {
        workers.workflows(LoanDecision.class, TicketTriage.class, InvoiceMatching.class, CustomerOnboarding.class,
                        CustomerOnboarding.IdentityCheck.class, CustomerOnboarding.Provisioning.class,
                        CustomerOnboarding.Welcome.class)
                .tasks(new LoanDecision.Tasks(), new TicketTriage.Tasks(), new InvoiceMatching.Tasks(),
                        new CustomerOnboarding.Tasks());
    }

    @Override
    public List<Case> cases(Conductor driver) {
        int rounds = Integer.parseInt(System.getenv().getOrDefault("CHAOS_COMPILED_ROUNDS", "1"));
        List<Case> once = casesOnce(driver);
        List<Case> cases = new ArrayList<>();
        for (int round = 1; round <= rounds; round++) {
            for (Case k : once) {
                cases.add(rounds == 1 ? k : new Case(k.id() + "#" + round, k.run()));
            }
        }
        return cases;
    }

    private List<Case> casesOnce(Conductor driver) {
        Duration timeout = Duration.ofSeconds(Long.getLong("check.resultTimeoutSeconds", 600));
        Random random = new Random(7);
        List<Case> cases = new ArrayList<>();

        // loans: every arm (bankrupt, approved, underwriter, declined, unaffordable), varied amounts
        String[] applicants = {"ana", "bo", "cy", "dee"};
        for (int i = 0; i < 24; i++) {
            Application a = new Application(applicants[i % 4], 1_000 + random.nextInt(60_000), 6 + random.nextInt(30),
                    1_000 + random.nextInt(9_000));
            Decision want = alone(LoanDecision.class, env -> env.tasks(new LoanDecision.Tasks())
                    .start(LoanDecision::decide, a).result());
            cases.add(check("loan-" + i, want, () -> driver.start(LoanDecision::decide, a).result(timeout)));
        }

        // invoices: paid, flagged for a mismatch, flagged for no invoice
        for (int i = 0; i < 9; i++) {
            String message = "m" + (1 + i % 3);
            String want = alone(InvoiceMatching.class, env -> env.tasks(new InvoiceMatching.Tasks())
                    .start(InvoiceMatching::match, message).result());
            cases.add(check("invoice-" + i, want, () -> driver.start(InvoiceMatching::match, message).result(timeout)));
        }

        // onboarding: compiled parent, compiled child it waits for, native child, compiled series it starts
        String[][] people = {{"ana", "PT"}, {"bad-bo", "PT"}, {"cy", "XX"}, {"dora", "ES"}, {"bad-eli", "FR"},
                {"fay", "XX"}};
        List<List<String>> services = List.of(List.of("checking", "cards"), List.of("checking"), List.of("savings"),
                List.of("checking", "savings", "cards"), List.of());
        for (int i = 0; i < 18; i++) {
            String[] p = people[i % people.length];
            Applicant a = new Applicant(p[0] + "-" + i, p[0], p[1], services.get(i % services.size()));
            Onboarded want = alone(CustomerOnboarding.class, env -> env
                    .workflows(CustomerOnboarding.IdentityCheck.class, CustomerOnboarding.Provisioning.class,
                            CustomerOnboarding.Welcome.class)
                    .tasks(new CustomerOnboarding.Tasks())
                    .start(CustomerOnboarding::onboard, a).result());
            cases.add(check("onboard-" + i, want, () -> driver.start(CustomerOnboarding::onboard, a).result(timeout)));
        }

        // triage: the stub routes by keyword
        String[][] tickets = {{"I was charged twice for my order, refund please", "billing"},
                {"The app crashes at login, URGENT", "technical"}, {"Do you have a store in Lisbon?", "human"}};
        for (int i = 0; i < 12; i++) {
            String[] t = tickets[i % 3];
            Ticket ticket = new Ticket("T-" + i, "c" + i, t[0]);
            Handled want = switch (t[1]) {
                case "billing" -> new Handled("billing", "BILL-T-" + i + "-c" + i, false);
                case "technical" -> new Handled("technical", "BUG-T-" + i, true);
                default -> new Handled("human", "QUEUE-T-" + i, false);
            };
            cases.add(check("triage-" + i, want, () -> driver.start(TicketTriage::triage, ticket).result(timeout)));
        }
        return cases;
    }

    private interface Run<R> {
        R in(DurableTestEnvironment env) throws Exception;
    }

    /** What the method returns run natively in memory, without faults. */
    private static <R> R alone(Class<?> workflow, Run<R> run) {
        try {
            return run.in(DurableTestEnvironment.inMemory().workflows(workflow));
        } catch (Exception e) {
            throw new IllegalStateException("the in-memory run of " + workflow.getSimpleName() + " failed", e);
        }
    }

    private static Case check(String id, Object want, Callable<Object> run) {
        return new Case(id, () -> {
            Object got = run.call();
            return want.equals(got) ? "PASS" : "FAIL want " + want + " got " + got;
        });
    }
}
