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
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import orders.Orders.AddressChange;
import orders.Orders.OrderRequest;
import orders.Orders.OrderResult;

import static org.assertj.core.api.Assertions.assertThat;

/** The whole service against an in-memory server: no Conductor server is needed. */
@DirtiesContext // stops the workers before the server
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OrderWorkflowTest {

    /** The environment needs a workflow of its own to start; the service hosts the others. */
    static class Placeholder {
        @Workflow(name = "test_placeholder")
        public void run() {}
    }

    private static final DurableTestEnvironment SERVER =
            DurableTestEnvironment.inMemoryServer().workflows(Placeholder.class);

    /** The URL, and not a client bean: the starter makes every client of it, so none reaches a real server. */
    @DynamicPropertySource
    static void server(DynamicPropertyRegistry properties) {
        properties.add("conductor.client.root-uri", () -> SERVER.conductor().client().getBasePath());
    }

    @AfterAll
    static void stop() {
        SERVER.close();
    }

    @Autowired
    private OrderWorkflow orders;

    @Autowired
    private Conductor conductor;

    @Autowired
    private TestRestTemplate http;

    @Test
    void aCallOfTheInjectedWorkflowRunsItOnConductor() {
        OrderResult result = orders.process(new OrderRequest("book", 2, "1 Main St"));
        assertThat(result.amount()).isEqualTo(25);
        assertThat(result.tracking()).startsWith("trk-");
    }

    @Test
    void anOrderOfAHundredOrMoreIsShippedInsured() {
        OrderResult result = conductor.start(() -> orders.process(new OrderRequest("book", 10, "1 Main St")))
                .result(Duration.ofSeconds(20));
        assertThat(result.tracking()).startsWith("ins-");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theControllerStartsAnOrderAndWaitsForOne() {
        Map<String, Object> started = http.postForObject("/orders", new OrderRequest("pen", 4, "1 Main St"), Map.class);
        String id = (String) started.get("workflowId");
        assertThat(conductor.attach(OrderWorkflow::process, id).result(Duration.ofSeconds(20)).amount()).isEqualTo(5);

        Map<String, Object> waited = http.postForObject("/orders/wait", new OrderRequest("pen", 4, "1 Main St"), Map.class);
        assertThat(waited).containsEntry("status", "COMPLETED");
        assertThat((Map<String, Object>) waited.get("result")).containsEntry("amount", 5.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void anOrderWithoutAnAddressWaitsUntilTheEndpointGivesIt() {
        String id = (String) http.postForObject("/orders", new OrderRequest("book", 1, null), Map.class).get("workflowId");
        await(() -> "waiting for an address".equals(state(id).get("stage")));
        assertThat(state(id).get("address")).isNull();
        assertThat(http.getForObject("/orders/" + id + "/stage", String.class)).isEqualTo("waiting for an address");

        assertThat(change(id, "").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(state(id)).containsEntry("stage", "waiting for an address");

        ResponseEntity<Map> changed = change(id, "2 Side St");
        assertThat(changed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((Map<String, Object>) changed.getBody()).containsEntry("address", "2 Side St");

        OrderResult result = conductor.attach(OrderWorkflow::process, id).result(Duration.ofSeconds(20));
        assertThat(result.address()).isEqualTo("2 Side St");
        assertThat(state(id)).containsEntry("stage", "shipped").containsEntry("address", "2 Side St");

        assertThat(http.getForObject("/orders/" + id + "/stage", String.class)).isEqualTo("shipped");

        ResponseEntity<Map> late = change(id, "3 Late St");
        assertThat(late.getStatusCode().is4xxClientError()).as(late.toString()).isTrue();
        assertThat(state(id)).containsEntry("address", "2 Side St");
    }

    @Test
    void ordersAreFoundByStageAndStatusAndManagedByTheirId() {
        String id = (String) http.postForObject("/orders", new OrderRequest("pen", 1, null), Map.class).get("workflowId");
        await(() -> "waiting for an address".equals(state(id).get("stage")));
        assertThat(search("stage=waiting for an address&status=RUNNING")).containsExactly(id);

        assertThat(post(id, "pause").getBody()).containsEntry("status", "PAUSED");
        assertThat(search("status=PAUSED")).containsExactly(id);
        assertThat(post(id, "restart").getStatusCode()).isEqualTo(HttpStatus.CONFLICT); // it has not ended
        assertThat(post(id, "retry").getStatusCode().is4xxClientError()).isTrue(); // it has not failed
        post(id, "resume");

        change(id, "2 Side St");
        conductor.attach(OrderWorkflow::process, id).result(Duration.ofSeconds(20));
        assertThat(search("stage=shipped&limit=1")).hasSize(1);
        assertThat(post(id, "rerun?from=nope").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        post(id, "restart");
        await(() -> "waiting for an address".equals(state(id).get("stage")));
        assertThat(post(id, "terminate?reason=changed my mind").getBody()).containsEntry("status", "TERMINATED");
        assertThat(http.getForEntity("/orders/nope", Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private ResponseEntity<Map> post(String id, String action) {
        return http.postForEntity("/orders/" + id + "/" + action, null, Map.class);
    }

    private List<Object> search(String query) {
        return Stream.of(http.getForObject("/orders/search?" + query, Map[].class)).map(o -> o.get("workflowId")).toList();
    }

    private ResponseEntity<Map> change(String id, String address) {
        return http.exchange("/orders/" + id + "/address", HttpMethod.PUT,
                new HttpEntity<>(new AddressChange(address)), Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> state(String id) {
        return (Map<String, Object>) http.getForObject("/orders/" + id, Map.class).get("state");
    }

    private static void await(BooleanSupplier condition) {
        long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out").isLessThan(until);
            Thread.onSpinWait();
        }
    }
}
