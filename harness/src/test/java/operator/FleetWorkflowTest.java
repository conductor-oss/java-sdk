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
package operator;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static java.util.Map.entry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The fleet: a switch on the tier, a nested loop over hosts with if / else if / else and a continue,
 * a while loop on a task, a switch on an enum, and a do-while. The rerun from a host's probe, the
 * retry after a failed patch and the restart need a server.
 */
class FleetWorkflowTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory()
            .workflows(FleetWorkflow.class)
            .tasks(new FleetTasks());

    @Test
    void patchesTheFleetTakingEveryPathItShould() {
        String id = UUID.randomUUID().toString();

        TestRun<String> run = env.start(FleetWorkflow::run, id);

        assertEquals("5 patched/1 paged/promote us,rollback eu,promote ap/ack round 2", run.result());
        assertEquals(FleetWorkflow.EXPECTED, run.result());
        assertEquals(
                List.of(
                        "fleet_inventory",
                        "fleet_approve", // us is critical
                        "fleet_probe", "fleet_patch", "fleet_verify", // web-1 healthy
                        "fleet_probe_2", "fleet_drain", "fleet_patch_2", "fleet_verify_2", "fleet_verify_3", "fleet_backup", // db-1 degraded
                        "fleet_probe_3", "fleet_patch_3", "fleet_verify_4", "fleet_warm", // cache-1 healthy
                        "fleet_promote",
                        "fleet_announce", // eu is standard
                        "fleet_probe_4", "fleet_patch_4", "fleet_verify_5", // web-2 healthy
                        "fleet_probe_5", "fleet_page", // cache-2 down
                        "fleet_rollback",
                        "fleet_probe_6", "fleet_patch_5", "fleet_verify_6", // ap is an edge region: web-3, no gate
                        "fleet_promote_2",
                        "fleet_report", "fleet_report_2"),
                run.ranTasks());
        assertEquals(
                Map.ofEntries(
                        entry("inventory/fleet", 1),
                        entry("approve/us", 1),
                        entry("probe/web-1", 1), entry("patch/web-1", 1), entry("verify/web-1", 1),
                        entry("probe/db-1", 1), entry("drain/db-1", 1), entry("patch/db-1", 1), entry("verify/db-1", 2),
                        entry("backup/db-1", 1),
                        entry("probe/cache-1", 1), entry("patch/cache-1", 1), entry("verify/cache-1", 1),
                        entry("warm/cache-1", 1),
                        entry("promote/us", 1),
                        entry("announce/eu", 1),
                        entry("probe/web-2", 1), entry("patch/web-2", 1), entry("verify/web-2", 1),
                        entry("probe/cache-2", 1), entry("page/cache-2", 1),
                        entry("rollback/eu", 1),
                        entry("probe/web-3", 1), entry("patch/web-3", 1), entry("verify/web-3", 1),
                        entry("promote/ap", 1),
                        entry("report/fleet", 2)),
                runsOf(id));
        assertEquals(Map.of("id", id, "host", "web-2"), run.inputOf("fleet_patch_4"));
        assertEquals(Map.of("id", id, "host", "db-1", "attempt", 2), run.inputOf("fleet_verify_3"));
        assertEquals(Map.of("id", id, "region", "eu", "down", 1), run.inputOf("fleet_rollback"));
        assertEquals(Map.of("id", id, "patched", 5, "paged", 1, "round", 2), run.inputOf("fleet_report_2"));
    }

    @Test
    void aPatchFailingInTheNestedLoopFailsTheRunAtThatTask() {
        String id = UUID.randomUUID().toString();
        FleetTasks.broken.put(id + "/web-2", true);
        try {
            WorkflowFailedException e =
                    assertThrows(WorkflowFailedException.class, () -> env.start(FleetWorkflow::run, id).result());

            // fleet_patch_4 is the patch of web-2, as the completed run's inputs show
            assertEquals(
                    "task fleet_patch_4 FAILED_WITH_TERMINAL_ERROR: patch repository unreachable from web-2",
                    e.getMessage());
            // everything up to the patch of web-2 ran once, nothing after it ran
            assertEquals(
                    Map.ofEntries(
                            entry("inventory/fleet", 1),
                            entry("approve/us", 1),
                            entry("probe/web-1", 1), entry("patch/web-1", 1), entry("verify/web-1", 1),
                            entry("probe/db-1", 1), entry("drain/db-1", 1), entry("patch/db-1", 1),
                            entry("verify/db-1", 2), entry("backup/db-1", 1),
                            entry("probe/cache-1", 1), entry("patch/cache-1", 1), entry("verify/cache-1", 1),
                            entry("warm/cache-1", 1),
                            entry("promote/us", 1),
                            entry("announce/eu", 1),
                            entry("probe/web-2", 1), entry("patch/web-2", 1)),
                    runsOf(id));
        } finally {
            FleetTasks.broken.remove(id + "/web-2");
        }
    }

    /** This execution's task runs, by "task/host-or-region". */
    private static Map<String, Integer> runsOf(String id) {
        Map<String, Integer> runs = new TreeMap<>();
        FleetTasks.runs.forEach((key, n) -> {
            if (key.startsWith(id + "/")) {
                runs.put(key.substring(id.length() + 1), n.get());
            }
        });
        return runs;
    }
}
