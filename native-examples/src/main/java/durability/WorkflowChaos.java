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
package durability;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import org.conductoross.conductor.sdk.Conductor;

import com.netflix.conductor.client.http.ConductorClient;

import durability.Processes.Dice;

/**
 * Runs native workflows on several worker processes while a nemesis injects faults, and checks
 * that every execution ends as it does without faults: the same result, the same drawing, and a
 * replay against the code that matches (each suite's own checks, {@link ChaosSuite}). The suites
 * are {@code branches} ({@code branches.Check}: every if, switch, loop and lane shape) and {@code
 * conformance} ({@code conformance.Conformance}: every SDK call), 270 cases in all.
 *
 * <p>Worker processes ({@link ChaosWorker}) reach the server through a proxy that can be
 * partitioned; the driver, this process, talks to the server directly, as an application would.
 * Faults: workers killed with SIGKILL and restarted (half the time as a new host), workers paused
 * with SIGSTOP, workers cut off from the server; with {@code CHAOS_SERVER_SCRIPT}, the server
 * killed and restarted too.
 *
 * <pre>
 *   CHAOS_SERVER_PORT     a server built from the conductor branch (default 8099; never 8080)
 *   CHAOS_PROXY_PORT      the proxy the workers use (default 18198)
 *   CHAOS_SERVER_SCRIPT   runs that server in the foreground (exec java ...); needed for server-kill
 *   CHAOS_SUITES          default branches,conformance
 *   CHAOS_ONLY            a regex of case ids to run
 *   CHAOS_FAULTS          default worker-kill,worker-pause,partition
 *   CHAOS_FAULT_INTERVAL  mean seconds between faults (default 10)
 *   CHAOS_WORKERS         worker processes (default 3)
 *   CHAOS_PARALLEL        executions running at once (default 12)
 *   CHAOS_RESULT_TIMEOUT  seconds a case waits for its result (default 600)
 *   CHAOS_SEED            the nemesis's random seed (default: the time)
 *   CHAOS_REGISTER_MINUTES how long the workers may take to register (default 15)
 * </pre>
 * Exit status 0 when every case passed.
 */
public class WorkflowChaos {

