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
package orders;

import java.time.Duration;
import java.util.UUID;

import org.conductoross.conductor.sdk.Query;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.springframework.stereotype.Component;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import orders.Orders.OrderRequest;
import orders.Orders.OrderResult;
import orders.Orders.OrderState;
import orders.Orders.Receipt;
import orders.Orders.Reservation;

import static org.conductoross.conductor.sdk.Conductor.awaitCondition;

/**
 * The workflow and its tasks, in one bean with its dependencies injected.
 *
 * <p>{@link #process} calls the tasks directly. Each call schedules the task, to run on whichever
 * instance of this service polls it, and waits for its result. To continue after each one the
 * method is replayed against the recorded tasks, and a replayed call returns the recorded result.
 * Its ifs, switches and loops are plain Java.
 *
 * <p>The {@code @Variable} fields are the order's state. They are saved with the execution each time
 * it pauses, shown as its variables in the UI, and restored wherever it continues, on any instance
 * and after a restart. Other fields, like {@code catalog}, are not saved. The state changes in two
 * ways: {@link #process} assigns the fields, and a caller sends the running execution an {@code
 * @Update}, as {@link #changeAddress}. The two never run at the same time, so no locks are needed.
 *
 * <p>Where this class is injected, as in {@link OrderController}, it is as a stub: calling {@code
 * process} starts an execution.
 */
@Component
public class OrderWorkflow {

    private final Catalog catalog;

    @Variable
    private String stage = "new";

    @Variable
    private String address;

    public OrderWorkflow(Catalog catalog) {
        this.catalog = catalog;
    }

    @Workflow(name = "spring_order", version = 1)
    public OrderResult process(OrderRequest order) {
        address = order.address();
        Reservation reservation = reserve(order);

        if (address == null) {
            stage = "waiting for an address";
            // nothing is held while it waits: changeAddress makes the condition true
            if (!awaitCondition(() -> address != null, Duration.ofDays(1))) {
                throw new WorkflowFailedException("no address was given within a day");
            }
        }

        stage = "charging";
        Receipt receipt = charge(reservation);

        stage = "shipping"; // from here the address is fixed
        // A plain if: its arms call tasks, so the execution shows it as a SWITCH (if_amount) with
        // both arms and the one taken; the arm not taken shows the task it would have called.
        String tracking;
        if (receipt.amount() >= 100) {
            tracking = shipInsured(reservation, address, receipt.amount());
        } else {
            tracking = ship(reservation, address);
        }
        stage = "shipped";
        return new OrderResult(reservation.id(), receipt.id(), receipt.amount(), tracking, address);
    }

    /**
     * Changes the address of a running order and answers with its new state. An exception goes to
     * the caller: the variables stay as they were, and the order goes on.
     */
    @Update("change_address")
    public OrderState changeAddress(String newAddress) {
        if (newAddress == null || newAddress.isBlank()) {
            throw new IllegalArgumentException("the address is empty");
        }
        if (stage.equals("shipping") || stage.equals("shipped")) {
            throw new IllegalStateException("the order is " + stage + " to " + address);
        }
        address = newAddress;
        return state();
    }

    /** Reads the state, of a finished order too. It runs in the caller and changes nothing. */
    @Query("state")
    public OrderState state() {
        return new OrderState(stage, address);
    }

    @WorkerTask("spring_order_reserve")
    public Reservation reserve(OrderRequest order) {
        return new Reservation("res-" + UUID.randomUUID(), order.item(), order.quantity());
    }

    @WorkerTask(value = "spring_order_charge", retryCount = 5, retryDelaySeconds = 2)
    public Receipt charge(Reservation reservation) {
        return new Receipt("rcpt-" + UUID.randomUUID(), catalog.price(reservation.item()) * reservation.quantity());
    }

    @WorkerTask("spring_order_ship")
    public String ship(Reservation reservation, String address) {
        return "trk-" + reservation.id().substring(4, 12);
    }

    @WorkerTask("spring_order_ship_insured")
    public String shipInsured(Reservation reservation, String address, double insuredValue) {
        return "ins-" + reservation.id().substring(4, 12);
    }
}
