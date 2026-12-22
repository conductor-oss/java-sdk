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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;

import static org.conductoross.conductor.sdk.Conductor.http;

/**
 * Travel booking saga: book a flight, a hotel and a car over HTTP. If any booking fails, cancel
 * the ones already booked.
 *
 * <p>The workflow is a {@link SagaContext}, used in try-with-resources. Each booking keeps its id.
 * {@code commit()} marks the saga done once all three are booked; when the block ends without it,
 * {@code close()} cancels every booking that has an id, the last one first. Here the car API always
 * returns 500, so the hotel and the flight are cancelled.
 *
 * <p>Each cancel is retried. A cancel that still fails cannot be recovered here: the other bookings
 * are cancelled anyway, and the workflow fails, naming every booking it could not cancel, so a
 * person can cancel it by hand. {@code main} books two trips: one whose cancels work, and one
 * ("fail-cancel") whose hotel cannot be cancelled.
 *
 * <p>Runs against the stub API in {@code native-examples/stubs/ai_stub.py}:
 *
 * <pre>
 *   python3 native-examples/stubs/ai_stub.py 8765 &amp;
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:travelBookingSaga
 * </pre>
 */
public class TravelBookingSaga implements SagaContext {

    public record TripRequest(String apiUrl, String tripId) {}

    /** The part of a booking API's answer this workflow reads. */
    public record Booking(String id) {}

    private String apiUrl;
    private String tripId;
    private String flight;
    private String hotel;
    private String car;
    private boolean committed;
    private final List<String> notCancelled = new ArrayList<>();

    @Workflow(name = "saga_trip")
    public String bookTrip(TripRequest request) {
        try (SagaContext saga = this) {
            this.apiUrl = request.apiUrl();
            this.tripId = request.tripId();
            bookFlight();
            bookHotel();
            bookCar();
            saga.commit();
            return "trip booked: " + toString();
        } catch (Exception ex) {
            if (!notCancelled.isEmpty()) {
                // close() could not undo everything: fail, and say what is still booked
                throw new WorkflowFailedException("trip " + tripId + " not booked (" + ex.getMessage()
                        + "); could not cancel " + String.join(", ", notCancelled));
            }
            System.getLogger(TravelBookingSaga.class.getName()).log(System.Logger.Level.ERROR, (String) null, ex);
            return "trip canceled due to error: " + ex.getMessage();
        }
    }

    // These methods are workflow code: they run in this process, on the workflow instance, so they
    // set and clear the workflow's fields directly. Only the http(...) call inside each is a task,
    // and the Conductor server makes it. The same cancelFlight() as a @WorkerTask would not work
    // (see TravelBookingSagaWithWorkerTask).

    void bookFlight() {
        flight = http("book_flight").post(apiUrl + "/flights").body(Map.of("tripId", tripId)).as(Booking.class).id();
    }

    void cancelFlight() {
        http("cancel_flight").delete(apiUrl + "/flights/" + flight).retries(3, Duration.ofSeconds(1)).asJson();
        flight = null;
    }

    void bookHotel() {
        hotel = http("book_hotel").post(apiUrl + "/hotels").body(Map.of("tripId", tripId)).as(Booking.class).id();
    }

    void cancelHotel() {
        http("cancel_hotel").delete(apiUrl + "/hotels/" + hotel).retries(3, Duration.ofSeconds(1)).asJson();
        hotel = null;
    }

    void bookCar() {
        car = http("book_car").post(apiUrl + "/cars").body(Map.of("tripId", tripId))
                .retries(3, Duration.ofSeconds(1))
                .as(Booking.class).id();
    }

    void cancelCar() {
        http("cancel_car").delete(apiUrl + "/cars/" + car).retries(3, Duration.ofSeconds(1)).asJson();
        car = null;
    }

    @Override
    public void commit() {
        committed = true;
    }

    @Override
    public void close() {
        if (committed) {
            return;
        }
        if (car != null) undo("car " + car, this::cancelCar);
        if (hotel != null) undo("hotel " + hotel, this::cancelHotel);
        if (flight != null) undo("flight " + flight, this::cancelFlight);
    }

    /** Runs one cancel; if it still fails after its retries, notes it and goes on with the others. */
    private void undo(String booking, Runnable cancel) {
        try {
            cancel.run();
        } catch (TaskFailure e) {
            notCancelled.add(booking + " (" + e.getReason() + ")");
        }
    }

    @Override
    public String toString() {
        return "trip " + tripId + ": flight=" + flight + ", hotel=" + hotel + ", car=" + car;
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        String apiUrl = System.getenv().getOrDefault("STUB_URL", "http://localhost:8765");
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(TravelBookingSaga.class).init();

            // a stub: a call of its method runs the workflow on Conductor, not here
            TravelBookingSaga travelBookingSaga = conductor.workflowStub(TravelBookingSaga.class);

            for (String tripId : List.of("Trip-1234", "Trip-fail-cancel-5678")) {
                WorkflowHandle<String> run =
                        conductor.start(() -> travelBookingSaga.bookTrip(new TripRequest(apiUrl, tripId)));
                System.out.println("execution: " + run.workflowId());
                try {
                    System.out.println("result:    " + run.result(Duration.ofSeconds(60)));
                } catch (WorkflowFailedException e) {
                    System.out.println("failed:    " + e.getMessage());
                }
            }
        } finally {
            client.shutdown();
        }
    }
}

/** A saga: commit() when every step succeeded; close() undoes the done steps otherwise. */
interface SagaContext extends AutoCloseable {
    void commit();

    @Override
    void close();
}
