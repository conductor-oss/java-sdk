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
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import examples.deterministic.CustomerOnboarding;
import examples.deterministic.InvoiceMatching;
import examples.deterministic.LoanDecision;
import examples.deterministic.TicketTriage;
import servertest.LiveServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The deterministic examples, 26 to 28, compiled and run by a real server. On their own: a compiled
 * run's scripts are server work, and the shared server is at capacity while the other suites register.
 */
@Tag("server")
@Isolated("the shared server is at capacity while the other suites register: this one runs on its own")
@Execution(ExecutionMode.CONCURRENT)
class DeterministicExamplesServerTest {

    private static final Duration WAIT = Duration.ofMinutes(1);
    private static LiveServer.Hosted hosted;
    private static Conductor conductor;

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        conductor = hosted.conductor();
        Class<?>[] workflows = {LoanDecision.class, TicketTriage.class, InvoiceMatching.class, CustomerOnboarding.class,
            CustomerOnboarding.IdentityCheck.class, CustomerOnboarding.Provisioning.class, CustomerOnboarding.Welcome.class};
        conductor.workflows(workflows)
                .settings(key -> key.endsWith(".threadCount") ? "4" : System.getProperty(key))
                .tasks(new LoanDecision.Tasks(), new TicketTriage.Tasks(), new InvoiceMatching.Tasks(), new CustomerOnboarding.Tasks())
                .start();
        hosted.awaitDefinitions(workflows);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    @Test
    void loanDecision() throws Exception {
        assertEquals(new LoanDecision.Decision("approved", "score 780, 1000 a month", "letter-ana-approved"),
                conductor.start(LoanDecision::decide, new LoanDecision.Application("ana", 12_000, 12, 5_000)).result(WAIT));
        assertEquals(new LoanDecision.Decision("approved", "score 680, 1000 a month", "letter-bo-approved"),
                conductor.start(LoanDecision::decide, new LoanDecision.Application("bo", 6_000, 6, 4_000)).result(WAIT));
        assertEquals(new LoanDecision.Decision("declined", "a bankruptcy is on file", "letter-cy-declined"),
                conductor.start(LoanDecision::decide, new LoanDecision.Application("cy", 1_000, 10, 9_000)).result(WAIT));
        WorkflowFailedException e = assertThrows(WorkflowFailedException.class,
                () -> conductor.start(LoanDecision::decide, new LoanDecision.Application("ana", 1_000, 0, 9_000)).result(WAIT));
        // where the JVM would throw, the reason is the compiler's: the exception, and the line of the division
        assertTrue(e.getMessage().matches("FAILED: ArithmeticException: / by zero \\(LoanDecision\\.decide:\\d+\\)"), e.getMessage());
    }

    @Test
    void ticketTriage() throws Exception {
        assertEquals(new TicketTriage.Handled("billing", "BILL-T-1-ana", false), conductor.start(TicketTriage::triage,
                new TicketTriage.Ticket("T-1", "ana", "I was charged twice for my order, refund please")).result(WAIT));
        assertEquals(new TicketTriage.Handled("technical", "BUG-T-2", true), conductor.start(TicketTriage::triage,
                new TicketTriage.Ticket("T-2", "bo", "The app crashes at login, URGENT")).result(WAIT));
        assertEquals(new TicketTriage.Handled("human", "QUEUE-T-3", false), conductor.start(TicketTriage::triage,
                new TicketTriage.Ticket("T-3", "cy", "Do you have a store in Lisbon?")).result(WAIT));
    }

    @Test
    void invoiceMatching() throws Exception {
        assertEquals("paid INV-1001: 45000 cents", conductor.start(InvoiceMatching::match, "m1").result(WAIT));
        assertEquals("flagged m2: INV-1002 asks 9950 cents, PO-1002 says 12000",
                conductor.start(InvoiceMatching::match, "m2").result(WAIT));
        assertEquals("flagged m3: no invoice in the email", conductor.start(InvoiceMatching::match, "m3").result(WAIT));
    }

    @Test
    void customerOnboarding() throws Exception {
        assertEquals(new CustomerOnboarding.Onboarded("active", "ACC-ana", java.util.List.of("checking on ACC-ana", "cards on ACC-ana")),
                conductor.start(CustomerOnboarding::onboard,
                        new CustomerOnboarding.Applicant("ana", "Ana", "PT", java.util.List.of("checking", "cards"))).result(WAIT));
        assertEquals(new CustomerOnboarding.Onboarded("rejected: documents expired", null, java.util.List.of()),
                conductor.start(CustomerOnboarding::onboard,
                        new CustomerOnboarding.Applicant("bad-bo", "Bo", "PT", java.util.List.of("checking"))).result(WAIT));
        assertEquals(new CustomerOnboarding.Onboarded("rejected: risk score 90", null, java.util.List.of()),
                conductor.start(CustomerOnboarding::onboard,
                        new CustomerOnboarding.Applicant("cy", "Cy", "XX", java.util.List.of("savings"))).result(WAIT));
    }
}
