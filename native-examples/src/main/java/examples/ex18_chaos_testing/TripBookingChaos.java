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

import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;

import examples.ex18_chaos_testing.TripBooking.Itinerary;
import examples.ex18_chaos_testing.TripBooking.Tasks;
import examples.ex18_chaos_testing.TripBooking.Trip;

/**
 * The trips the chaos tests book, and what each gives without faults, worked out in memory: under
 * faults, every trip must end the same. {@code TripBookingChaosTest} books them on an in-memory
 * server whose hosts it kills and cuts off; the harness books them on a real server under worker
 * faults ({@code harness/src/main/java/durability/TripBookingSuite.java}).
 */
public final class TripBookingChaos {

    private TripBookingChaos() {}

    public static List<Trip> trips(int count) {
        String[] cities = {"lisbon", "oslo", "kyoto", "lima", "accra"};
        List<Trip> trips = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            trips.add(new Trip("traveller-" + i, cities[i % cities.length], 1 + i % 4));
        }
        return trips;
    }

    /** What a trip gives without faults. */
    public static Itinerary withoutFaults(Trip trip) {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
            env.workflows(TripBooking.class).tasks(new Tasks());
            return env.start(TripBooking::book, trip).result();
        }
    }
}
