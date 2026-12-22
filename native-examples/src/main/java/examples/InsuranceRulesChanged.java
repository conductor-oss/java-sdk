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

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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

    String apiUrl = System.getenv().getOrDefault("STUB_URL", "http://localhost:8765");

    public record RequestAssess(Integer amount, String id) {}
    public record RequestSettle(Integer amount, String id, String idempotencyKey) {}
    //static String baseurl = "http://localhost:8765";
    public record ClaimResult(String status, String settlementId) {}
    public record JobParams(int amount, String id, int version) {}

    @Variable private boolean inspectionDone;

///////
   @WorkerTask("assess")
   public JsonNode assess(RequestAssess request) {
        return http("assess").post(apiUrl + "/assess")
            .body(Map.of("amount", request.amount(), "id", request.id()))
            .asJson();
   }

   @WorkerTask("settle")
   public JsonNode settle(RequestAssess request, String idempotencyKey) {
        return http("settle").header("Idempotency-Key", idempotencyKey).post(apiUrl + "/settle")
            .body(Map.of("amount", request.amount(), "id", request.id()))
            .asJson();
   }   

   @Signal("inspection_done")
   public void inspectionDone() {
    inspectionDone = true;
   }
   
   @Workflow(name = "process_claim", version = 2)
   public ClaimResult processClaimV2(RequestAssess request) {
        JsonNode assessResult = assess(request);
        if (request.amount() > 10000) {
            JsonNode submission = JsonMapper.shared().valueToTree(List.of(request, assessResult));
            //chat with llm here in this case. result might be interesting to the human reviewer?
            llm("fraud_review").model("anthropic/claude-haiku-5-5")
            .prompt("Fraud Review, data=" + submission)
            .retries(2, Duration.ofSeconds(2));
        }
        awaitCondition(() -> inspectionDone, Duration.ofDays(21));
        JsonNode settleResult = settle( request, String.format("%s-settle", request.id()));
        return new ClaimResult("SETTLED", settleResult.get("id").asString());
    }

    @Workflow(name = "process_claim", version = 1)
    public ClaimResult processClaimV1(RequestAssess request) {
         assess(request); //result assess call is discarded in v1.
         awaitCondition(() -> inspectionDone, Duration.ofDays(21));
         JsonNode settleResult = settle( request, String.format("%s-settle", request.id()));
         return new ClaimResult("SETTLED", settleResult.get("id").asString());
     }

    private static JobParams getJobParams(String[] args) {
        if (args.length < 2 || args.length > 3) {
            throw new IllegalArgumentException(
                    "usage: InsuranceRulesChanged <amount> <id> [version]   (version defaults to 1)");
        }
        int amount = parseIntArg("amount", args[0]);
        String id = args[1];
        int version = args.length == 3 ? parseIntArg("version", args[2]) : 1;
        return new JobParams(amount, id, version);
    }
    
    private static int parseIntArg(String name, String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a whole number, got '" + value + "'", e);
        }
    }    

    public static void main(String[] args) throws Exception {
        ConductorClient client = ConductorClient.fromEnvironment();

        JobParams jp = getJobParams(args);

        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(InsuranceRulesChanged.class).init();

            InsuranceRulesChanged vinsu = conductor.workflowStub(InsuranceRulesChanged.class);
            RequestAssess ra = new RequestAssess(jp.amount(), jp.id());
            WorkflowHandle<ClaimResult> run = null;
            if (jp.version == 1) {
                run = conductor.start(() -> vinsu.processClaimV2(ra));
            } else if (jp.version == 2) {
                run = conductor.start(() -> vinsu.processClaimV1(ra));
            } else {
                throw new Exception("unsupported wf version: " + jp.version());
            }

            System.out.println("execution: " + run.workflowId());
            System.out.println("settlement id: " + run.result(Duration.ofSeconds(30)).settlementId);
        } finally {
            client.shutdown();
        }
    }
}