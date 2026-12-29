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

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Moves money between two accounts: a withdrawal, then a deposit. If the process stops between
 * the two, the execution goes on with the deposit when a worker is back.
 *
 * <p>One class has the workflow and its tasks, and the workflow calls the tasks directly.
 *
 * <p>{@link #main} starts it in two ways, both by calling the workflow's method on a stub: a call
 * that waits for the result, and {@code conductor.start(() -> ...)}, which returns a handle at once.
 */
public class MoneyTransfer {

    @WorkerTask("withdraw")
    public String withdraw(BigDecimal amount, String fromAccount, String txnId) {
        System.out.println("withdraw %s from %s, txId: %s".formatted(amount, fromAccount, txnId));
        return UUID.randomUUID().toString();
    }

    @WorkerTask("deposit")
    public String deposit(BigDecimal amount, String toAccount, String txnId) {
        System.out.println("deposit %s to %s, txId: %s".formatted(amount, toAccount, txnId));
        return UUID.randomUUID().toString();
    }

    @Workflow(name = "money_transfer", version = 1)
    public String transferMoney(String fromAccount, String toAccount, BigDecimal amount) {

        // recorded the first time, so that a replay gets the same id
        String txnId = Conductor.once("txnId", () -> UUID.randomUUID().toString());

        String wId = withdraw(amount, fromAccount, txnId);
        String dId = deposit(amount, toAccount, txnId);
        return wId + ":" + dId;
    }

    public static void main(String[] args) throws Exception {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            // hosts the workflow and its tasks in this process
            conductor.host().workflows(MoneyTransfer.class).startHosting();

            // a stub, not new MoneyTransfer(...), whose methods would run here without Conductor
            MoneyTransfer transfers = conductor.proxy(MoneyTransfer.class, Duration.ofMinutes(1));

            // starts the workflow and returns its handle at once, for one that runs long
            WorkflowHandle<String> handle =
                    conductor.start(() -> transfers.transferMoney("from", "to", BigDecimal.TEN));

            System.out.println("started: " + handle.workflowId());
            System.out.println("transferred: " + handle.result(Duration.ofMinutes(1)));

        } finally {
            client.shutdown();
        }
    }
}
