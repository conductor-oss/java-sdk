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
package examples.ex18_chaos_testing;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workers;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;

import durability.ChaosSuite;
import examples.ex18_chaos_testing.TripBooking.Itinerary;
import examples.ex18_chaos_testing.TripBooking.Tasks;
import examples.ex18_chaos_testing.TripBooking.Trip;

/**
 * {@link TripBooking} as a suite of {@code workflow-chaos.sh}: what its worker processes host, and
 * the trips it books under faults. Each trip must end as it does without faults, which the suite
 * works out first, in memory.
 *
 * <pre>
 *   CHAOS_SERVER_PORT=8099 CHAOS_SUITES=examples.ex18_chaos_testing.TripBookingChaos native-examples/workflow-chaos.sh
 * </pre>
 *
 * Any workflow can be run this way: implement {@link ChaosSuite} and name the class in {@code
 * CHAOS_SUITES}.
 */
public class TripBookingChaos implements ChaosSuite {

    static List<Trip> trips(int count) {
        String[] cities = {"lisbon", "oslo", "kyoto", "lima", "accra"};
        List<Trip> trips = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            trips.add(new Trip("traveller-" + i, cities[i % cities.length], 1 + i % 4));
        }
        return trips;
    }

    /** What a trip gives without faults. */
    static Itinerary withoutFaults(Trip trip) {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(TripBooking.class).tasks(new Tasks());
            return env.start(TripBooking::book, trip).result();
        }
    }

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
        for (Trip trip : trips(30)) {
            Itinerary want = withoutFaults(trip);
            cases.add(new Case(trip.traveller(), () -> {
                Itinerary got = driver.start(TripBooking::book, trip).result(timeout);
                return want.equals(got) ? "PASS" : "FAIL want " + want + " got " + got;
            }));
        }
        return cases;
    }
}
