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
package cluster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import com.netflix.conductor.client.http.ConductorClient;

import cluster.Cases.Answer;
import cluster.Cases.Case;
import cluster.Cases.Kind;
import cluster.ClusterWorkflows.Approval;
import cluster.ClusterWorkflows.Receipt;
import durability.Cluster;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Native workflows on a Conductor cluster whose parts are killed while they run.
 *
 * <pre>
 *   this test, 3 worker processes  ->  load balancer  ->  3 servers  ->  Postgres
 * </pre>
 *
 * The cluster is {@link Cluster}: every part a process of its own on this machine. The workflows
 * are the six of {@link ClusterWorkflows}, run with the 23 inputs of {@link Cases}, which between
 * them take every arm of every {@code if} and {@code switch}, loops of no, one and many passes,
 * lanes, fan-outs, joins, timers, a signal that comes early, late and never, recorded values and
 * sub-workflows. A kill is SIGKILL: a pod deleted without notice.
 *
 * <p>Four tests, in order, on one cluster:
 * <ol>
 *   <li>without faults, every execution completes with its answer;
 *   <li>each server is killed in turn while executions run, two of them down at once for a
 *       while: every execution still completes with its answer;
 *   <li>the busiest worker is killed, then a second, then (once replacements run) the one that
 *       carried everything: every execution completes with its answer, on workers other than the
 *       one that had it;
 *   <li>servers and workers are killed at random, from a seed, while new executions keep
 *       starting.
 * </ol>
 *
 * <p>What "completes with its answer" means, for every execution ({@link Round#verify}):
 * <ul>
 *   <li>its status is COMPLETED;
 *   <li>its result equals what the same code gives in memory, where nothing is killed
 *       ({@link Cases#answer});
 *   <li>the tasks its workers completed are exactly the tasks of that run, by reference name,
 *       each completed once: a kill may make a task run again, never complete twice, and never
 *       run a task of an arm or a pass the code did not take;
 *   <li>the same for every sub-workflow it started, each started once;
 *   <li>for {@link ClusterWorkflows.Effects}: every effect made to the world carried the one
 *       token the execution minted, however often it was made.
 * </ul>
 *
 * <p>A kill that lands inside one write of a server shows only once in many: {@code
 * -PclusterSoak=<n>} runs the server kills n times over on the one cluster. A failure leaves the
 * execution's record, its sub-workflows' and the queue rows in the cluster's directory, beside
 * every server's and worker's log.
 *
 * <p>Run with {@code ./gradlew :harness:clusterTest}; the build file says what it needs.
 */
@Tag("cluster")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ClusterChaosTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int SERVERS = 3;
    private static final int WORKERS = 3;

    private static Cluster cluster;
    private static ConductorClient client;
    private static Conductor driver;
    private static long began;

    @BeforeAll
    static void startCluster() throws IOException {
        began = System.nanoTime();
        String jar = System.getProperty("conductor.server.jar");
        if (jar == null) {
            fail("run with ./gradlew :harness:clusterTest, which finds the server jar and its Java");
        }
        Path out = Path.of("build", "cluster", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        cluster = Cluster.start(new Cluster.Settings(jar, System.getProperty("conductor.server.java", "java"),
                Cluster.findPostgres(System.getProperty("cluster.postgres.bin")), out, SERVERS, WORKERS,
                "cluster.ClusterWorker",
                // a long task works for 2.5 seconds; a step of workflow code is its worker's for 5
                new LinkedHashMap<>(Map.of("CC_WORK_MILLIS", "2500", "CC_LEASE_SECONDS", "5")),
                // a server holds a workflow's lock while it decides it; one killed there keeps the
                // lock until its lease ends, by default a minute. Ten seconds, to keep the test short
                List.of("--conductor.app.lockLeaseTime=10s",
                        // a queue message a server took and never answered for (it was killed) is
                        // taken for a minute, then given back by a scan that runs once a minute by
                        // default: every two seconds here, so that such a message costs one minute
                        // and not up to two
                        "--conductor.postgres.unackScheduleInterval=2s")));
        log("3 servers healthy behind " + cluster.api() + "; logs in " + cluster.out());
        cluster.awaitWorkers(ClusterWorker.READY, Duration.ofMinutes(2));
        log("3 workers polling");
        client = ConductorClient.builder().basePath(cluster.api()).build();
        driver = Conductor.of(client);
    }

    @AfterAll
    static void stopCluster() {
        if (driver != null) {
            driver.close();
        }
        if (client != null) {
            client.shutdown();
        }
        if (cluster != null) {
            cluster.close();
        }
    }

    /** Every server and worker is up again before the next test. */
    @AfterEach
    void heal() throws IOException {
        for (int i = 0; i < SERVERS; i++) {
            cluster.startServer(i);
        }
        for (int i = 0; i < SERVERS; i++) {
            cluster.awaitServer(i, Duration.ofMinutes(2));
        }
        for (int i = 0; i < WORKERS; i++) {
            cluster.startWorker(i);
        }
        cluster.awaitWorkers(ClusterWorker.READY, Duration.ofMinutes(2));
    }

    // ---------------------------------------------------------------- a) no faults

    @Test
    @Order(1)
    void everyWorkflowCompletesWithoutFaults() {
        Round round = new Round("calm");
        round.start();
        round.verify(Duration.ofSeconds(60));
    }

    // ---------------------------------------------------------------- b) servers killed

    @Test
    @Order(2)
    void everyWorkflowCompletesWhileServersAreKilled() throws IOException {
        serversKilled("s");
    }

    /**
     * {@code -PclusterSoak=<n>}: the server kills of the test above, n times over on one cluster.
     * A kill has to land in the few milliseconds of one write to leave an execution half-saved;
     * this is how to look for that.
     */
    @Test
    @Order(5)
    @EnabledIfSystemProperty(named = "cluster.soak", matches = "\\d+")
    void everyWorkflowCompletesWhileServersAreKilledAgainAndAgain() throws IOException {
        int times = Integer.getInteger("cluster.soak");
        for (int i = 1; i <= times; i++) {
            serversKilled("k" + i + "s");
            heal();
        }
    }

    private void serversKilled(String tag) throws IOException {
        Round first = new Round(tag + "0");
        first.start();
        pause(2500); // executions are in their long tasks, timers and waits
        kill("server 0", () -> cluster.killServer(0));
        cluster.startServer(0);

        Round second = new Round(tag + "1");
        second.start(); // started on the two that are left
        pause(2500);
        kill("server 1", () -> cluster.killServer(1));
        cluster.startServer(1);
        log("one server left: " + cluster.healthyServers() + " healthy");

        Round third = new Round(tag + "2");
        third.start(); // started on the one that is left
        cluster.awaitServer(0, Duration.ofMinutes(2));
        log("server 0 is back");
        kill("server 2", () -> cluster.killServer(2)); // the one that carried everything alone
        cluster.startServer(2);

        // a minute and a half each, when a killed server had taken one of their queue messages
        first.verify(Duration.ofSeconds(150));
        second.verify(Duration.ofSeconds(150));
        third.verify(Duration.ofSeconds(150));
    }

    // ---------------------------------------------------------------- c) workers killed

    @Test
    @Order(3)
    void everyWorkflowMovesToAnotherWorkerWhenItsWorkerIsKilled() throws IOException {
        Moves moves = new Moves();
        Round first = new Round("w0");
        first.start();
        pause(2000);
        int busiest = busiestWorker(first);
        moves.killed(cluster.workerId(busiest));
        kill("worker " + cluster.workerId(busiest) + ", the busiest", () -> cluster.killWorker(busiest));
        first.sample();

        pause(3000);
        int next = (busiest + 1) % WORKERS;
        first.sample();
        moves.killed(cluster.workerId(next));
        kill("worker " + cluster.workerId(next), () -> cluster.killWorker(next));
        first.sample();
        int last = (busiest + 2) % WORKERS;
        log("one worker left: " + cluster.workerId(last));

        Round second = new Round("w1");
        second.start(); // all of it on the one worker that is left
        pause(4000);
        log("replacements: " + cluster.startWorker(busiest) + ", " + cluster.startWorker(next));
        cluster.awaitWorkers(ClusterWorker.READY, Duration.ofMinutes(2));
        first.sample();
        second.sample();
        moves.killed(cluster.workerId(last));
        kill("worker " + cluster.workerId(last) + ", which held every execution", () -> cluster.killWorker(last));
        first.sample();
        second.sample();

        first.verify(Duration.ofSeconds(120));
        second.verify(Duration.ofSeconds(120));

        // the proof that work moved, from the server's records: see Moves
        first.count(moves);
        second.count(moves);
        log(moves.toString());
        assertTrue(moves.tasksTakenOver > 0, "no task of a killed worker was completed by another: " + moves);
        assertTrue(moves.executionsTakenOver > 0, "no execution held by a killed worker was finished by another: " + moves);
    }

    // ---------------------------------------------------------------- d) both, at random

    @Test
    @Order(4)
    void everyWorkflowCompletesWhileServersAndWorkersAreKilledAtRandom() throws IOException {
        long seed = Long.getLong("cluster.seed", 7);
        Random dice = new Random(seed);
        log("seed " + seed);
        List<Round> rounds = new ArrayList<>();
        Map<String, Integer> faults = new TreeMap<>();
        long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        long nextRound = 0;
        while (System.nanoTime() < until) {
            if (System.nanoTime() >= nextRound && rounds.size() < 3) {
                Round round = new Round("x" + rounds.size());
                round.start();
                rounds.add(round);
                nextRound = System.nanoTime() + Duration.ofSeconds(9).toNanos();
            }
            pause(1500 + dice.nextInt(2000));
            // what was killed earlier comes back: a server takes a while to be in rotation again
            for (int i = 0; i < SERVERS; i++) {
                cluster.startServer(i);
            }
            for (int i = 0; i < WORKERS; i++) {
                cluster.startWorker(i);
            }
            if (dice.nextBoolean()) {
                int server = dice.nextInt(SERVERS);
                // one server always answers: the last healthy one is not killed
                if (cluster.serverHealthy(server) && cluster.healthyServers() > 1) {
                    kill("server " + server, () -> cluster.killServer(server));
                    faults.merge("server kills", 1, Integer::sum);
                }
            } else {
                int worker = dice.nextInt(WORKERS);
                if (cluster.workerAlive(worker)) {
                    kill("worker " + cluster.workerId(worker), () -> cluster.killWorker(worker));
                    faults.merge("worker kills", 1, Integer::sum);
                }
            }
        }
        log("faults: " + faults);
        heal();
        for (Round round : rounds) {
            round.verify(Duration.ofSeconds(120));
        }
        assertTrue(faults.getOrDefault("server kills", 0) > 0 && faults.getOrDefault("worker kills", 0) > 0,
                "seed " + seed + " killed no server or no worker: " + faults);
    }

    // ---------------------------------------------------------------- a round of executions

    /** One execution of a round. */
    private static final class Run {
        final Case c;
        final Answer answer;
        WorkflowHandle<?> handle;
        JsonNode last;
        /** What the execution was seen as while it ran: when, its status, and the worker that held its code. */
        final List<Seen> seen = new ArrayList<>();

        Run(Case c, Answer answer) {
            this.c = c;
            this.answer = answer;
        }
    }

    /** @param holder the worker the execution was pinned to: the one with its code in memory; null for none */
    private record Seen(long at, String status, String holder) {}

    /** The 23 cases, started together: what a test starts before, between and during its faults. */
    private final class Round {
        private final String name;
        private final List<Run> runs = new ArrayList<>();
        private final List<Thread> signals = new ArrayList<>();

        Round(String name) {
            this.name = name;
            for (Case c : Cases.cases(name)) {
                runs.add(new Run(c, Cases.answer(c)));
            }
        }

        void start() {
            int retried = 0;
            for (Run run : runs) {
                retried += startOne(run);
            }
            log("round " + name + ": " + runs.size() + " executions started"
                    + (retried > 0 ? " (" + retried + " starts sent again after no answer)" : ""));
            for (Run run : runs) {
                if (run.c.decision() != null) {
                    signals.add(Thread.ofVirtual().start(() -> decide(run)));
                }
            }
        }

        /**
         * Starts one execution. A start that gets no answer (its server died) is sent again: the
         * first may have made an execution too, which then runs unwatched, as it would for any
         * client.
         *
         * @return how many times it was sent again
         */
        private int startOne(Run run) {
            for (int attempt = 0;; attempt++) {
                try {
                    run.handle = Cases.start(driver, run.c);
                    return attempt;
                } catch (RuntimeException e) {
                    if (attempt == 20) {
                        throw new IllegalStateException("could not start " + run.c.id() + " in round " + name, e);
                    }
                    log("round " + name + ": start of " + run.c.id() + " got no answer (" + e + ")");
                    pause(500);
                }
            }
        }

        /** Sends the case's signal when its time comes, again until a server takes it: the handler sets a value. */
        private void decide(Run run) {
            pause(run.c.decideAfterMillis());
            long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
            while (true) {
                try {
                    run.handle.signal(Approval::decide, run.c.decision());
                    return;
                } catch (RuntimeException e) {
                    if (System.nanoTime() > deadline) {
                        log("round " + name + ": the signal to " + run.c.id() + " was never taken: " + e);
                        return;
                    }
                    pause(500);
                }
            }
        }

        /** Waits for every execution to end, then checks each: see the class comment. */
        void verify(Duration timeout) {
            long deadline = System.nanoTime() + timeout.toNanos();
            List<Run> open = new ArrayList<>(runs);
            while (!open.isEmpty() && System.nanoTime() < deadline) {
                open.removeIf(run -> {
                    see(run, execution(run.handle.workflowId()));
                    return !run.last.path("status").asString().equals("RUNNING");
                });
                if (!open.isEmpty()) {
                    pause(500);
                }
            }
            List<String> problems = new ArrayList<>();
            for (Run run : runs) {
                run.last = execution(run.handle.workflowId());
                List<String> found = new ArrayList<>();
                check(run, found);
                if (!found.isEmpty()) {
                    problems.add(run.c.id() + " " + run.handle.workflowId() + ": " + String.join("; ", found));
                }
                if (!found.isEmpty() || Boolean.getBoolean("cluster.dump")) {
                    dump(name + "-" + run.c.id(), run.last);
                }
            }
            log("round " + name + ": " + (runs.size() - problems.size()) + " of " + runs.size() + " executions as without faults");
            if (!problems.isEmpty()) {
                // what the servers still hold for them: a message that is taken (popped) comes back
                // when its lease ends, one that is not there never does
                cluster.query("SELECT now(), queue_name, message_id, popped, deliver_on, offset_time_seconds"
                        + " FROM queue_message ORDER BY queue_name, deliver_on", "queues-" + name + ".txt");
                fail("round " + name + ", " + problems.size() + " of " + runs.size() + " executions are not as without"
                        + " faults (their records are in " + cluster.out() + "):\n  " + String.join("\n  ", problems));
            }
        }

        private void check(Run run, List<String> problems) {
            JsonNode execution = run.last;
            String status = execution.path("status").asString();
            if (!status.equals("COMPLETED")) {
                problems.add("status " + status + " (" + execution.path("reasonForIncompletion").asString() + "), at "
                        + inFlight(execution));
                return;
            }
            Object result;
            try {
                result = run.handle.result(Duration.ofSeconds(30));
            } catch (RuntimeException e) {
                problems.add("its result could not be read: " + e);
                return;
            }
            List<String> wantTasks;
            if (run.c.kind() == Kind.EFFECTS) {
                Receipt receipt = (Receipt) result;
                checkEffects((String) run.c.input(), receipt, problems);
                wantTasks = receipt.lucky() ? List.of("cc_bonus", "cc_charge", "cc_email") : List.of("cc_charge", "cc_email");
            } else {
                if (!run.answer.result().equals(result)) {
                    problems.add("result " + result + ", without faults " + run.answer.result());
                }
                wantTasks = run.answer.tasks().stream().filter(ref -> ref.startsWith("cc_")).toList();
            }
            checkTasks(execution, wantTasks, "", problems);
        }

        /**
         * The worker tasks and sub-workflows of an execution, by reference name: exactly {@code
         * want} (null: whatever the code took), each completed once. A sub-workflow is checked the
         * same way.
         */
        private void checkTasks(JsonNode execution, List<String> want, String path, List<String> problems) {
            Map<String, Integer> completed = new TreeMap<>();
            for (JsonNode task : execution.path("tasks")) {
                String ref = task.path("referenceTaskName").asString();
                if (!ref.startsWith("cc_")) {
                    continue;
                }
                completed.merge(ref, task.path("status").asString().equals("COMPLETED") ? 1 : 0, Integer::sum);
                String child = task.path("subWorkflowId").asString("");
                if (!child.isEmpty()) {
                    JsonNode sub = execution(child);
                    if (!sub.path("status").asString().equals("COMPLETED")) {
                        problems.add(path + ref + ": sub-workflow " + child + " is " + sub.path("status").asString());
                    }
                    checkTasks(sub, null, path + ref + "/", problems);
                }
            }
            completed.forEach((ref, times) -> {
                if (times != 1) {
                    problems.add(path + ref + " completed " + times + " times");
                }
            });
            if (want != null && !want.equals(List.copyOf(completed.keySet()))) {
                problems.add(path + "tasks " + completed.keySet() + ", without faults " + want);
            }
        }

        /**
         * A receipt holds one token, and every effect of the execution was made with it: the
         * charge, the bonus if the recorded dice gave one, and the email. An effect may have been
         * made twice (its worker died before its result arrived); never with another token.
         */
        private void checkEffects(String id, Receipt receipt, List<String> problems) {
            String token = receipt.token();
            if (token == null || !token.startsWith("TK-")) {
                problems.add("no token: " + receipt);
                return;
            }
            if (!("charged " + id + " with " + token).equals(receipt.charged())
                    || !("emailed " + id + " about " + token).equals(receipt.emailed())
                    || !(receipt.lucky() ? ("bonus for " + id + " with " + token).equals(receipt.bonus()) : receipt.bonus() == null)
                    || !receipt.dated()) {
                problems.add("a receipt that does not agree with itself: " + receipt);
            }
            Map<String, Set<String>> keys = new TreeMap<>();
            for (String line : effects()) {
                String[] parts = line.split(" ");
                if (parts.length == 3 && parts[1].equals(id)) {
                    keys.computeIfAbsent(parts[0], k -> new TreeSet<>()).add(parts[2]);
                }
            }
            if (!keys.getOrDefault("minted", Set.of()).contains(token)) {
                problems.add("its token was never minted: " + keys);
            }
            for (String effect : receipt.lucky() ? List.of("charge", "bonus", "email") : List.of("charge", "email")) {
                if (!Set.of(token).equals(keys.get(effect))) {
                    problems.add(effect + " made with " + keys.get(effect) + ", not only with " + token);
                }
            }
            if (!receipt.lucky() && keys.containsKey("bonus")) {
                problems.add("a bonus was paid without luck: " + keys.get("bonus"));
            }
        }

        /** Reads every execution of the round now, and notes its status and the worker that holds it. */
        void sample() {
            for (Run run : runs) {
                see(run, execution(run.handle.workflowId()));
            }
        }

        /** Adds to {@code moves} what this round's executions show of work that changed workers. */
        void count(Moves moves) {
            for (Run run : runs) {
                moves.add(run);
            }
        }
    }

    private static void see(Run run, JsonNode execution) {
        run.last = execution;
        run.seen.add(new Seen(System.nanoTime(), execution.path("status").asString(),
                pinnedWorker(execution.path("nativeState").path("pinnedTo").asString(""))));
    }

    /** The worker id in a pin domain, {@code pin-<workerId>-<random>}; null for anything else. */
    private static String pinnedWorker(String domain) {
        int last = domain.lastIndexOf('-');
        return domain.startsWith("pin-") && last > 3 ? domain.substring(4, last) : null;
    }

    /**
     * What the server's records show of work that moved off killed workers.
     *
     * <p>A task: an attempt taken by a killed worker that did not complete, and a completed
     * attempt of the same task by another worker.
     *
     * <p>An execution: it was pinned to a worker (that worker had its code in memory, parked
     * where it waited) when the worker was killed, it was still running after the kill, and it
     * completed. A killed worker never comes back under its id, so the rest of its code ran on
     * another worker, which had to replay it from the recording.
     */
    private static final class Moves {
        private final Map<String, Long> killedAt = new LinkedHashMap<>();
        int tasksTakenOver;
        int executionsTakenOver;
        private final Set<String> tasks = new TreeSet<>();
        private final Set<String> executions = new TreeSet<>();

        void killed(String workerId) {
            killedAt.put(workerId, System.nanoTime());
        }

        void add(Run run) {
            Map<String, List<JsonNode>> attempts = new LinkedHashMap<>();
            for (JsonNode task : run.last.path("tasks")) {
                String ref = task.path("referenceTaskName").asString();
                if (ref.startsWith("cc_") && task.path("subWorkflowId").asString("").isEmpty()) {
                    attempts.computeIfAbsent(ref, k -> new ArrayList<>()).add(task);
                }
            }
            for (Map.Entry<String, List<JsonNode>> e : attempts.entrySet()) {
                Set<String> lost = new TreeSet<>();
                String done = null;
                for (JsonNode attempt : e.getValue()) {
                    String worker = attempt.path("workerId").asString("");
                    if (attempt.path("status").asString().equals("COMPLETED")) {
                        done = worker;
                    } else if (killedAt.containsKey(worker)) {
                        lost.add(worker);
                    }
                }
                if (done != null && !lost.isEmpty() && !lost.contains(done)) {
                    tasksTakenOver++;
                    tasks.add(run.c.id() + "/" + e.getKey() + " " + lost + "->" + done);
                }
            }
            if (!run.last.path("status").asString().equals("COMPLETED")) {
                return;
            }
            for (Map.Entry<String, Long> kill : killedAt.entrySet()) {
                boolean heldBefore = false;
                boolean runningAfter = false;
                for (Seen seen : run.seen) {
                    if (seen.at() < kill.getValue()) {
                        heldBefore = kill.getKey().equals(seen.holder()); // the last look before the kill decides
                    } else if (seen.status().equals("RUNNING")) {
                        runningAfter = true;
                    }
                }
                if (heldBefore && runningAfter) {
                    executionsTakenOver++;
                    executions.add(run.c.id() + " off " + kill.getKey());
                    break;
                }
            }
        }

        @Override
        public String toString() {
            return tasksTakenOver + " tasks and " + executionsTakenOver + " executions moved off the killed workers "
                    + killedAt.keySet() + "\n    tasks: " + tasks + "\n    executions: " + executions;
        }
    }

    // ---------------------------------------------------------------- reads

    private static JsonNode execution(String id) {
        return JSON.readTree(cluster.get("/workflow/" + id + "?includeTasks=true"));
    }

    /** The tasks of an execution that have not ended: where it is stuck, for a failure's message. */
    private static String inFlight(JsonNode execution) {
        List<String> open = new ArrayList<>();
        for (JsonNode task : execution.path("tasks")) {
            String status = task.path("status").asString();
            if (status.equals("SCHEDULED") || status.equals("IN_PROGRESS")) {
                open.add(task.path("referenceTaskName").asString() + " " + status + " " + task.path("workerId").asString(""));
            }
        }
        return open.toString();
    }

    /**
     * The slot of the worker that holds the most now, tasks in progress and executions pinned to
     * it: the kill that costs the most.
     */
    private static int busiestWorker(Round round) {
        Map<String, Integer> tasks = new TreeMap<>();
        Map<String, Integer> held = new TreeMap<>();
        for (Run run : round.runs) {
            JsonNode execution = execution(run.handle.workflowId());
            see(run, execution);
            for (JsonNode task : execution.path("tasks")) {
                if (task.path("status").asString().equals("IN_PROGRESS")) {
                    tasks.merge(task.path("workerId").asString(""), 1, Integer::sum);
                }
            }
            String holder = run.seen.get(run.seen.size() - 1).holder();
            if (holder != null && execution.path("status").asString().equals("RUNNING")) {
                held.merge(holder, 1, Integer::sum);
            }
        }
        int best = 0;
        for (int i = 1; i < WORKERS; i++) {
            String id = cluster.workerId(i);
            String bestId = cluster.workerId(best);
            if (tasks.getOrDefault(id, 0) + held.getOrDefault(id, 0)
                    > tasks.getOrDefault(bestId, 0) + held.getOrDefault(bestId, 0)) {
                best = i;
            }
        }
        log("by worker, tasks in progress " + tasks + " and executions held " + held);
        return best;
    }

    private static List<String> effects() {
        Path file = cluster.out().resolve("ledger").resolve("effects.log");
        try {
            return Files.exists(file) ? Files.readAllLines(file) : List.of();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes an execution's record, and those of its sub-workflows, to the cluster's directory. */
    private static void dump(String name, JsonNode execution) {
        try {
            Files.writeString(cluster.out().resolve("execution-" + name + ".json"),
                    JSON.writerWithDefaultPrettyPrinter().writeValueAsString(execution));
        } catch (IOException e) {
            log("could not write " + name + ": " + e);
        }
        for (JsonNode task : execution.path("tasks")) {
            String child = task.path("subWorkflowId").asString("");
            if (!child.isEmpty()) {
                dump(name + "." + task.path("referenceTaskName").asString(), execution(child));
            }
        }
    }

    // ---------------------------------------------------------------- small things

    private interface Fault {
        void inject() throws IOException;
    }

    private static void kill(String what, Fault fault) throws IOException {
        log("KILL " + what);
        fault.inject();
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void log(String line) {
        System.out.printf("[cluster +%5.1fs] %s%n", (System.nanoTime() - began) / 1e9, line);
    }

}
