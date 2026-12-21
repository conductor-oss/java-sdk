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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Query;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.MetadataClient;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.run.Workflow.WorkflowStatus;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Bulk customer data migration: move every customer record from a legacy CRM to a new one, in
 * batches, and survive a crash in the middle.
 *
 * <pre>
 *   while (page has rows)            a plain Java loop: one pass per batch
 *     read_legacy(cursor, size)      a worker reads the next batch from the legacy CRM
 *     load_new(key, rows)            a worker loads it into the new CRM, with an idempotency key,
 *                                    at most 10 requests a second; a failed load is retried 6 times
 * </pre>
 *
 * <p>The crash: start this program, watch the counter, and {@code kill -9} it part way. That stops
 * the workflow code and both workers at once. Start it again: it finds the execution that is still
 * running and goes on from the batch it was on. The batches already loaded are not read or loaded
 * again, because their results are on the server. The one batch that was in flight may be sent
 * twice, so it carries a key the new CRM uses to recognise a repeat. There is no checkpoint file:
 * the execution is the checkpoint.
 *
 * <p>Each batch adds two tasks to the execution, and the server caps the tasks of one execution
 * (5000 by default), so 500 batches fit. For a much longer run, migrate a range of batches in a
 * child workflow ({@code Conductor.child}) and loop over the ranges here.
 *
 * <p>The two CRMs are stand-ins. The legacy one makes up its records; the new one is a folder with
 * a file per batch, so what it holds outlives this process and can be counted afterwards.
 *
 * <pre>
 *   MIGRATION_RECORDS   how many records the legacy CRM holds (default 50000)
 *   MIGRATION_DIR       the new CRM's folder (default: bulk-migration in the temp folder)
 *   MIGRATION_CRASH_AT  a batch number: this process dies the moment the new CRM has stored that
 *                       batch, before the server hears of it, so the batch is sent again on restart
 *   MIGRATION_REJECT_EVERY  the new CRM answers every Nth request with "429 too many requests"
 *
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api MIGRATION_CRASH_AT=212 ./gradlew :native-examples:bulkMigration
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:bulkMigration
 * </pre>
 */
public class BulkMigration {

    static final String JOB = "crm-migration";
    static final int BATCH_SIZE = 100;
    static final int RECORDS = Integer.parseInt(System.getenv().getOrDefault("MIGRATION_RECORDS", "50000"));
    static final Path NEW_CRM = Path.of(System.getenv().getOrDefault("MIGRATION_DIR",
            Path.of(System.getProperty("java.io.tmpdir"), "bulk-migration").toString()));

    static final int CRASH_AT = Integer.parseInt(System.getenv().getOrDefault("MIGRATION_CRASH_AT", "-1"));
    static final int REJECT_EVERY = Integer.parseInt(System.getenv().getOrDefault("MIGRATION_REJECT_EVERY", "0"));

    /** One batch from the legacy CRM: its rows, the key that names it, and where the next one starts. */
    public record Page(String id, List<String> rows, int next) {}

    public record Result(String status, int records, int batches) {}

    // kept on the execution, so a progress query works from any process, also after a restart
    @Variable private int loaded;
    @Variable private int batches;

    /** When the load worker may send its next request (a time of this process, not kept). */
    private static long nextRequestAt;

    private static int requests;

    @Query
    public String progress() {
        return loaded + " records in " + batches + " batches";
    }

    // ------------------------------------------------------------------ the workers

    /** The legacy CRM: records {@code cust-00000} onwards, {@code size} at a time from {@code cursor}. */
    @WorkerTask(value = "read_legacy", responseTimeoutSeconds = 10)
    public Page readLegacy(int cursor, int size) {
        List<String> rows = new ArrayList<>();
        for (int i = cursor; i < Math.min(cursor + size, RECORDS); i++) {
            rows.add(String.format("cust-%05d", i));
        }
        return new Page("batch-" + cursor / size, rows, cursor + rows.size());
    }

