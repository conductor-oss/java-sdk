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

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.testing.Chaos;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;

import branches.BranchTasks;
import branches.Branches;
import conformance.Conformance;

/**
 * The chaos suites against the SDK's in-memory server: several hosts in this process, killed (they
 * come back as new processes, so the code replays) and cut off from the server at random, seeded,
 * every few milliseconds. No server process and no network: what is under test is the SDK, the
 * replay of the code and the hand-over of executions between hosts. Each case checks its result,
 * its drawing and a replay against the code, as under {@link WorkflowChaos}.
 *
 * <pre>
 *   java -cp ... durability.InMemoryChaos [suite: branches|conformance] [seed] [fault interval ms] [hosts] [parallel]
 *        [rounds: each case started this many times] [only: a regex of case ids]
 * </pre>
 * Exit status 0 when every case passed.
 */
public class InMemoryChaos {

    public static void main(String[] args) throws Exception {
        String suite = args.length > 0 ? args[0] : "branches";
        long seed = args.length > 1 ? Long.parseLong(args[1]) : 1;
        int every = args.length > 2 ? Integer.parseInt(args[2]) : 30;
        int hosts = args.length > 3 ? Integer.parseInt(args[3]) : 3;
        int parallel = args.length > 4 ? Integer.parseInt(args[4]) : 8;
        int rounds = args.length > 5 ? Integer.parseInt(args[5]) : 1;
        String only = args.length > 6 ? args[6] : null;
        System.setProperty("check.resultTimeoutSeconds", System.getProperty("check.resultTimeoutSeconds", "120"));

        DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().hosts(hosts);
        switch (suite) {
            case "branches" -> env.workflows(Branches.class).tasks(new BranchTasks());
            case "conformance" -> env.workflows(Conformance.class).tasks(new Conformance.T());
            default -> throw new IllegalArgumentException("no suite " + suite);
        }
        long started = System.currentTimeMillis();
        int pass = 0;
        List<String> bad = new ArrayList<>();
        long kills;
        long cuts;
        try (env) {
            ExecutorService pool = Executors.newFixedThreadPool(parallel);
            Map<String, Future<String>> results = new LinkedHashMap<>();
            try (Chaos chaos = env.chaos(seed).every(Duration.ofMillis(every)).start()) {
                for (int round = 1; round <= rounds; round++) {
                    // each round its own cases: a case records its execution in a file of its own
                    for (ChaosSuite.Case k : ChaosSuite.named(suite).cases(env.conductor())) {
                        if (only == null || k.id().matches(only)) {
                            results.put(k.id() + (rounds > 1 ? "#" + round : ""), pool.submit(() -> {
                                try {
                                    return k.run().call();
                                } catch (Throwable t) {
                                    return "FAIL " + t;
                                }
                            }));
                        }
                    }
                }
                for (Map.Entry<String, Future<String>> e : results.entrySet()) {
                    String r = e.getValue().get();
                    if (r.startsWith("PASS")) {
                        pass++;
                    } else {
                        bad.add(e.getKey() + ": " + r);
                        System.out.println("BAD  " + suite + "/" + e.getKey() + ": " + r);
                        explain(env, r);
                    }
                }
                kills = chaos.log().stream().filter(l -> l.startsWith("kill")).count();
                cuts = chaos.log().stream().filter(l -> l.startsWith("cut off")).count();
            }
            pool.shutdownNow();
        }
        System.out.printf("IN-MEMORY CHAOS %s seed=%d every=%dms hosts=%d rounds=%d: %d host kills, %d cut-offs; pass=%d fail=%d"
                + " in %ds%n", suite, seed, every, hosts, rounds, kills, cuts, pass, bad.size(),
                (System.currentTimeMillis() - started) / 1000);
        System.exit(bad.isEmpty() ? 0 : 1);
    }

    private static final java.util.regex.Pattern ID =
            java.util.regex.Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** Prints the tasks of the execution a failure names, while the in-memory server still holds it. */
    private static void explain(DurableTestEnvironment env, String failure) {
        java.util.regex.Matcher m = ID.matcher(failure);
        if (!m.find()) {
            return;
        }
        try {
            com.netflix.conductor.common.run.Workflow w = new com.netflix.conductor.client.http.WorkflowClient(
                    env.conductor().client()).getWorkflow(m.group(), true);
            System.out.println("     " + w.getWorkflowName() + " " + w.getStatus() + " output=" + w.getOutput());
            for (com.netflix.conductor.common.metadata.tasks.Task t : w.getTasks()) {
                System.out.println("       " + t.getSeq() + " " + t.getReferenceTaskName() + " " + t.getTaskType() + " "
                        + t.getStatus() + " worker=" + t.getWorkerId() + " retryCount=" + t.getRetryCount()
                        + " in=" + t.getInputData() + " out=" + t.getOutputData());
            }
        } catch (RuntimeException e) {
            System.out.println("     cannot read " + m.group() + ": " + e);
        }
    }
}
