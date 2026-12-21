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
 * <p>A {@code Trip} is used in try-with-resources. Each booking keeps its id. When the block ends
 * before all three are booked, {@code close()} cancels every booking that has an id. Here the car
 * booking always fails, so the hotel and the flight are cancelled.
 *
 * <pre>
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:travelBookingInnerClass
 * </pre>
 */
public class TravelBookingInnerClass {
    @Workflow(name = "saga_trip_inner_class")
    public String bookTrip(String tripId) {
        try (Trip trip = new Trip(tripId)) {
            trip.book();
            return "trip booked: " + trip.toString();
        } catch (Exception ex) {
            System.getLogger(TravelBookingInnerClass.class.getName()).log(System.Logger.Level.ERROR, (String) null, ex);
            return "trip canceled due to error: " + ex.getMessage();
        }
    }

    class Trip implements AutoCloseable {
        final String tripId;
        String flight;
        String hotel;
        String car;

        Trip(String tripId) {
            this.tripId = tripId;
        }

        // State is kept here, on the workflow side, from the tasks' return values.
        void book() {
            flight = bookFlight(tripId);
            hotel = bookHotel(tripId);
            car = bookCar(tripId);
        }

        // The tasks share no state with the workflow: arguments in, return value out.
        @WorkerTask(value = "book_flight", retryCount = 0)
        public String bookFlight(String tripId) {
            return tripId + ":" + "Flight-123";
        }

        @WorkerTask(value = "cancel_flight", retryCount = 0)
        public String cancelFlight(String tripId) {
            return "flight canceled for trip " + tripId;
        }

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
            throw new IllegalStateException("car rental API returned 500");
        }

        @WorkerTask(value = "cancel_car", retryCount = 0)
        public String cancelCar(String tripId) {
            return "car canceled for trip " + tripId;
        }

        @Override
        public void close() {
            if (flight == null || hotel == null || car == null) {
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
        }

        @Override
        public String toString() {
            return "trip " + tripId + ": flight=" + flight + ", hotel=" + hotel + ", car=" + car;
        }
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(TravelBookingInnerClass.class).init();

            // a stub: a call of its method runs the workflow on Conductor, not here
            TravelBookingInnerClass travelBookingInnerClass = conductor.workflowStub(TravelBookingInnerClass.class);

            WorkflowHandle<String> run = conductor.start(() -> travelBookingInnerClass.bookTrip("Trip-1234"));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        } finally {
            client.shutdown();
        }
    }
}
