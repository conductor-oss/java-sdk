/*
 * Copyright 2021 Conductor Authors.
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
package com.netflix.conductor.sdk.workflow.executor;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.conductoross.conductor.sdk.ai.CallMcpTool;
import org.conductoross.conductor.sdk.ai.ListMcpTools;
import org.conductoross.conductor.sdk.ai.LlmChatComplete;
import org.conductoross.conductor.sdk.ai.LlmGenerateEmbeddings;
import org.conductoross.conductor.sdk.ai.LlmGetEmbeddings;
import org.conductoross.conductor.sdk.ai.LlmIndexText;
import org.conductoross.conductor.sdk.ai.LlmSearchIndex;
import org.conductoross.conductor.sdk.ai.LlmStoreEmbeddings;
import org.conductoross.conductor.sdk.ai.LlmTextComplete;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.MetadataClient;
import com.netflix.conductor.client.http.TaskClient;
import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.config.ObjectMapperProvider;
import com.netflix.conductor.common.metadata.tasks.TaskDef;
import com.netflix.conductor.common.metadata.tasks.TaskType;
import com.netflix.conductor.common.metadata.workflow.StartWorkflowRequest;
import com.netflix.conductor.common.metadata.workflow.WorkflowDef;
import com.netflix.conductor.common.run.Workflow;
import com.netflix.conductor.sdk.workflow.def.ConductorWorkflow;
import com.netflix.conductor.sdk.workflow.def.tasks.DoWhile;
import com.netflix.conductor.sdk.workflow.def.tasks.Dynamic;
import com.netflix.conductor.sdk.workflow.def.tasks.DynamicFork;
import com.netflix.conductor.sdk.workflow.def.tasks.Event;
import com.netflix.conductor.sdk.workflow.def.tasks.ExclusiveJoin;
import com.netflix.conductor.sdk.workflow.def.tasks.ForkJoin;
import com.netflix.conductor.sdk.workflow.def.tasks.Http;
import com.netflix.conductor.sdk.workflow.def.tasks.JQ;
import com.netflix.conductor.sdk.workflow.def.tasks.Javascript;
import com.netflix.conductor.sdk.workflow.def.tasks.Join;
import com.netflix.conductor.sdk.workflow.def.tasks.SetVariable;
import com.netflix.conductor.sdk.workflow.def.tasks.SimpleTask;
import com.netflix.conductor.sdk.workflow.def.tasks.SubWorkflow;
import com.netflix.conductor.sdk.workflow.def.tasks.Switch;
import com.netflix.conductor.sdk.workflow.def.tasks.TaskRegistry;
import com.netflix.conductor.sdk.workflow.def.tasks.Terminate;
import com.netflix.conductor.sdk.workflow.def.tasks.Wait;
import com.netflix.conductor.sdk.workflow.executor.task.AnnotatedWorkerExecutor;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

public class WorkflowExecutor {

    private final TypeReference<Map<String, Object>> MAP_STRING_OBJECT = new TypeReference<>() {
    };

    private static final Logger LOGGER = LoggerFactory.getLogger(WorkflowExecutor.class);

    private final TypeReference<List<TaskDef>> listOfTaskDefs = new TypeReference<>() {
    };

    private final Map<String, CompletableFuture<Workflow>> runningWorkflowFutures =
            new ConcurrentHashMap<>();

    /**
     * How long a workflow's polls must keep failing before the monitor stops tracking it and fails
     * its future. Long enough for a server restart or failover to pass without failing workflows
     * that are still running.
     */
    static final long DEFAULT_POLL_FAILURE_TIMEOUT_MILLIS = TimeUnit.MINUTES.toMillis(1);

    private volatile long pollFailureTimeoutMillis = DEFAULT_POLL_FAILURE_TIMEOUT_MILLIS;

    // When each workflow's current run of failed polls started, in System.nanoTime() units.
    // Only accessed from the single monitor thread.
    private final Map<String, Long> pollFailingSinceNanos = new HashMap<>();

    private final ObjectMapper objectMapper = new ObjectMapperProvider().getObjectMapper();

    private final TaskClient taskClient;

    private final WorkflowClient workflowClient;

    private final MetadataClient metadataClient;

    private final AnnotatedWorkerExecutor annotatedWorkerExecutor;

    private final ScheduledExecutorService scheduledWorkflowMonitor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r);
        thread.setName("WorkflowExecutor Monitor");
        return thread;
    });

    static {
        initTaskImplementations();
    }

    public static void initTaskImplementations() {
        TaskRegistry.register(TaskType.DO_WHILE.name(), DoWhile.class);
        TaskRegistry.register(TaskType.DYNAMIC.name(), Dynamic.class);
        TaskRegistry.register(TaskType.FORK_JOIN_DYNAMIC.name(), DynamicFork.class);
        TaskRegistry.register(TaskType.FORK_JOIN.name(), ForkJoin.class);
        TaskRegistry.register(TaskType.HTTP.name(), Http.class);
        TaskRegistry.register(TaskType.INLINE.name(), Javascript.class);
        TaskRegistry.register(TaskType.EXCLUSIVE_JOIN.name(), ExclusiveJoin.class);
        TaskRegistry.register(TaskType.JOIN.name(), Join.class);
        TaskRegistry.register(TaskType.JSON_JQ_TRANSFORM.name(), JQ.class);
        TaskRegistry.register(TaskType.SET_VARIABLE.name(), SetVariable.class);
        TaskRegistry.register(TaskType.SIMPLE.name(), SimpleTask.class);
        TaskRegistry.register(TaskType.SUB_WORKFLOW.name(), SubWorkflow.class);
        TaskRegistry.register(TaskType.SWITCH.name(), Switch.class);
        TaskRegistry.register(TaskType.TERMINATE.name(), Terminate.class);
        TaskRegistry.register(TaskType.WAIT.name(), Wait.class);
        TaskRegistry.register(TaskType.EVENT.name(), Event.class);
        // AI / LLM system task types
        TaskRegistry.register(TaskType.LLM_CHAT_COMPLETE.name(), LlmChatComplete.class);
        TaskRegistry.register(TaskType.LLM_TEXT_COMPLETE.name(), LlmTextComplete.class);
        TaskRegistry.register(TaskType.LLM_INDEX_TEXT.name(), LlmIndexText.class);
        TaskRegistry.register(TaskType.LLM_SEARCH_INDEX.name(), LlmSearchIndex.class);
        TaskRegistry.register(TaskType.LLM_GENERATE_EMBEDDINGS.name(), LlmGenerateEmbeddings.class);
        TaskRegistry.register(TaskType.LLM_STORE_EMBEDDINGS.name(), LlmStoreEmbeddings.class);
        TaskRegistry.register(TaskType.LLM_GET_EMBEDDINGS.name(), LlmGetEmbeddings.class);
        // MCP system task types
        TaskRegistry.register(TaskType.LIST_MCP_TOOLS.name(), ListMcpTools.class);
        TaskRegistry.register(TaskType.CALL_MCP_TOOL.name(), CallMcpTool.class);
    }

    public WorkflowExecutor(String url) {
        ConductorClient client = new ConductorClient(url);
        this.taskClient = new TaskClient(client);
        this.workflowClient = new WorkflowClient(client);
        this.metadataClient = new MetadataClient(client);
        this.annotatedWorkerExecutor = new AnnotatedWorkerExecutor(this.taskClient);
        initMonitor();
    }

    public WorkflowExecutor(ConductorClient client, int pollingInterval) {
        this(new TaskClient(client), new WorkflowClient(client), new MetadataClient(client), pollingInterval);
    }

    public WorkflowExecutor(ConductorClient client, AnnotatedWorkerExecutor annotatedWorkerExecutor) {
        this(new TaskClient(client), new WorkflowClient(client), new MetadataClient(client), annotatedWorkerExecutor);
    }

    public WorkflowExecutor(TaskClient taskClient,
                            WorkflowClient workflowClient,
                            MetadataClient metadataClient,
                            int pollingInterval) {
        this.taskClient = taskClient;
        this.workflowClient = workflowClient;
        this.metadataClient = metadataClient;
        this.annotatedWorkerExecutor = new AnnotatedWorkerExecutor(taskClient, pollingInterval);
        initMonitor();
    }

    public WorkflowExecutor(TaskClient taskClient,
                            WorkflowClient workflowClient,
                            MetadataClient metadataClient,
                            AnnotatedWorkerExecutor annotatedWorkerExecutor) {
        this.taskClient = taskClient;
        this.workflowClient = workflowClient;
        this.metadataClient = metadataClient;
        this.annotatedWorkerExecutor = annotatedWorkerExecutor;
        initMonitor();
    }

    private void initMonitor() {
        scheduledWorkflowMonitor.scheduleAtFixedRate(
                () -> {
                    for (Map.Entry<String, CompletableFuture<Workflow>> entry : runningWorkflowFutures.entrySet()) {
                        String workflowId = entry.getKey();
                        CompletableFuture<Workflow> future = entry.getValue();
                        try {
                            Workflow workflow = workflowClient.getWorkflow(workflowId, true);
                            pollFailingSinceNanos.remove(workflowId);
                            if (workflow.getStatus().isTerminal()) {
                                future.complete(workflow);
                                runningWorkflowFutures.remove(workflowId);
                            }
                        } catch (Exception e) {
                            // scheduleAtFixedRate silently kills all future ticks on any uncaught
                            // exception, so this must not escape: one failed poll would otherwise
                            // stop completion tracking for every workflow, forever.
                            long now = System.nanoTime();
                            Long failingSince = pollFailingSinceNanos.putIfAbsent(workflowId, now);
                            if (failingSince == null) {
                                LOGGER.warn("Error polling workflow {} for completion; will retry for up "
                                        + "to {} ms: {}", workflowId, pollFailureTimeoutMillis, e.getMessage());
                                continue;
                            }
                            long failingForMillis = TimeUnit.NANOSECONDS.toMillis(now - failingSince);
                            if (failingForMillis < pollFailureTimeoutMillis) {
                                // Already warned for this run of failures; at the polling interval a
                                // WARN per tick would flood the log during an outage.
                                LOGGER.debug("Still failing to poll workflow {} for completion ({} ms so "
                                        + "far): {}", workflowId, failingForMillis, e.getMessage());
                                continue;
                            }
                            LOGGER.error("Polling workflow {} for completion has failed for {} ms; "
                                    + "completing its future exceptionally", workflowId, failingForMillis, e);
                            pollFailingSinceNanos.remove(workflowId);
                            runningWorkflowFutures.remove(workflowId);
                            future.completeExceptionally(e);
                        }
                    }
                },
                100,
                100,
                TimeUnit.MILLISECONDS);
    }

    // Lets tests shorten the timeout instead of waiting out the default.
    void setPollFailureTimeoutMillis(long pollFailureTimeoutMillis) {
        this.pollFailureTimeoutMillis = pollFailureTimeoutMillis;
    }

    public void initWorkers(String... packagesToScan) {
        annotatedWorkerExecutor.initWorkers(packagesToScan);
    }

    public void initWorkersFromInstances(List<Object> workerInstances) {
        annotatedWorkerExecutor.initWorkersFromInstances(workerInstances);
    }

    public void initWorkersFromClasses(List<? extends Class<?>> classesToScan) {
        annotatedWorkerExecutor.initWorkersFromClasses(classesToScan);
    }

    public CompletableFuture<Workflow> executeWorkflow(String name, Integer version, Object input) {
        CompletableFuture<Workflow> future = new CompletableFuture<>();
        String workflowId = startWorkflow(name, version, input);
        runningWorkflowFutures.put(workflowId, future);
        return future;
    }

    public CompletableFuture<Workflow> executeWorkflow(ConductorWorkflow conductorWorkflow, Object input) {
        CompletableFuture<Workflow> future = new CompletableFuture<>();
        String workflowId = startWorkflow(conductorWorkflow, input);
        runningWorkflowFutures.put(workflowId, future);
        return future;
    }

    public String startWorkflow(ConductorWorkflow conductorWorkflow, Object input) {
        Map<String, Object> inputMap = objectMapper.convertValue(input, MAP_STRING_OBJECT);

        StartWorkflowRequest request = new StartWorkflowRequest();
        request.setInput(inputMap);
        request.setName(conductorWorkflow.getName());
        request.setVersion(conductorWorkflow.getVersion());
        request.setWorkflowDef(conductorWorkflow.toWorkflowDef());

        return workflowClient.startWorkflow(request);
    }

    public String startWorkflow(String name, Integer version, Object input) {
        Map<String, Object> inputMap = objectMapper.convertValue(input, MAP_STRING_OBJECT);

        StartWorkflowRequest request = new StartWorkflowRequest();
        request.setInput(inputMap);
        request.setName(name);
        request.setVersion(version);

        return workflowClient.startWorkflow(request);
    }

    public void loadTaskDefs(String resourcePath) throws IOException {
        InputStream resource = WorkflowExecutor.class.getResourceAsStream(resourcePath);
        if (resource != null) {
            List<TaskDef> taskDefs = objectMapper.readValue(resource, listOfTaskDefs);
            loadMetadata(taskDefs);
        }
    }

    public void loadWorkflowDefs(String resourcePath) throws IOException {
        InputStream resource = WorkflowExecutor.class.getResourceAsStream(resourcePath);
        if (resource != null) {
            WorkflowDef workflowDef = objectMapper.readValue(resource, WorkflowDef.class);
            loadMetadata(workflowDef);
        }
    }

    public void loadMetadata(WorkflowDef workflowDef) {
        metadataClient.registerWorkflowDef(workflowDef);
    }

    public void loadMetadata(List<TaskDef> taskDefs) {
        metadataClient.registerTaskDefs(taskDefs);
    }

    public void shutdown() {
        scheduledWorkflowMonitor.shutdown();
        annotatedWorkerExecutor.shutdown();
    }

    public boolean registerWorkflow(WorkflowDef workflowDef, boolean overwrite) {
        try {
            if (overwrite) {
                metadataClient.updateWorkflowDefs(Arrays.asList(workflowDef));
            } else {
                metadataClient.registerWorkflowDef(workflowDef);
            }
            return true;
        } catch (Exception e) {
            LOGGER.error(e.getMessage(), e);
            return false;
        }
    }

    public MetadataClient getMetadataClient() {
        return metadataClient;
    }

    public TaskClient getTaskClient() {
        return taskClient;
    }
}
