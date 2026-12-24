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
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.doWhile;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.forEach;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.switchOn;

/**
 * The durable operators: each is a Conductor operator you can see in the execution.
 *
 * <pre>
 *   forEach(name, items, task)      a DO_WHILE the server runs, one task per item
 *   switchOn(name, value)           a SWITCH, every case shown, the taken one run
 *   doWhile(name, body, condition)  a DO_WHILE whose body is code, one iteration per pass
 *   async + join                    a FORK and a JOIN that waits for the lanes
 *   fanOut(name, items, f)          a branch per item, then a JOIN
 * </pre>
 *
 * <pre>
 * CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:durableOperators
 * </pre>
 */
public class DurableOperators {

    @WorkerTask("do_pack")
    public String pack(String item) {
        return "packed " + item;
    }

    @WorkerTask("do_ship")
    public String ship(String carrier, String orderId) {
        return orderId + " by " + carrier;
    }

    @WorkerTask("do_label")
    public String label(String parcel) {
        return "label for " + parcel;
    }

    @WorkerTask("do_receipt")
    public String receipt(String item) {
        return "receipt for " + item;
    }

    @Workflow(name = "durable_operators", version = 1)
    public String run(String orderId, List<String> items, boolean express) {
        // forEach: a DO_WHILE on the server, one do_pack per item
        List<String> packed = forEach("pack_each", items, this::pack);

        // switchOn: a SWITCH named delivery
        String shipped = switchOn("delivery", express ? "express" : "standard")
                .when("express", () -> ship("courier", orderId))
                .otherwise(() -> ship("post", orderId))
                .get();

        // doWhile: a DO_WHILE named waves, three iterations; in each, two lanes and a join that waits for both
        List<String> labels = new ArrayList<>();
        doWhile("waves", () -> {
            int wave = labels.size() / 2 + 1;
            Future<String> front = async(() -> label(orderId + "-front-" + wave));
            Future<String> back = async(() -> {
                sleep(Duration.ofSeconds(3));
                return label(orderId + "-back-" + wave);
            });
            join(front, back);
            labels.add(front.resultNow());
            labels.add(back.resultNow());
        }, () -> labels.size() < 6);

        // doWhile with lanes joined after it: the join waits for the lanes of every pass
        List<Future<String>> late = new ArrayList<>();
        doWhile("late_labels", () -> {
            int n = late.size() + 1;
            late.add(async(() -> {
                sleep(Duration.ofSeconds(5));
                return label(orderId + "-late-" + n);
            }));
        }, () -> late.size() < 2);
        join(late);

        // fanOut: a branch per item, then a JOIN
        List<String> receipts = fanOut("receipts", items, this::receipt);

        return packed.size() + " packed, " + shipped + ", " + labels.size() + " labels, " + late.size()
                + " late labels, " + receipts.size() + " receipts";
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(DurableOperators.class).startHosting();
            DurableOperators orders = conductor.proxy(DurableOperators.class, Duration.ofMinutes(2));

            WorkflowHandle<String> handle =
                    conductor.start(() -> orders.run("order-2", List.of("tv", "phone", "sofa"), true));
            System.out.println("started: " + handle.workflowId());
            System.out.println("result: " + handle.result(Duration.ofMinutes(2)));
        } finally {
            client.shutdown();
        }
    }
}
