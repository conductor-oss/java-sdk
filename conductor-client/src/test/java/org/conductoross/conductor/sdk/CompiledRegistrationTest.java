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
package org.conductoross.conductor.sdk;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.Compiler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How compiled workflows are registered: never over a native definition at the same version, a
 * refusal of one workflow keeps neither the others nor their schedules from being registered, and
 * an outage is retried, not taken for an answer.
 */
class CompiledRegistrationTest {

    public static class Tasks {
        @WorkerTask("cr_greet")
        public String greet(@InputParam("name") String name) {
            return "Hello, " + name;
        }
    }

    public static class Compiled {
        private final Tasks tasks;

        public Compiled(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cr_compiled", compiled = true)
        @Schedule(cron = "0 0 * * * *")
        public String run(@InputParam("name") String name) {
            return tasks.greet(name);
        }
    }

    public static class Native {
        private final Tasks tasks;

        public Native(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cr_native")
        @Schedule(cron = "0 0 * * * *")
        public String run(@InputParam("name") String name) {
            return tasks.greet(name);
        }
    }

    private MockWebServer server;
    private ConductorClient client;
    /** The status the server answers a read of each workflow's definition with, and its body. */
    private final Map<String, MockResponse> registered = new ConcurrentHashMap<>();
    /** Workflows whose definition the server refuses, one by one or in a batch. */
    private final List<String> refuses = new CopyOnWriteArrayList<>();
    private final List<RecordedRequest> writes = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath();
                if (request.getMethod().equals("GET") && path.startsWith("/api/metadata/workflow/")) {
                    String name = path.substring("/api/metadata/workflow/".length()).replaceAll("\\?.*", "");
                    return registered.getOrDefault(name, json(404, "{\"message\":\"not found\"}"));
                }
                if (!request.getMethod().equals("GET")) {
                    writes.add(request);
                }
                if (request.getMethod().equals("PUT") && path.startsWith("/api/metadata/workflow")) {
                    String body = request.getBody().clone().readUtf8();
                    if (refuses.stream().anyMatch(n -> body.contains("\"name\":\"" + n + "\""))) {
                        return json(400, "{\"message\":\"refused\"}");
                    }
                    return json(200, "{}");
                }
                String body = path.startsWith("/api/metadata/taskdefs") || path.startsWith("/api/schema") ? "[]" : "{}";
                return json(200, body);
            }
        });
        server.start();
        client = ConductorClient.builder().basePath(server.url("/api").toString()).build();
    }

    @AfterEach
    void stop() throws Exception {
        server.shutdown();
    }

    private static MockResponse json(int status, String body) {
        return new MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body);
    }

    private static Map<String, Object> asNative(String name) {
        return Map.of("name", name, "version", 1, "metadata", Map.of("native", Map.of()));
    }

    private void register(Class<?>... types) {
        List<WorkflowSpec> specs = new ArrayList<>();
        Map<WorkflowSpec, Map<String, Object>> compiled = new IdentityHashMap<>();
        for (Class<?> type : types) {
            for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                specs.add(spec);
                if (spec.compiled(k -> null)) {
                    compiled.put(spec, Compiler.compile(spec).definition);
                }
            }
        }
        Registration.register(client, specs, List.of(), s -> 30, s -> 1, true, compiled);
    }

    /** The names of the workflows each PUT of definitions carried, and the schedules posted. */
    private List<String> written() {
        List<String> out = new ArrayList<>();
        for (RecordedRequest r : writes) {
            String path = r.getPath();
            if (path.startsWith("/api/metadata/workflow") || path.startsWith("/api/scheduler/schedules")) {
                out.add(r.getMethod() + " " + path.replaceAll("\\?.*", ""));
            }
        }
        return out;
    }

    private long schedulesPosted(String workflow) {
        return writes.stream().filter(r -> r.getPath().startsWith("/api/scheduler/schedules"))
                .filter(r -> r.getBody().clone().readUtf8().contains("\"name\":\"" + workflow + "\"")).count();
    }

    @Test
    void aCompiledWorkflowIsNotRegisteredOverANativeOneAndTheOthersAre() throws Exception {
        registered.put("cr_compiled", json(200, Json.MAPPER.writeValueAsString(asNative("cr_compiled"))));
        Registration.Refused refused = assertThrows(Registration.Refused.class, () -> register(Compiled.class, Native.class));
        assertTrue(refused.getMessage().contains("cr_compiled v1: registered as a native workflow"), refused.getMessage());
        // the native workflow and its schedule are registered; the compiled one, and its schedule, are not
        List<RecordedRequest> puts = writes.stream().filter(r -> r.getMethod().equals("PUT")).toList();
        assertEquals(1, puts.size(), written().toString());
        String put = puts.get(0).getBody().clone().readUtf8();
        assertTrue(put.contains("\"name\":\"cr_native\"") && !put.contains("\"name\":\"cr_compiled\""), put);
        assertEquals(1, schedulesPosted("cr_native"));
        assertEquals(0, schedulesPosted("cr_compiled"));
    }

    @Test
    void aCompiledWorkflowTheServerHasNotIsRegisteredCompiled() {
        register(Compiled.class);
        String put = writes.stream().filter(r -> r.getMethod().equals("PUT")).findFirst().orElseThrow().getBody().clone()
                .readUtf8();
        assertTrue(put.contains("\"compiled\"") && !put.contains("\"native\""), put);
        assertEquals(1, schedulesPosted("cr_compiled"));
    }

    @Test
    void anOutageWhileCheckingIsRetriedNotTakenAsNotRegistered() {
        registered.put("cr_compiled", json(503, "{\"message\":\"unavailable\"}"));
        RuntimeException e = assertThrows(RuntimeException.class, () -> register(Compiled.class));
        assertFalse(e instanceof Registration.Refused, e.toString());
        assertTrue(writes.stream().noneMatch(r -> r.getMethod().equals("PUT")), written().toString());
    }

    @Test
    void aDefinitionTheServerRefusesDoesNotKeepTheOthersSchedulesFromBeingRegistered() {
        refuses.add("cr_compiled");
        Registration.Refused refused = assertThrows(Registration.Refused.class, () -> register(Compiled.class, Native.class));
        assertTrue(refused.getMessage().contains("cr_compiled v1"), refused.getMessage());
        assertEquals(1, schedulesPosted("cr_native"));
        assertEquals(0, schedulesPosted("cr_compiled"));
    }

    @Test
    void conductorRegisterRegistersACompiledWorkflowCompiledAndRefusesTheKindChange() throws Exception {
        try (Conductor conductor = Conductor.of(client)) {
            conductor.register(Compiled.class);
            String put = writes.stream().filter(r -> r.getMethod().equals("PUT")).findFirst().orElseThrow().getBody()
                    .clone().readUtf8();
            assertTrue(put.contains("\"compiled\"") && !put.contains("\"native\""), put);

            writes.clear();
            registered.put("cr_compiled", json(200, Json.MAPPER.writeValueAsString(asNative("cr_compiled"))));
            assertThrows(Registration.Refused.class, () -> conductor.register(Compiled.class));
            assertTrue(writes.stream().noneMatch(r -> r.getMethod().equals("PUT")), written().toString());
        }
    }

    @Test
    void theCompiledSettingOverridesTheAnnotationEverywhere() {
        WorkflowSpec nativeSpec = WorkflowSpec.of(Native.class).get(0);
        WorkflowSpec compiledSpec = WorkflowSpec.of(Compiled.class).get(0);
        assertFalse(nativeSpec.compiled(k -> null));
        assertTrue(compiledSpec.compiled(k -> null));
        assertTrue(nativeSpec.compiled(Map.of("conductor.workflow.all.compiled", "true")::get));
        assertFalse(compiledSpec.compiled(Map.of("conductor.workflow.cr_compiled.compiled", "false",
                "conductor.workflow.all.compiled", "true")::get));

        System.setProperty("conductor.workflow.cr_native.compiled", "true");
        try {
            Map<String, Object> def = Conductor.definitions(Native.class).get(0);
            assertTrue(((Map<?, ?>) def.get("metadata")).containsKey("compiled"), def.get("metadata").toString());
        } finally {
            System.clearProperty("conductor.workflow.cr_native.compiled");
        }
    }
}
