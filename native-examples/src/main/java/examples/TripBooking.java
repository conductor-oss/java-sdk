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
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.conductoross.conductor.sdk.Conductor.sleep;

/**
 * Chaos testing: a trip is booked (flight, hotel and car at once), held a moment, then
 * confirmed, while the workers that run it die, come back and get cut off from the server. A
 * durable workflow promises that none of that shows: every trip ends as it does without faults.
 *
 * <p>Two ways to check it:
 * <ul>
 *   <li>In a unit test, with no server: {@code src/test/java/examples/TripBookingChaosTest.java}
 *       hosts the workflow on three hosts of an in-memory server ({@code
 *       DurableTestEnvironment.inMemoryServer().hosts(3)}) and lets {@code env.chaos(seed)} kill and
 *       cut off hosts at random while twenty trips run. Seconds.
 *   <li>Against a real server, with worker processes: the harness's {@code workflow-chaos.sh}
 *       books the trips of {@link TripBookingChaos} on several worker processes that it kills with
 *       SIGKILL, pauses with SIGSTOP and cuts off through a proxy ({@code
 *       harness/src/main/java/durability/TripBookingSuite.java}).
 * </ul>
 *
 * <pre>
 *   ./gradlew :native-examples:test --tests 'examples.*'
 *   ./gradlew :harness:installDist
 *   CHAOS_SERVER_PORT=8099 CHAOS_SUITES=trips harness/workflow-chaos.sh
 * </pre>
 *
 * A task that was running on a worker that died runs again on another: tasks run at least once.
 * The tasks here are idempotent (their result depends only on their input), as tasks should be.
 */
public class TripBooking {

    public record Trip(String traveller, String city, int nights) {}

    public record Itinerary(String flight, String hotel, String car, String confirmation) {}

    @WorkerTask("trip_flight")
    public String flight(String traveller, String city) {
        work();
        return "FL-" + city + "-" + traveller;
    }

    @WorkerTask("trip_hotel")
    public String hotel(String city, int nights) {
        work();
        return "HT-" + city + "-" + nights + "n";
    }

    @WorkerTask("trip_car")
    public String car(String city) {
        work();
        return "CAR-" + city;
    }

    @WorkerTask("trip_confirm")
    public String confirm(String traveller, String flight, String hotel, String car) {
        work();
        return traveller + ":" + flight + "/" + hotel + "/" + car;
    }

    /** A little work, so that a fault can land while a task runs. */
    private static void work() {
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Workflow(name = "trip_booking", version = 1)
    public Itinerary book(Trip trip) {
        Future<String> flight = async(() -> flight(trip.traveller(), trip.city()));
        Future<String> hotel = async(() -> hotel(trip.city(), trip.nights()));
        Future<String> car = async(() -> car(trip.city()));
        join(flight, hotel, car);
        sleep(Duration.ofSeconds(2)); // held a moment before it is confirmed: a timer, through the faults
        String confirmation = confirm(trip.traveller(), flight.resultNow(), hotel.resultNow(), car.resultNow());
        return new Itinerary(flight.resultNow(), hotel.resultNow(), car.resultNow(), confirmation);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(TripBooking.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            TripBooking tripBooking = conductor.proxy(TripBooking.class);
            WorkflowHandle<Itinerary> run = conductor.start(() -> tripBooking.book(new Trip("ana", "lisbon", 3)));
            System.out.println("execution: " + run.workflowId());
            // this process hosts the workflow and its tasks: it waits for the trip before it stops
            System.out.println("itinerary: " + run.result(Duration.ofMinutes(2)));
        } finally {
            client.shutdown();
        }
    }
}
