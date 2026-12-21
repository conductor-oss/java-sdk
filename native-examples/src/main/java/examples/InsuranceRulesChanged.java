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
import java.util.Map;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.LlmCall;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import tools.jackson.databind.JsonNode;

import static org.conductoross.conductor.sdk.Conductor.*;

public class InsuranceRulesChanged {

    // @workflow(name="claim", version=2)
    // def claim_v2(ctx, c):
    //     a = ctx.http.post(ASSESS, c)
    //     if c.amount > 10_000:
    //         ctx.llm.chat("Fraud review", data=[c, a])        # new in v2
    //     ctx.wait_signal("inspection_done", timeout=days(21))
    //     s = ctx.http.post(SETTLE, c, idempotency_key=f"{c.id}-settle")
    //     return {"status": "SETTLED", "settlement": s.id}

//     if self.path.startswith("/claims/assess"):
    //     problems = claim_problems(req)
    //     if problems:
    //         self._send(400, {"error": "; ".join(problems)})
    //         return
    //     self._send(200, {"claimId": req["id"], "covered": True, "deductible": DEDUCTIBLE,
    //                      "approvedAmount": max(req["amount"] - DEDUCTIBLE, 0)})
    //     return
//     if self.path.startswith("/claims/settle"):
    //     key = self.headers.get("Idempotency-Key")
    //     problems = claim_problems(req) + ([] if key else ["the Idempotency-Key header is missing"])
    //     if problems:
    //         self._send(400, {"error": "; ".join(problems)})
    //         return
    //     with LOCK:
    //         settlement = SETTLEMENTS.get(key)
    //         repeated = settlement is not None
    //         if not repeated:
    //             settlement = {"id": f"SET-{len(SETTLEMENTS) + 1}", "claimId": req["id"],
    //                           "amount": max(req["amount"] - DEDUCTIBLE, 0)}
    //             SETTLEMENTS[key] = settlement
    //     self._send(200 if repeated else 201, settlement)    

    public record RequestAssess(Integer amount, String id) {}
    public record RequestSettle(Integer amount, String id, String idempotencyKey) {}
    //static String baseurl = "http://localhost:8765";
    String apiUrl = System.getenv().getOrDefault("STUB_URL", "http://localhost:8765");

    @Workflow(name = "assess")
    public JsonNode assess(RequestAssess request) {
        // POST the claim and get JSON response
        JsonNode asessedClaim = http("assess").post(apiUrl + "/assess")
                .body(Map.of("amount", request.amount(), "id", request.id()))
                .asJson();

        return asessedClaim;
    }

    @Workflow(name = "settle")
    public JsonNode settle(RequestSettle request) {
        JsonNode settledClaim = http("settle").post(apiUrl + "/settle")
            .body(Map.of("amount", request.amount(), "id", request.id(), "idempotencyKey", request.idempotencyKey()))
            .asJson();

        return settledClaim;
    }

    
        // POST with a header and a JSON body, the response as JSON
        JsonNode shipment = http("create_shipment").post(request.apiUrl() + "/shipments")
                .header("X-Request-Id", workflowId())
                .body(Map.of("orderId", order.id(), "items", order.items()))
                .asJson();


    public static void main(String[] args) throws Exception {
        ConductorClient client = ConductorClient.fromEnvironment();

        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(CallForms.class).init();
            Duration t = Duration.ofMinutes(2);
            WorkflowHandle<String> main = conductor.start(CallForms::run, "in");
            System.out.println("PROOF cf_main " + main.workflowId() + " -> " + main.result(t));
            WorkflowHandle<String> byLambda = conductor.start((CallForms w, String s) -> w.run(s), "in2");
            System.out.println("PROOF start(lambda) " + byLambda.workflowId() + " -> " + byLambda.result(t));
            WorkflowHandle<Void> v = conductor.start(CallForms::runVoid, "v1");
            v.result(t);
            System.out.println("PROOF start(void) " + v.workflowId());
            conductor.execute(CallForms::runVoid, "v2", t);
            System.out.println("PROOF execute(void) done");
            WorkflowHandle<Void> nv = conductor.newExecution(CallForms::runVoid).correlationId("cf-void").start("v3");
            nv.result(t);
            System.out.println("PROOF newExecution(void) " + nv.workflowId());
            System.out.println("PROOF search(void) " + conductor.search(CallForms::runVoid).correlationId("cf-void").limit(1).list().size());
            WorkflowHandle<Void> attached = conductor.attach(CallForms::runVoid, nv.workflowId());
            System.out.println("PROOF attach(void) " + attached.workflowId());
            System.out.println("PROOF Tool.of(void) " + LlmCall.Tool.of(CallForms::process, "process an item").name());
            System.out.println("PROOF Tool.of(lambda) " + LlmCall.Tool.of((CallForms w, String s) -> w.label(s), "label").name());
        }
    }
}