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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.WorkflowSearch;
import org.conductoross.conductor.sdk.WorkflowTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.common.run.Workflow.WorkflowStatus;

import orders.Orders.AddressChange;
import orders.Orders.OrderRequest;
import orders.Orders.OrderResult;
import orders.Orders.OrderState;

/**
 * Starts executions by calling the injected workflow, which is a stub, and reads them back through
 * the {@code Conductor} bean.
 */
@RestController
@RequestMapping("/orders")
public class OrderController {

    private static final int MAX_SEARCHED = 200;

    private final Conductor conductor;
    private final OrderWorkflow orders;

    public OrderController(Conductor conductor, OrderWorkflow orders) {
        this.conductor = conductor;
        this.orders = orders;
    }

    /** Starts the workflow and returns at once, with the id to ask for the result by. */
    @PostMapping
    public Map<String, Object> create(@RequestBody OrderRequest order) {
        WorkflowHandle<OrderResult> run = conductor.start(() -> orders.process(order));
        return view(run);
    }

    /**
     * Starts the workflow and waits for its result. An order that takes longer than {@code
     * conductor.workflows.call-timeout} goes on, and is answered as {@link #create} answers it.
     */
    @PostMapping("/wait")
    public Map<String, Object> createAndWait(@RequestBody OrderRequest order) {
        try {
            return Map.of("status", WorkflowStatus.COMPLETED, "result", orders.process(order));
        } catch (WorkflowTimeoutException e) {
            return get(e.getWorkflowId());
        }
    }

    /** The {@code stage} variable of an order, running or finished. */
    @GetMapping("/{workflowId}/stage")
    public String stage(@PathVariable String workflowId) {
        return conductor.attach(OrderWorkflow::process, workflowId).query(OrderWorkflow::state).stage();
    }

    /**
     * The newest orders, up to {@code limit}, with a status and in a stage when they are given.
     *
     * <p>The server finds the orders with the status. It has no index of variables, so the stage is
     * read here, from one order after another, in at most the {@value #MAX_SEARCHED} newest: give a
     * status too, {@code ?status=RUNNING&stage=waiting for an address}, to look at fewer.
     */
    @GetMapping("/search")
    public List<Map<String, Object>> search(@RequestParam(required = false) String stage,
                                            @RequestParam(required = false) WorkflowStatus status,
                                            @RequestParam(defaultValue = "20") int limit) {
        WorkflowSearch<OrderResult> search = conductor.search(OrderWorkflow::process)
                .limit(stage == null ? limit : MAX_SEARCHED);
        if (status != null) {
            search.status(status);
        }
        return search.list().stream()
                .filter(order -> stage == null || stage.equals(order.query(OrderWorkflow::state).stage()))
                .limit(limit)
                .map(OrderController::view)
                .toList();
    }

    /** Stops an order from going on, until {@link #resume}. */
    @PostMapping("/{workflowId}/pause")
    public Map<String, Object> pause(@PathVariable String workflowId) {
        WorkflowHandle<OrderResult> order = conductor.attach(OrderWorkflow::process, workflowId);
        order.pause();
        return view(order);
    }

    @PostMapping("/{workflowId}/resume")
    public Map<String, Object> resume(@PathVariable String workflowId) {
        WorkflowHandle<OrderResult> order = conductor.attach(OrderWorkflow::process, workflowId);
        order.resume();
        return view(order);
    }

    /** Ends a running order for good, with the reason. */
    @PostMapping("/{workflowId}/terminate")
    public Map<String, Object> terminate(@PathVariable String workflowId,
                                         @RequestParam(defaultValue = "cancelled") String reason) {
        WorkflowHandle<OrderResult> order = conductor.attach(OrderWorkflow::process, workflowId);
        order.terminate(reason);
        return view(order);
    }

    /** Gives a failed order another try, from the task that failed. */
    @PostMapping("/{workflowId}/retry")
    public Map<String, Object> retry(@PathVariable String workflowId) {
        WorkflowHandle<OrderResult> order = conductor.attach(OrderWorkflow::process, workflowId);
        order.retry();
        return view(order);
    }

    /** Runs an order that has ended again, from the start. */
    @PostMapping("/{workflowId}/restart")
    public Map<String, Object> restart(@PathVariable String workflowId) {
        WorkflowHandle<OrderResult> order = conductor.attach(OrderWorkflow::process, workflowId);
        order.restart();
        return view(order);
    }

    /** Runs an order that has ended again from one task, {@code spring_order_charge} for instance. */
    @PostMapping("/{workflowId}/rerun")
    public Map<String, Object> rerun(@PathVariable String workflowId, @RequestParam String from) {
        WorkflowHandle<OrderResult> order = conductor.attach(OrderWorkflow::process, workflowId);
        order.rerunFrom(from);
        return view(order);
    }

    @GetMapping("/{workflowId}")
    public Map<String, Object> get(@PathVariable String workflowId) {
        return view(conductor.attach(OrderWorkflow::process, workflowId));
    }

    /**
     * Changes the address, a variable of the running workflow, and answers with the order's new
     * state. An order that waits for its address goes on. 409 when the workflow refuses the change.
     */
    @PutMapping("/{workflowId}/address")
    public OrderState changeAddress(@PathVariable String workflowId, @RequestBody AddressChange change) {
        try {
            return conductor.attach(OrderWorkflow::process, workflowId)
                    .update(OrderWorkflow::changeAddress, change.address());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage(), e);
        }
    }

    /** What the Conductor server refused: 404 for no such order, 409 for one that has ended, or has not. */
    @ExceptionHandler
    ResponseEntity<Map<String, Object>> refused(ConductorClientException e) {
        int status = e.getStatus() >= 400 ? e.getStatus() : 502; // no answer from the server
        return ResponseEntity.status(status).body(Map.of("status", status, "message", String.valueOf(e.getMessage())));
    }

    /** A task to rerun from that the order does not have. */
    @ExceptionHandler
    ResponseEntity<Map<String, Object>> refused(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("status", 400, "message", String.valueOf(e.getMessage())));
    }

    private static Map<String, Object> view(WorkflowHandle<OrderResult> run) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("workflowId", run.workflowId());
        WorkflowStatus status = run.status();
        view.put("status", status);
        view.put("state", run.query(OrderWorkflow::state));
        if (status == WorkflowStatus.COMPLETED) {
            view.put("result", run.result(Duration.ofSeconds(5)));
        }
        return view;
    }
}
