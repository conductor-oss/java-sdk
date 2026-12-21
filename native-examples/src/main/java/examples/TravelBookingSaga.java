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
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Travel booking saga: book a flight, a hotel and a car. If any booking fails, cancel the ones
 * already booked.
 *
 * <p>The workflow is a {@link SagaContext}, used in try-with-resources. Each booking keeps its id.
 * {@code commit()} marks the saga done once all three are booked; when the block ends without it,
 * {@code close()} cancels every booking that has an id, the last one first. Here the car booking
 * always fails, so the hotel and the flight are cancelled.
 *
 * <pre>
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:travelBookingSaga
 * </pre>
 */
public class TravelBookingSaga implements SagaContext {

    private String tripId;
    private String flight;
    private String hotel;
    private String car;
    private boolean committed;

    @Workflow(name = "saga_trip")
    public String bookTrip(String tripId) {
        try (SagaContext saga = this) {
            this.tripId = tripId;
            flight = bookFlight(tripId);
            hotel = bookHotel(tripId);
            car = bookCar(tripId);
            saga.commit();
            return "trip booked: " + toString();
        } catch (Exception ex) {
            System.getLogger(TravelBookingSaga.class.getName()).log(System.Logger.Level.ERROR, (String) null, ex);
            return "trip canceled due to error: " + ex.getMessage();
        }
    }

    @WorkerTask(value = "book_flight", retryCount = 0)
    public String bookFlight(String tripId) {
        return tripId + ":" + "Flight-123";
    }

    @WorkerTask(value = "cancel_flight", retryCount = 0)
    public String cancelFlight(String tripId) {
        return "flight canceled for trip " + tripId;
    }

    // DOES NOT WORK: a task method that sets or reads the workflow's state.
    //
    //     @WorkerTask(value = "book_flight", retryCount = 0)
    //     public String bookFlight() {
    //         flight = tripId + ":" + "Flight-123";   // tripId is null here
    //         return flight;
    //     }
    //
    //     @WorkerTask(value = "cancel_flight", retryCount = 0)
    //     public void cancelFlight() {
    //         flight = null;                          // the workflow still sees the old id
    //     }
    //
    // A task runs on a worker, on a different instance of this class (and maybe on another
    // machine), so it shares no fields with the workflow. The task reads tripId as null, and the
    // workflow never sees what the task set: after cancelFlight(), flight still has its id. There
    // is no compile error, no warning and no runtime error; the workflow completes. Pass the
    // state in as arguments and take the result from the return value, as above.

    @WorkerTask(value = "book_hotel", retryCount = 0)
    public String bookHotel(String tripId) {
        return tripId + ":" + "Hotel-456";
    }

    @WorkerTask(value = "cancel_hotel", retryCount = 0)
    public String cancelHotel(String tripId) {
        return "hotel canceled for trip " + tripId;
    }

    @WorkerTask(value = "book_car", retryCount = 0)
    public String bookCar(String tripId) {
        //return tripId + ":" + "Car-789";
        throw new IllegalStateException("car rental API returned 500");
    }

    @WorkerTask(value = "cancel_car", retryCount = 0)
    public String cancelCar(String tripId) {
        return "car canceled for trip " + tripId;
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
        if (car != null) {
            cancelCar(tripId);
            car = null;
        }
        if (hotel != null) {
            cancelHotel(tripId);
            hotel = null;
        }
        if (flight != null) {
            cancelFlight(tripId);
            flight = null;
        }
    }

    @Override
    public String toString() {
        return "trip " + tripId + ": flight=" + flight + ", hotel=" + hotel + ", car=" + car;
    }


    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(TravelBookingSaga.class).init();

            // a stub: a call of its method runs the workflow on Conductor, not here
            TravelBookingSaga travelBookingSaga = conductor.workflowStub(TravelBookingSaga.class);

            WorkflowHandle<String> run = conductor.start(() -> travelBookingSaga.bookTrip("Trip-1234"));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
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
