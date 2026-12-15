package examples.deterministic;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;
import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

public class MoneyTransfer {

    private final MoneyTransferTasks tasks;

    public MoneyTransfer(MoneyTransferTasks tasks) {
        this.tasks = tasks;
    }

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

    @Workflow(name = "money_transfer", version = 1)
    public String transferMoney(String fromAccount, String toAccount, BigDecimal amount) {
        String txnId = UUID.randomUUID().toString();
        String withdrawTxn = tasks.withdraw(amount, fromAccount);
        if(true) {
            System.exit(1);
        }
        String depositTxn = tasks.deposit(amount, fromAccount);
        return txnId;
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        MoneyTransfer wf = new MoneyTransfer(new MoneyTransferTasks());
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(MoneyTransfer.class).tasks(wf).start();
            //conductor.start(wf.transferMoney("from", "to", BigDecimal.ONE));
            WorkflowHandle<String> handle = conductor.start(MoneyTransfer::transferMoney, "from", "to", BigDecimal.ONE);
            String result = handle.result(Duration.ofSeconds(1));
            System.out.printf("result: " + result);
        } finally {
            client.shutdown();
        }
    }
}
