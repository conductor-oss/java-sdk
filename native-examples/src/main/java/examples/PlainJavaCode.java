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
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.sleep;

/**
 * Plain Java control flow is code: an {@code if}, a {@code switch}, a {@code for} loop with
 * {@code continue} and {@code break} decide which tasks the code calls, and the execution shows
 * just those tasks, in the order they ran. No SWITCH and no DO_WHILE: for those, use
 * {@code switchOn}, {@code forEach}, {@code doWhile} (see DurableOperators).
 *
 * <pre>
 * CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:plainJavaCode
 * </pre>
 *
 * Expected tasks: pj_check, pj_pack_large (big-tv), pj_pack (phone), pj_pack_large (big-sofa),
 * then the loop stops at "last" after packing it: pj_pack (last); then pj_ship, sleep, pj_notify.
 */
public class PlainJavaCode {

    @WorkerTask("pj_check")
    public String check(String orderId) {
        return "checked " + orderId;
    }

    @WorkerTask("pj_pack")
    public String pack(String item) {
        return "packed " + item;
    }

    @WorkerTask("pj_pack_large")
    public String packLarge(String item) {
        return "crated " + item;
    }

    @WorkerTask("pj_ship")
    public String ship(String carrier, String orderId) {
        return orderId + " by " + carrier;
    }

    @WorkerTask("pj_notify_store")
    public String notifyStore(String orderId) {
        return "store told of " + orderId;
    }

    @WorkerTask("pj_notify")
    public String notifyCustomer(String orderId) {
        return "customer told of " + orderId;
    }

    @Workflow(name = "plain_java_code", version = 1)
    public String run(String orderId, List<String> items, String shipping) {
        check(orderId);

        for (String item : items) {
            if (item.startsWith("skip")) {
                continue; // nothing to pack
            }
            if (item.startsWith("big")) {
                packLarge(item);
            } else {
                pack(item);
            }
            if (item.equals("last")) {
                break; // what comes after is not packed
            }
        }

        switch (shipping) {
            case "express" -> ship("courier", orderId);
            case "pickup" -> notifyStore(orderId);
            default -> ship("post", orderId);
        }

        sleep(Duration.ofSeconds(10)); // time to look at it running
        return notifyCustomer(orderId);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(PlainJavaCode.class).startHosting();
            PlainJavaCode orders = conductor.proxy(PlainJavaCode.class, Duration.ofMinutes(1));

            WorkflowHandle<String> handle = conductor.start(() -> orders.run("order-1",
                    List.of("big-tv", "skip-cable", "phone", "big-sofa", "last", "never-packed"), "express"));
            System.out.println("started: " + handle.workflowId());
            System.out.println("result: " + handle.result(Duration.ofMinutes(1)));
        } finally {
            client.shutdown();
        }
    }
}