    public static void main(String[] args) throws Exception {
        int serverPort = intEnv("CHAOS_SERVER_PORT", 8099);
        int proxyPort = intEnv("CHAOS_PROXY_PORT", 18198);
        if (serverPort == 8080 || proxyPort == 8080) {
            throw new IllegalArgumentException("refusing to use port 8080");
        }
        String script = System.getenv("CHAOS_SERVER_SCRIPT");
        String suites = env("CHAOS_SUITES", "branches,conformance");
        String only = System.getenv("CHAOS_ONLY");
        List<String> faults = Arrays.stream(env("CHAOS_FAULTS", "worker-kill,worker-pause,partition").split(","))
                .map(String::trim).filter(f -> !f.isEmpty() && !f.equals("none")).toList();
        long seed = Long.parseLong(env("CHAOS_SEED", Long.toString(System.currentTimeMillis())));
        int workerCount = intEnv("CHAOS_WORKERS", 3);
        int parallel = intEnv("CHAOS_PARALLEL", 12);
        double interval = intEnv("CHAOS_FAULT_INTERVAL", 10);
        System.setProperty("check.resultTimeoutSeconds", env("CHAOS_RESULT_TIMEOUT", "600"));
        Path out = Path.of(env("CHAOS_OUT", "build/workflow-chaos/"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))));
        Files.createDirectories(out.resolve("ledger"));
        Map<String, Object> config = Processes.mapOf("serverPort", serverPort, "proxyPort", proxyPort, "suites", suites,
                "only", only, "faults", faults, "faultInterval", interval, "workers", workerCount,
                "parallel", parallel, "seed", seed);
        Files.writeString(out.resolve("config.json"), Bench.JSON.writeValueAsString(config));
        Bench.log("workflow chaos -> " + out.toAbsolutePath());
        Bench.log("config " + config);

        List<Processes.Server> servers = List.of(new Processes.Server(serverPort, script, out));
        Proxy proxy = new Proxy(proxyPort, "127.0.0.1", serverPort);
        Processes.Workers workers = new Processes.Workers(workerCount, "http://127.0.0.1:" + proxyPort + "/api", out,
                new LinkedHashMap<>(Map.of("CHAOS_SUITES", suites)), "durability.ChaosWorker");
        List<String> events = new ArrayList<>();
        Nemesis nemesis = new Nemesis(faults, interval, new Dice(seed), workers, servers, proxy, List.of(), null,
                (type, fault, target) -> {
                    synchronized (events) {
                        events.add(System.currentTimeMillis() + " " + type + " " + fault + " " + target);
                    }
                });

        servers.get(0).ensureUp(Duration.ofMinutes(4));
        workers.startAll();
        // every worker registers ~300 definitions and their schemas, one call each
        awaitRegistered(out, workerCount, Duration.ofMinutes(intEnv("CHAOS_REGISTER_MINUTES", 15)));

        ConductorClient client = ConductorClient.builder().basePath("http://localhost:" + serverPort + "/api").build();
        Conductor driver = Conductor.of(client);
        Map<String, Future<String>> results = new LinkedHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(parallel);
        for (String name : suites.split(",")) {
            for (ChaosSuite.Case k : ChaosSuite.named(name.trim()).cases(driver)) {
                String id = name.trim() + "/" + k.id();
                if (only == null || id.matches(only) || k.id().matches(only)) {
                    results.put(id, pool.submit(() -> {
                        try {
                            return k.run().call();
                        } catch (Throwable t) {
                            return "FAIL " + t;
                        }
                    }));
                }
            }
        }
        Bench.log(results.size() + " cases started, " + parallel + " at a time");
        AtomicBoolean done = new AtomicBoolean();
        long until = System.currentTimeMillis() + Duration.ofHours(4).toMillis();
        Thread chaos = Thread.ofVirtual().name("nemesis").start(() -> {
            while (!done.get()) {
                nemesis.run(Math.min(until, System.currentTimeMillis() + 30_000));
            }
        });
        int pass = 0;
        List<String> bad = new ArrayList<>();
        for (Map.Entry<String, Future<String>> e : results.entrySet()) {
            String r = e.getValue().get();
            if (r.startsWith("PASS")) {
                pass++;
            } else {
                bad.add(e.getKey() + ": " + r);
                Bench.log("BAD  " + e.getKey() + ": " + r);
            }
        }
        done.set(true);
        chaos.join();
        nemesis.heal();
        pool.shutdown();
        workers.stopAll();
        proxy.close();
        driver.close();
        client.shutdown();
        Files.writeString(out.resolve("bad.txt"), String.join("\n", bad) + "\n");
        Files.writeString(out.resolve("nemesis.log"), String.join("\n", events) + "\n");
        Map<String, Integer> injected = new LinkedHashMap<>();
        for (String e : events) {
            String[] parts = e.split(" ");
            if (parts[1].equals("start")) {
                injected.merge(parts[2], 1, Integer::sum);
            }
        }
        Bench.log("faults injected " + injected);
        Bench.log("WORKFLOW CHAOS pass=" + pass + " fail=" + bad.size() + "; results in " + out.toAbsolutePath());
        System.exit(bad.isEmpty() ? 0 : 1);
    }

    /** Waits until every worker has registered its definitions: a start before then finds no workflow. */
    private static void awaitRegistered(Path out, int workerCount, Duration max) throws Exception {
        long until = System.currentTimeMillis() + max.toMillis();
        while (true) {
            long registered;
            try (var logs = Files.list(out)) {
                registered = logs.filter(p -> p.getFileName().toString().startsWith("worker-")).filter(p -> {
                    try {
                        return Files.readString(p).contains("Registered the definitions");
                    } catch (Exception e) {
                        return false;
                    }
                }).count();
            }
            if (registered >= workerCount) {
                Bench.log("every worker registered its definitions");
                return;
            }
            if (System.currentTimeMillis() > until) {
                throw new IllegalStateException(registered + " of " + workerCount + " workers registered within " + max
                        + "; see the worker logs in " + out);
            }
            Processes.sleepMillis(1000);
        }
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static int intEnv(String name, int fallback) {
        return Integer.parseInt(env(name, Integer.toString(fallback)));
    }
}
