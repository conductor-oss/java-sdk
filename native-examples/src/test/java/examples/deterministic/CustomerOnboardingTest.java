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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import examples.deterministic.CustomerOnboarding.Applicant;
import examples.deterministic.CustomerOnboarding.Onboarded;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CustomerOnboardingTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(CustomerOnboarding.class, CustomerOnboarding.IdentityCheck.class, CustomerOnboarding.Provisioning.class,
                    CustomerOnboarding.Welcome.class);

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

    @Test
    void aVerifiedApplicantGetsAnAccountWithEveryService() {
        assertEquals(new Onboarded("active", "ACC-ana", List.of("checking on ACC-ana", "cards on ACC-ana")),
                env.start(CustomerOnboarding::onboard, new Applicant("ana", "Ana", "PT", List.of("checking", "cards"))).result());
    }

    @Test
    void expiredDocumentsEndItBeforeTheAccount() {
        var run = env.start(CustomerOnboarding::onboard, new Applicant("bad-bo", "Bo", "PT", List.of("checking")));
        assertEquals(new Onboarded("rejected: documents expired", null, List.of()), run.result());
        assertEquals(Map.of("applicantId", "bad-bo", "reason", "documents expired"), run.inputOf("notify_rejection"));
    }

    @Test
    void aRiskyApplicantIsStoppedInTheChildByItsEarlyReturn() {
        assertEquals(new Onboarded("rejected: risk score 90", null, List.of()),
                env.start(CustomerOnboarding::onboard, new Applicant("cy", "Cy", "XX", List.of("savings"))).result());
    }

    @Test
    @SuppressWarnings("unchecked")
    void theParentAndTwoChildrenCompileTheChildWithALoopStaysNative() {
        Map<String, Object> parent = Conductor.definitions(CustomerOnboarding.class).get(0);
        List<String> steps = new ArrayList<>();
        Entries.forEachEntry((List<Map<String, Object>>) parent.get("tasks"), t -> steps.add(t.get("type") + " " + t.get("taskReferenceName")));
        assertTrue(steps.contains("SUB_WORKFLOW verify_identity"), steps.toString());
        assertTrue(steps.contains("SUB_WORKFLOW provision_account"), steps.toString());
        assertTrue(steps.contains("START_WORKFLOW start_welcome_series"), steps.toString());
        assertTrue(((Map<String, Object>) Conductor.definitions(CustomerOnboarding.IdentityCheck.class).get(0).get("metadata"))
                .containsKey("compiled"));
        assertTrue(((Map<String, Object>) Conductor.definitions(CustomerOnboarding.Welcome.class).get(0).get("metadata"))
                .containsKey("compiled"));
        assertFalse(((Map<String, Object>) Conductor.definitions(CustomerOnboarding.Provisioning.class).get(0).get("metadata"))
                .containsKey("compiled"));
    }
}
