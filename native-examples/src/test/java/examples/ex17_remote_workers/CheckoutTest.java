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
package examples.ex17_remote_workers;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

import examples.ex17_remote_workers.Checkout.Authorization;
import examples.ex17_remote_workers.Checkout.Cart;
import examples.ex17_remote_workers.Checkout.CartTasks;
import examples.ex17_remote_workers.Checkout.FraudScore;
import examples.ex17_remote_workers.Checkout.PaymentService;
import examples.ex17_remote_workers.Checkout.Receipt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The checkout with its remote workers mocked: the payment service with Mockito, the by-name risk
 * worker with {@code env.task(...)}. This service's own workers run for real.
 */
class CheckoutTest {

    private static final Cart ANA = new Cart("ana", List.of("mug", "tea"), 30);

    private final PaymentService payments = mock(PaymentService.class);
    private DurableTestEnvironment env;

    @BeforeEach
    void setUp() {
        env = DurableTestEnvironment.inMemory().workflows(Checkout.class).tasks(new CartTasks(), payments);
        env.task("fraud_score").respond(new FraudScore(0.1)); // a low risk unless a test says otherwise
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    @Test
    void anApprovedPaymentIsCaptured() {
        when(payments.authorize("ana", 30)).thenReturn(new Authorization("auth-1", true, null));
        when(payments.capture("auth-1")).thenReturn("pay-1");

        TestRun<Receipt> run = env.start(Checkout::checkout, ANA);

        assertEquals(new Receipt("PAID", "pay-1", null), run.result());
        InOrder order = inOrder(payments);
        order.verify(payments).authorize("ana", 30);
        order.verify(payments).capture("auth-1");
        // what the by-name worker was sent
        assertEquals(Map.of("customer", "ana", "total", 30), run.inputOf("fraud_score"));
        assertFalse(run.ran("co_release"));
    }

    @Test
    void aDeclinedPaymentReleasesTheReservationAndCapturesNothing() {
        when(payments.authorize(anyString(), anyInt())).thenReturn(new Authorization(null, false, "insufficient funds"));

        TestRun<Receipt> run = env.start(Checkout::checkout, ANA);

        assertEquals(new Receipt("DECLINED", null, "insufficient funds"), run.result());
        verify(payments, never()).capture(anyString());
        assertEquals(Map.of("reservation", "res-ana-2"), run.inputOf("co_release"));
    }

    @Test
    void aPaymentServiceThatIsDownIsRetriedThenTheCheckoutFails() {
        when(payments.authorize(anyString(), anyInt())).thenThrow(new IllegalStateException("payment service unavailable"));

        Receipt receipt = env.start(Checkout::checkout, ANA).result();

        assertEquals(new Receipt("FAILED", null, "payment service unavailable"), receipt);
        verify(payments, times(4)).authorize("ana", 30); // the first attempt and 3 retries, as the server retries it
    }

    @Test
    void aTerminalFailureIsNotRetried() {
        when(payments.authorize(anyString(), anyInt())).thenThrow(new NonRetryableException("card reported stolen"));

        Receipt receipt = env.start(Checkout::checkout, ANA).result();

        assertEquals(new Receipt("FAILED", null, "card reported stolen"), receipt);
        verify(payments, times(1)).authorize("ana", 30);
    }

    @Test
    void aRiskyCustomerIsRejectedBeforeAnyPayment() {
        env.task("fraud_score").answer(input -> new FraudScore("mallory".equals(input.get("customer")) ? 0.95 : 0.1));

        TestRun<Receipt> run = env.start(Checkout::checkout, new Cart("mallory", List.of("tv"), 900));

        assertEquals(new Receipt("REJECTED", null, "fraud score 0.95"), run.result());
        verifyNoInteractions(payments);
        assertTrue(run.ran("co_release"));
    }

    /**
     * The same checkout through the real worker path: a server inside the test, this service's
     * workers polling it. A Mockito mock of an interface is not a worker a host can run, so on this
     * path the remote workers are stubbed by name.
     */
    @Test
    void onTheRealPathRemoteWorkersAreStubbedByName() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer()) {
            server.workflows(Checkout.class).tasks(new CartTasks());
            server.task("fraud_score").respond(new FraudScore(0.1));
            server.task("payment_authorize").answer(input -> new Authorization("auth-" + input.get("customer"), true, null));
            server.task("payment_capture").answer(input -> "pay-for-" + input.get("authorization"));

            TestRun<Receipt> run = server.start(Checkout::checkout, ANA);

            assertEquals(new Receipt("PAID", "pay-for-auth-ana", null), run.result());
            assertEquals(Map.of("customer", "ana", "amount", 30), run.inputOf("payment_authorize"));
        }
    }
}
