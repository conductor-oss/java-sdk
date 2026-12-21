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
package rename;

import java.time.Duration;

import org.conductoross.conductor.sdk.Workflow;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A refactor that changes no behaviour must not break the executions in flight: an execution
 * recorded on a real server by {@link Flagged} replays with {@link Risky}, which is the same code
 * with one local variable renamed.
 */
@Tag("server")
class RenamedVariableServerTest {

    public static class Tasks {
        @WorkerTask("rename_score")
        public int score(String orderId) {
            return 80;
        }

        @WorkerTask("rename_review")
        public String review(String orderId) {
            return "reviewed " + orderId;
        }

        @WorkerTask("rename_ship")
        public String ship(String orderId) {
            return "shipped " + orderId;
        }
    }

    public static class Flagged {
        private final Tasks tasks;

        public Flagged(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rename_local_variable")
        public String run(String orderId) {
            int score = tasks.score(orderId);
            boolean flagged = score > 50;
            if (flagged) {
                tasks.review(orderId);
            }
            return tasks.ship(orderId);
        }
    }

    /** {@link Flagged} after its local variable was renamed, and nothing else. */
    public static class Risky {
        private final Tasks tasks;

        public Risky(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "rename_local_variable")
        public String run(String orderId) {
            int score = tasks.score(orderId);
            boolean risky = score > 50;
            if (risky) {
                tasks.review(orderId);
            }
            return tasks.ship(orderId);
        }
    }

    @Test
    void anExecutionRecordedBeforeTheRenameReplaysAfterIt() throws Exception {
        LiveServer server = LiveServer.get();
        ServerExecution recorded;
        try (LiveServer.Hosted hosted = server.conductor()) {
            hosted.conductor().workflows(Flagged.class).tasks(new Tasks()).init();
            hosted.awaitDefinitions(Flagged.class);
            String id = hosted.conductor().start(Flagged::run, "o-1").workflowId();
            recorded = ServerExecution.ended(hosted.client(), id, Duration.ofSeconds(60));
        }
        assertEquals("COMPLETED", recorded.status());
        assertFalse(recorded.refs().contains("if_flagged"), "a plain if is code, it is not recorded: " + recorded.refs());

        recorded.assertReplays(Flagged.class); // the code that recorded it
        recorded.assertReplays(Risky.class);
    }
}
