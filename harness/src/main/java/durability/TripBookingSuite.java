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

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workers;

import examples.ex18_chaos_testing.TripBooking;
import examples.ex18_chaos_testing.TripBooking.Itinerary;
import examples.ex18_chaos_testing.TripBooking.Tasks;
import examples.ex18_chaos_testing.TripBooking.Trip;
import examples.ex18_chaos_testing.TripBookingChaos;

/**
 * Example 18's {@link TripBooking} as a suite of {@code workflow-chaos.sh}: what its worker
 * processes host, and the trips it books under faults. Each trip must end as it does without
 * faults, which the suite works out first, in memory.
 *
 * <pre>
 *   CHAOS_SERVER_PORT=8099 CHAOS_SUITES=trips harness/workflow-chaos.sh
 * </pre>
 *
 * Any workflow can be run this way: implement {@link ChaosSuite} and name the class in {@code
 * CHAOS_SUITES}.
 */
public class TripBookingSuite implements ChaosSuite {

    @Override
    public String name() {
        return "trips";
    }

    @Override
    public void host(Workers workers) {
        workers.workflows(TripBooking.class).tasks(new Tasks());
    }

    @Override
    public List<Case> cases(Conductor driver) {
        Duration timeout = Duration.ofSeconds(Long.getLong("check.resultTimeoutSeconds", 600));
        List<Case> cases = new ArrayList<>();
        for (Trip trip : TripBookingChaos.trips(30)) {
            Itinerary want = TripBookingChaos.withoutFaults(trip);
            cases.add(new Case(trip.traveller(), () -> {
                Itinerary got = driver.start(TripBooking::book, trip).result(timeout);
                return want.equals(got) ? "PASS" : "FAIL want " + want + " got " + got;
            }));
        }
        return cases;
    }
}
