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
package servertest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.testing.DurableReplay;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.ConductorClientRequest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/** An execution as the server recorded it, with its tasks, read over the REST API. */
public record ServerExecution(Map<String, Object> workflow) {

    public static ServerExecution of(ConductorClient client, String workflowId) {
        return new ServerExecution(get(client, "/workflow/" + workflowId, true, new TypeReference<>() {}));
    }

    /** The execution once it is no longer RUNNING, read every 100 ms until {@code timeout}. */
    public static ServerExecution ended(ConductorClient client, String workflowId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            ServerExecution execution = of(client, workflowId);
            if (!"RUNNING".equals(execution.status()) || System.nanoTime() > deadline) {
                return execution;
            }
            Thread.sleep(100);
        }
    }

    public String status() {
        return String.valueOf(workflow.get("status"));
    }

    public String reason() {
        return String.valueOf(workflow.get("reasonForIncompletion"));
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> tasks() {
        return (List<Map<String, Object>>) workflow.get("tasks");
    }

    /** The reference names of the tasks, in the order they were scheduled. */
    public List<String> refs() {
        return tasks().stream().map(t -> String.valueOf(t.get("referenceTaskName"))).toList();
    }

    /** The last attempt of the task with this reference name. */
    public Map<String, Object> task(String ref) {
        return tasks().stream().filter(t -> ref.equals(t.get("referenceTaskName"))).reduce((a, b) -> b)
                .orElseThrow(() -> new AssertionError("no task " + ref + " in " + refs()));
    }

    /** The log lines of a task. */
    public static List<String> logs(ConductorClient client, String taskId) {
        List<Map<String, Object>> logs = get(client, "/tasks/" + taskId + "/log", false, new TypeReference<>() {});
        return logs == null ? List.of() : logs.stream().map(l -> String.valueOf(l.get("log"))).toList();
    }

    /** Runs {@code type}'s code again against this execution, as a worker does; throws on any difference. */
    public void assertReplays(Class<?> type) throws Exception {
        Path file = Files.createTempDirectory("replay").resolve(workflow.get("workflowId") + ".json");
        Files.writeString(file, new ObjectMapper().writeValueAsString(workflow));
        DurableReplay.assertCompatible(type, file);
    }

    private static <T> T get(ConductorClient client, String path, boolean includeTasks, TypeReference<T> type) {
        ConductorClientRequest.Builder request =
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path(path);
        if (includeTasks) {
            request.addQueryParam("includeTasks", true);
        }
        return client.execute(request.build(), type).getData();
    }
}
