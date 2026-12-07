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

import org.conductoross.conductor.sdk.testing.Chaos;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import examples.ex18_chaos_testing.TripBooking.Itinerary;
import examples.ex18_chaos_testing.TripBooking.Tasks;
import examples.ex18_chaos_testing.TripBooking.Trip;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Chaos in a unit test, with no server: twenty trips on three hosts of an in-memory server, while
 * hosts are killed and come back, or are cut off and reconnect, at random. Every trip must end as
 * it does without faults.
 */
class TripBookingChaosTest {

    @Test
    void everyTripIsBookedAsWithoutFaultsWhileHostsDieAndAreCutOff() {
        List<Trip> trips = TripBookingChaos.trips(20);
        List<Itinerary> expected = trips.stream().map(TripBookingChaos::withoutFaults).toList();

        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()
                .hosts(3)
                .workflows(TripBooking.class)
                .tasks(new Tasks())) {
            try (Chaos chaos = env.chaos(42).every(Duration.ofMillis(30)).start()) {
                List<TestRun<Itinerary>> runs = new ArrayList<>();
                for (Trip trip : trips) {
                    runs.add(env.start(TripBooking::book, trip));
                }
                for (int i = 0; i < trips.size(); i++) {
                    assertEquals(expected.get(i), runs.get(i).result(), trips.get(i).toString());
                }
                assertFalse(chaos.log().isEmpty(), "faults were injected");
                System.out.println("faults: " + chaos.log());
            }
        }
    }

    @Test
    void aHostKilledHalfwayLeavesItsTripsToTheOthers() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()
                .hosts(2)
                .workflows(TripBooking.class)
                .tasks(new Tasks())) {
            Trip trip = new Trip("ana", "lisbon", 3);
            TestRun<Itinerary> run = env.start(TripBooking::book, trip);
            env.host(0).kill(); // whatever host-0 held is gone; host-1 takes it over

            assertEquals(TripBookingChaos.withoutFaults(trip), run.result());
        }
    }

    @Test
    void aHostPartitionedHalfwayStillCompletesItsTrips() {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()
                .hosts(2)
                .workflows(TripBooking.class)
                .tasks(new Tasks())) {
            Trip trip = new Trip("bob", "tokyo", 2);
            TestRun<Itinerary> run = env.start(TripBooking::book, trip);
            env.host(0).partition(); // host-0 is cut off; host-1 takes over its lease
            env.host(0).heal();     // reconnects — must not duplicate or lose work

            assertEquals(TripBookingChaos.withoutFaults(trip), run.result());
        }
    }
}
