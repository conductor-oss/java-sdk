package examples.deterministic;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;
import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

public class MoneyTransferTasks {

    @WorkerTask(value = "withdraw")
    public String withdraw(BigDecimal amount, String fromAccount) {
        System.out.println("withdraw " + amount);
        return UUID.randomUUID().toString();
    }

    @WorkerTask(value = "deposit")
    public String deposit(BigDecimal amount, String toAccount) {
        System.out.println("deposit " + amount);
        return UUID.randomUUID().toString();
    }
}