    /**
     * The new CRM's bulk load. A request with a key it has already stored changes nothing, so a
     * batch sent twice is loaded once. The worker spaces its requests 100 ms apart, which keeps this
     * process under the CRM's 10 requests a second on any server; the task definition carries the
     * same limit for the servers that enforce one, see {@link #loadNewDefinition()}.
     */
    @WorkerTask(value = "load_new", responseTimeoutSeconds = 10)
    public synchronized String loadNew(String key, List<String> rows) {
        try {
            long wait = nextRequestAt - System.nanoTime();
            if (wait > 0) {
                Thread.sleep(Duration.ofNanos(wait));
            }
            nextRequestAt = System.nanoTime() + Duration.ofMillis(100).toNanos();
            Files.createDirectories(NEW_CRM);
            if (REJECT_EVERY > 0 && ++requests % REJECT_EVERY == 0) {
                log("rejected.log", key);
                throw new IllegalStateException("429 too many requests"); // the task fails and is retried
            }
            log("requests.log", key);
            Path stored = NEW_CRM.resolve(key + ".rows");
            if (Files.exists(stored)) {
                return "already loaded";
            }
            // written whole or not at all: a kill half way leaves no batch behind
            Path draft = NEW_CRM.resolve(key + ".draft");
            Files.write(draft, rows);
            Files.move(draft, stored, StandardCopyOption.ATOMIC_MOVE);
            if (key.equals("batch-" + CRASH_AT)) {
                System.out.println("crash     " + key + " is stored, the server has not heard: dying now");
                Runtime.getRuntime().halt(137); // what kill -9 does, at the worst moment
            }
            return "loaded";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted before the load was sent", e);
        }
    }

    private static void log(String file, String key) throws IOException {
        Files.writeString(NEW_CRM.resolve(file), key + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /**
     * A failed load is tried 6 more times, a second apart, and at most 10 loads start per second.
     * The server applies the rate limit when its queues are on Redis; a server on SQLite, Postgres
     * or MySQL ignores it, which is why the worker also paces itself.
     */
    static TaskDef loadNewDefinition() {
        TaskDef def = new TaskDef("load_new");
        def.setDescription("Bulk load into the new CRM");
        def.setOwnerEmail("migration@example.com");
        def.setRateLimitPerFrequency(10);
        def.setRateLimitFrequencyInSeconds(1);
        def.setRetryCount(6);
        def.setRetryDelaySeconds(1);
        def.setResponseTimeoutSeconds(10);
        def.setTimeoutSeconds(0);
        return def;
    }

    // ------------------------------------------------------------------ the workflow

    @Workflow(name = "bulk_migration")
    public Result migrate() {
        Page page = readLegacy(0, BATCH_SIZE);
        while (!page.rows().isEmpty()) {
            loadNew(page.id(), page.rows());
            loaded += page.rows().size();
            batches++;
            page = readLegacy(page.next(), BATCH_SIZE);
        }
        return new Result("DONE", loaded, batches);
    }

    // ------------------------------------------------------------------ running it

    public static void main(String[] args) throws Exception {
        String server = System.getenv().getOrDefault("CONDUCTOR_SERVER_URL", "http://localhost:8080/api");
        ConductorClient client = new ConductorClient(server);
        try (Conductor conductor = Conductor.of(client)) {
            // the task's own definition, registered before the workers: they do not overwrite it
            new MetadataClient(client).registerTaskDefs(List.of(loadNewDefinition()));
            conductor.workflows(BulkMigration.class).init();

            // the migration that is running, if a run of this program was killed; else a new one
            List<WorkflowHandle<Result>> running = conductor.search(BulkMigration::migrate)
                    .status(WorkflowStatus.RUNNING).correlationId(JOB).list();
            WorkflowHandle<Result> run;
            if (running.isEmpty()) {
                run = conductor.newExecution(BulkMigration::migrate).correlationId(JOB).start();
                System.out.println("started   " + run.workflowId());
            } else {
                run = running.get(0);
                System.out.println("resuming  " + run.workflowId() + " at " + run.query(BulkMigration::progress));
            }
            System.out.println("this process is " + ProcessHandle.current().pid() + ": kill -9 it, then run it again");

            while (run.status() == WorkflowStatus.RUNNING) {
                System.out.println("progress  " + run.query(BulkMigration::progress));
                Thread.sleep(1000);
            }
            System.out.println("result    " + run.result(Duration.ofSeconds(30)));
            report();
        } finally {
            client.shutdown();
        }
    }

    /** What the new CRM holds: every record once, however many times a batch was sent. */
    private static void report() throws IOException {
        long records = 0;
        long stored = 0;
        try (Stream<Path> files = Files.list(NEW_CRM)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".rows")).toList()) {
                stored++;
                records += Files.readAllLines(file).size();
            }
        }
        long accepted = Files.readAllLines(NEW_CRM.resolve("requests.log")).size();
        Path rejectedLog = NEW_CRM.resolve("rejected.log");
        long rejected = Files.exists(rejectedLog) ? Files.readAllLines(rejectedLog).size() : 0;
        System.out.println("new CRM   " + records + " records in " + stored + " batches; " + (accepted + rejected)
                + " load requests: " + rejected + " rejected and retried, " + (accepted - stored)
                + " repeats it ignored");
    }
}
