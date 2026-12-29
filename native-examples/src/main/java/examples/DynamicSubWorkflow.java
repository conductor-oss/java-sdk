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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.literal;

/**
 * A child workflow whose definition the code builds at run time.
 *
 * <pre>
 *   child(ref, definition, input, R.class)   a SUB_WORKFLOW that carries the definition built here.
 *                                            Nothing is registered: the server starts the child
 *                                            from the copy in the task, and the child shows as an
 *                                            execution of its own in the UI. The result is the
 *                                            child's output, read as R.
 *   literal(value)                           data placed in the definition, kept as text: the
 *                                            child does not evaluate a ${...} in it.
 * </pre>
 *
 * An order's fulfilment steps come from a rules table: a physical order is age-checked where the
 * law asks for it, reserved, packed and shipped; a digital one gets a licence by email. The
 * workflow asks the rules for the order's steps and builds a JSON workflow of them, which it runs
 * as a child. The definition is an ordinary JSON workflow:
 *
 * <ul>
 *   <li>each step's input maps the child's input ({@code ${workflow.input.orderId}}) or an earlier
 *       step's output ({@code ${reserve_stock.output.result}}), and the child's output maps the last
 *       step's; the SDK sends these mappings as written, for the child to evaluate;
 *   <li>the order's details go in as the child's input, which the SDK escapes, as any task input;
 *   <li>the customer's gift note is placed in the definition itself, so it goes in through {@code
 *       literal(...)}: a note that reads {@code ${...}} stays the customer's text.
 * </ul>
 *
 * <pre>
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:dynamicSubWorkflow
 * </pre>
 */
public class DynamicSubWorkflow {

    public record Order(String id, String customer, String country, List<String> items, boolean digital,
                        String giftNote) {}

    /** The child's output: what the last step delivered, and the steps the rules chose. */
    public record Fulfilled(String orderId, String delivery, List<String> steps) {}

    // ------------------------------------------------------------------ the rules

    @WorkerTask("fulfilment_rules")
    public List<String> rules(Order order) {
        if (order.digital()) {
            return List.of("issue_licence", "email_licence");
        }
        List<String> steps = new ArrayList<>();
        if (List.of("US", "JP").contains(order.country())) {
            steps.add("check_age");
        }
        steps.addAll(List.of("reserve_stock", "pack_order", "ship_order"));
        return steps;
    }

    // ------------------------------------------------------------------ the steps the child runs

    @WorkerTask("check_age")
    public String checkAge(String customer, String country) {
        return "age verified for " + customer + " in " + country;
    }

    @WorkerTask("reserve_stock")
    public String reserveStock(String orderId, List<String> items) {
        return "reservation-" + orderId + "-" + items.size();
    }

    @WorkerTask("pack_order")
    public String packOrder(String orderId, String reservation, String giftNote) {
        return "parcel-" + orderId + (giftNote.isEmpty() ? "" : " with note \"" + giftNote + "\"");
    }

    @WorkerTask("ship_order")
    public String shipOrder(String parcel, String country) {
        return "shipped " + parcel + " to " + country;
    }

    @WorkerTask("issue_licence")
    public String issueLicence(String orderId, List<String> items) {
        return "licence-" + orderId;
    }

    @WorkerTask("email_licence")
    public String emailLicence(String customer, String licence) {
        return licence + " emailed to " + customer;
    }

    // ------------------------------------------------------------------ the workflow

    @Workflow(name = "dynamic_sub_workflow")
    public Fulfilled fulfil(Order order) {
        List<String> steps = rules(order);

        // a JSON workflow of the order's steps
        WorkflowDef fulfilment = new WorkflowDef();
        fulfilment.setName("fulfil_" + (order.digital() ? "digital" : "physical") + "_order");
        fulfilment.setInputParameters(List.of("orderId", "customer", "country", "items"));
        for (String step : steps) {
            Map<String, Object> input = switch (step) {
                case "check_age" -> Map.of(
                        "customer", "${workflow.input.customer}",
                        "country", "${workflow.input.country}");
                case "reserve_stock", "issue_licence" -> Map.of(
                        "orderId", "${workflow.input.orderId}",
                        "items", "${workflow.input.items}");
                case "pack_order" -> Map.of(
                        "orderId", "${workflow.input.orderId}",
                        "reservation", "${reserve_stock.output.result}",
                        // data, not a mapping: the customer's words, kept as they wrote them
                        "giftNote", literal(order.giftNote()));
                case "ship_order" -> Map.of(
                        "parcel", "${pack_order.output.result}",
                        "country", "${workflow.input.country}");
                case "email_licence" -> Map.of(
                        "customer", "${workflow.input.customer}",
                        "licence", "${issue_licence.output.result}");
                default -> throw new IllegalArgumentException("no such fulfilment step: " + step);
            };
            WorkflowTask task = new WorkflowTask();
            task.setName(step);
            task.setTaskReferenceName(step);
            task.setType("SIMPLE");
            task.setInputParameters(input);
            fulfilment.getTasks().add(task);
        }
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("orderId", "${workflow.input.orderId}");
        output.put("delivery", "${" + steps.get(steps.size() - 1) + ".output.result}");
        output.put("steps", literal(steps));
        fulfilment.setOutputParameters(output);

        // run it as a child: its input is the order's details, escaped by the SDK as any task input
        Map<String, Object> input = Map.of(
                "orderId", order.id(),
                "customer", order.customer(),
                "country", order.country(),
                "items", order.items());
        return child("fulfilment", fulfilment, input, Fulfilled.class);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            // hosts the workflow, the rules and the steps the child runs
            conductor.host().workflows(DynamicSubWorkflow.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            DynamicSubWorkflow workflow = conductor.proxy(DynamicSubWorkflow.class);

            Order boots = new Order("A-100", "sam@example.com", "US", List.of("boots", "laces"), false,
                    "Happy birthday! Your code is ${SAM-2026}");
            Order ebook = new Order("A-101", "kim@example.com", "DE", List.of("ebook"), true, "");

            WorkflowHandle<Fulfilled> first = conductor.start(() -> workflow.fulfil(boots));
            WorkflowHandle<Fulfilled> second = conductor.start(() -> workflow.fulfil(ebook));
            System.out.println("physical: " + first.workflowId() + " " + first.result(Duration.ofSeconds(60)));
            System.out.println("digital:  " + second.workflowId() + " " + second.result(Duration.ofSeconds(60)));
        } finally {
            client.shutdown();
        }
    }
}
