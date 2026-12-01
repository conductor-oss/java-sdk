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
package org.conductoross.conductor.sdk.testing;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.Workers;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.TaskStubs;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;

import com.netflix.conductor.client.http.ConductorClient;


/**
 * Tests for native workflows without a server or Docker. {@link #inMemory()} runs the workflow
 * code in process: tasks call the registered task objects, typically Mockito mocks of the task
 * classes; timers are skipped; HTTP, human, external and LLM steps answer from stubs given here.
 *
 * <p>{@link #inMemoryServer()} runs the same tests through the SDK's real path, as Temporal's test
 * environment does: a Conductor server for native workflows in the test's process, and the real
 * workers, replay and in-memory parking against it over HTTP. Tasks run on the registered task
 * objects as polled worker tasks, continuations are leased, applied and fenced as on a server, and
 * timers are skipped by moving the server's clock while the test waits for a result. Slower than
 * {@link #inMemory()}, and it catches what only the real path can: replay divergence, lanes and
 * joins across continuations, batching, parking.
 *
 * <pre>{@code
 * try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()) {
 *     env.workflows(OrderWorkflow.class);
 *     env.tasks(mock(PaymentTasks.class));
 *     env.http("fraud").respond("{\"flagged\": false}");
 *     OrderResult r = env.start(OrderWorkflow::process, order).result();
 * }
 * }</pre>
 */
public final class DurableTestEnvironment implements AutoCloseable {

    final Map<String, Answer> answers = new HashMap<>();
    private final Map<String, TaskStub> taskStubs = new HashMap<>();
    private final Map<Class<?>, Supplier<?>> factories = new LinkedHashMap<>();
    private final List<Object> taskObjects = new ArrayList<>();
    private final List<Class<?>> workflowTypes = new ArrayList<>();
    private final Map<String, String> settings = new HashMap<>();
    private final boolean realPath;
    private InMemoryServer server;
    private Conductor conductor;
    private Workers host;
    private Duration resultTimeout = Duration.ofSeconds(60);

    private DurableTestEnvironment(boolean realPath) {
        this.realPath = realPath;
    }

    /**
     * The workflow code run in process, tasks called directly. With {@code
     * CONDUCTOR_TEST_ENGINE=server} in the environment (or {@code -Dconductor.test.engine=server}),
     * the same as {@link #inMemoryServer()}: to run a suite written for this through the real path.
     */
    public static DurableTestEnvironment inMemory() {
        String engine = System.getProperty("conductor.test.engine", System.getenv("CONDUCTOR_TEST_ENGINE"));
        return new DurableTestEnvironment("server".equalsIgnoreCase(engine));
    }

    /**
     * The real worker and replay path against a Conductor server for native workflows that runs in
     * the test's process, on a local port: no server or Docker to start. Workflow classes are
     * hosted as a worker hosts them, so list every workflow a test runs, children included, with
     * {@link #workflows}. Polling is every 10 ms; change it, or any other worker setting, with
     * {@link #setting}.
     *
     * <p>One environment hosts at a time in a JVM: starting one stops the host and the server
     * threads of any other (a test that never closed its environment then costs nothing), and an
     * environment used again starts them again, as a restarted worker would. While one hosts,
     * {@code Conductor.now()} in workflow code reads its server's clock. So tests using it do not
     * run in parallel in one JVM.
     */
    public static DurableTestEnvironment inMemoryServer() {
        return new DurableTestEnvironment(true);
    }

    /** A worker setting for {@link #inMemoryServer()}, as {@code Workers.settings} reads it. */
    public DurableTestEnvironment setting(String key, String value) {
        settings.put(key, value);
        return this;
    }

    /** How long {@code result()} waits, in wall-clock time, before it fails with what the server holds. */
    public DurableTestEnvironment resultTimeout(Duration timeout) {
        this.resultTimeout = timeout;
        return this;
    }

    /**
     * How long a continuation offered to the worker that holds the execution in memory waits for it
     * before any worker may take it; 5 seconds, as on a server. {@link #inMemoryServer()} only.
     */
    public DurableTestEnvironment pinTimeout(Duration timeout) {
        server().pinTimeout(timeout);
        return this;
    }

    /**
     * Moves the server's clock forward by {@code duration}: timers, retries and leases due by then
     * fire. {@link #inMemoryServer()} only; {@code result()} also skips idle time by itself.
     */
    public DurableTestEnvironment skip(Duration duration) {
        server().skip(duration);
        return this;
    }

    /**
     * A client of the in-memory server, with the workflows and tasks of this environment hosted:
     * for what the test API does not cover, such as {@code attach} or several clients. {@link
     * #inMemoryServer()} only.
     */
    public Conductor conductor() {
        hosted();
        return conductor;
    }

    InMemoryServer server() {
        if (!realPath) {
            throw new IllegalStateException("only an environment made with inMemoryServer() has a server");
        }
        if (server == null) {
            server = InMemoryServer.start(this);
        } else if (server.stopped()) {
            server.startThreads(); // on a new port: the client is made again
            closeClient();
        }
        return server;
    }

    /** Which client the runs' handles were made from: a new one after a restart of the server. */
    int generation() {
        return generation;
    }

    private int generation;

    private void closeClient() {
        if (conductor != null) {
            conductor.close();
            conductor.client().shutdown();
            conductor = null;
        }
    }

    <A, R> WorkflowHandle<R> attach(Fn1<?, A, R> workflow, String workflowId) {
        hosted();
        return attachTyped(conductor, workflow, workflowId);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <R> WorkflowHandle<R> attachTyped(Conductor conductor, Fn1 workflow, String workflowId) {
        return conductor.attach(workflow, workflowId);
    }

    boolean realPath() {
        return realPath;
    }

    Duration resultTimeout() {
        return resultTimeout;
    }

    /** Starts the host on first use: the workflows and task objects registered so far. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private Workers hosted() {
        if (host == null) {
            // the hosts of environments a test left open stop: each polls and ticks for nothing
            for (DurableTestEnvironment other : HOSTING) {
                if (other != this) {
                    other.suspend();
                }
            }
            InMemoryServer s = server();
            s.resume();
            if (conductor == null) {
                conductor = Conductor.of(ConductorClient.builder().basePath(s.url()).build());
                generation++;
            }
            Workers w = conductor.tasks(taskObjects.toArray());
            for (Class<?> type : workflowTypes) {
                Supplier factory = factories.get(type);
                if (factory != null) {
                    w.workflows((Class) type, factory);
                } else {
                    w.workflows(type);
                }
            }
            w.settings(this::settingOf);
            host = w.start();
            HOSTING.add(this);
            // now() in the code reads the server's clock, which skips the time timers would take
            Replayer.clock(() -> Instant.ofEpochMilli(s.now()));
        }
        return host;
    }

    /** The environments whose host runs now. */
    private static final java.util.Set<DurableTestEnvironment> HOSTING =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Stops this environment's host and its server's clock, as when another environment starts:
     * the server keeps what it holds, and the host starts again when this environment is used, as a
     * worker restarted.
     */
    private void suspend() {
        HOSTING.remove(this);
        Replayer.clock(null);
        Workers stopped = host;
        host = null;
        if (stopped != null) {
            Thread.startVirtualThread(stopped::close);
        }
        closeClient();
        if (server != null) {
            server.stopThreads();
        }
    }

    /** The host runs: started again if another environment stopped it. */
    void ensureHosted() {
        if (realPath) {
            hosted();
        }
    }

    private String settingOf(String key) {
        String value = settings.get(key);
        if (value != null) {
            return value;
        }
        if (key.equals("conductor.workflow.all.pollingInterval") || key.equals("conductor.worker.all.pollingInterval")) {
            return "10";
        }
        return System.getProperty(key);
    }

    /**
     * The workflow classes a test runs, for the reader: every workflow class, listed or not, is
     * created as the host creates it. A constructor taking task classes gets stubs whose calls go
     * to the task objects registered with {@link #tasks}; else its no-argument constructor runs. A
     * constructor that also takes other parameters needs {@link #workflows(Class, Supplier)}.
     */
    public DurableTestEnvironment workflows(Class<?>... types) {
        for (Class<?> type : types) {
            if (!workflowTypes.contains(type)) {
                workflowTypes.add(type);
            }
        }
        return this;
    }

    /** A workflow class created by {@code factory}; {@code Conductor.stub(Tasks.class)} gives it task stubs. */
    public <T> DurableTestEnvironment workflows(Class<T> type, Supplier<T> factory) {
        factories.put(type, factory);
        return workflows(type);
    }

    /** Objects with {@code @WorkerTask} methods; mocks of task classes work. */
    public DurableTestEnvironment tasks(Object... objects) {
        taskObjects.addAll(List.of(objects));
        return this;
    }

    /**
     * A task answered as its worker would answer it, without a task object: for a task whose worker
     * runs in another service or language, called by name ({@code Conductor.task("charge")}) or
     * through a task interface. Given by the task's name, or by a numbered reference name ({@code
     * charge_2}) to answer one call differently. A stub is used before a task object registered
     * with {@link #tasks}.
     *
     * <pre>{@code
     * env.task("charge").respond(Map.of("receipt", "r-1"));
     * env.task("charge_2").terminal("card declined");
     * env.task("quote").answer(input -> Map.of("price", (int) input.get("qty") * 10));
     * }</pre>
     */
    public TaskStub task(String nameOrRef) {
        return taskStubs.computeIfAbsent(nameOrRef, TaskStub::new);
    }

    public HttpStub http(String ref) {
        return new HttpStub(ref);
    }

    public HumanStub human(String ref) {
        return new HumanStub(ref);
    }

    public ExternalStub external(String ref) {
        return new ExternalStub(ref);
    }

    public LlmStub llm(String ref) {
        return new LlmStub(ref);
    }

    /** Answers for an MCP step: a list of {@code McpTool} for listTools, an {@code McpResult} for a call. */
    public OutputStub mcp(String ref) {
        return new OutputStub("mcp:" + ref);
    }

    /** Answers for an agent step: an {@code AgentResult}. */
    public OutputStub agent(String ref) {
        return new OutputStub("agent:" + ref);
    }

    public final class OutputStub {
        private final String key;

        OutputStub(String key) {
            this.key = key;
        }

        public DurableTestEnvironment respond(Object result) {
            answer(key, result, null, false);
            return DurableTestEnvironment.this;
        }

        public DurableTestEnvironment fail(String reason) {
            answer(key, null, reason, false);
            return DurableTestEnvironment.this;
        }
    }

    public <T, A, R> TestRun<R> start(Fn1<T, A, R> workflow, A input) {
        Method method = MethodRefs.resolve(workflow);
        if (realPath) {
            if (!workflowTypes.contains(method.getDeclaringClass())) {
                workflows(method.getDeclaringClass());
                if (host != null) {
                    throw new SetupError(method.getDeclaringClass().getSimpleName()
                            + " was not listed with env.workflows(...) before the first start");
                }
            }
            WorkflowHandle<R> handle = hosted() == null ? null : conductor.start(workflow, input);
            return new TestRun<>(this, method, input, handle, workflow);
        }
        return new TestRun<>(this, method, input, null, null);
    }

    @Override
    public void close() {
        if (HOSTING.remove(this)) {
            Replayer.clock(null);
        }
        if (host != null) {
            host.close();
            host = null;
        }
        closeClient();
        if (server != null) {
            server.close();
        }
    }

    // ------------------------------------------------------------------ internals

    Object newInstance(WorkflowSpec spec) {
        Supplier<?> factory = factories.get(spec.type);
        return factory != null ? factory.get() : spec.newInstance();
    }

    Object runChild(Method childMethod, Object input) {
        WorkflowSpec spec = WorkflowSpec.forMethod(childMethod);
        DirectEngine engine = new DirectEngine(this, "child-" + UUID.randomUUID());
        return DirectEngine.runWorkflow(spec, newInstance(spec), DirectEngine.plainInput(childMethod, input), engine);
    }

    Object taskObjectFor(Class<?> type) {
        for (Object o : taskObjects) {
            if (type.isInstance(o)) {
                return o;
            }
        }
        throw new SetupError("no task object of type " + type.getSimpleName()
                + "; register one with env.tasks(...), or stub its tasks with env.task(name)");
    }

    Map.Entry<Object, Method> taskByName(String name) {
        for (Object o : taskObjects) {
            Method m = TaskStubs.workerMethods(o.getClass()).get(name);
            if (m != null) {
                return Map.entry(o, m);
            }
        }
        throw new SetupError("no @WorkerTask named " + name
                + " among the registered task objects; for a worker that runs elsewhere, stub it with env.task(\""
                + name + "\")");
    }

    static final class Answer {
        Object value;
        String failure;
        boolean timeout;
    }

    private void answer(String key, Object value, String failure, boolean timeout) {
        Answer a = new Answer();
        a.value = value;
        a.failure = failure;
        a.timeout = timeout;
        answers.put(key, a);
    }

    /** Something the test did not set up, such as a task with neither a stub nor a task object. */
    static final class SetupError extends IllegalStateException {
        SetupError(String message) {
            super(message);
        }
    }

    /** How a task's worker answers, in a test: see {@link #task(String)}. */
    public final class TaskStub {
        private final String nameOrRef;
        private Function<Map<String, Object>, Object> answer;

        TaskStub(String nameOrRef) {
            this.nameOrRef = nameOrRef;
        }

        /**
         * The worker's output, for every call: a map is the output, an object's properties are, and
         * any other value is its {@code result}, as for a Java worker's return value.
         */
        public DurableTestEnvironment respond(Object output) {
            answer = input -> output;
            return DurableTestEnvironment.this;
        }

        /**
         * The worker's output, computed from the call's input. A {@link RuntimeException} fails the
         * attempt, which is retried as the server retries the task; a {@link
         * com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException} fails the task
         * at once.
         */
        public DurableTestEnvironment answer(Function<Map<String, Object>, Object> answer) {
            this.answer = answer;
            return DurableTestEnvironment.this;
        }

        /** Every attempt fails: retried as the server retries the task, then the task fails. */
        public DurableTestEnvironment fail(String reason) {
            answer = input -> {
                throw new RuntimeException(reason);
            };
            return DurableTestEnvironment.this;
        }

        /** The task fails at once, with no retries ({@code FAILED_WITH_TERMINAL_ERROR}). */
        public DurableTestEnvironment terminal(String reason) {
            answer = input -> {
                throw new com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException(reason);
            };
            return DurableTestEnvironment.this;
        }

        void requireAnswer() {
            if (answer == null) {
                throw new SetupError("env.task(\"" + nameOrRef + "\") was given no answer");
            }
        }

        Object answer(Map<String, Object> input) {
            return answer.apply(input);
        }
    }

    /**
     * The stub for a task call: one given for its numbered reference name ({@code charge_2}), else
     * for the reference name in the code, else for the task's name.
     */
    TaskStub taskStub(String ref, String explicitRef, String name) {
        TaskStub stub = taskStubs.get(ref);
        if (stub == null && explicitRef != null) {
            stub = taskStubs.get(explicitRef);
        }
        return stub != null ? stub : taskStubs.get(name);
    }

    public final class HttpStub {
        private final String ref;

        HttpStub(String ref) {
            this.ref = ref;
        }

        /** The response body, as JSON text. */
        public DurableTestEnvironment respond(String body) {
            answer("http:" + ref, body, null, false);
            return DurableTestEnvironment.this;
        }

        public DurableTestEnvironment fail(String reason) {
            answer("http:" + ref, null, reason, false);
            return DurableTestEnvironment.this;
        }
    }

    public final class HumanStub {
        private final String ref;

        HumanStub(String ref) {
            this.ref = ref;
        }

        public DurableTestEnvironment answer(Object form) {
            DurableTestEnvironment.this.answer("human:" + ref, form, null, false);
            return DurableTestEnvironment.this;
        }

        public DurableTestEnvironment timeout() {
            DurableTestEnvironment.this.answer("human:" + ref, null, null, true);
            return DurableTestEnvironment.this;
        }
    }

    public final class ExternalStub {
        private final String ref;

        ExternalStub(String ref) {
            this.ref = ref;
        }

        public DurableTestEnvironment complete(Object body) {
            answer("external:" + ref, body, null, false);
            return DurableTestEnvironment.this;
        }

        public DurableTestEnvironment timeout() {
            answer("external:" + ref, null, null, true);
            return DurableTestEnvironment.this;
        }
    }

    public final class LlmStub {
        private final String ref;

        LlmStub(String ref) {
            this.ref = ref;
        }

        public DurableTestEnvironment respond(String text) {
            answer("llm:" + ref, text, null, false);
            return DurableTestEnvironment.this;
        }

        public DurableTestEnvironment fail(String reason) {
            answer("llm:" + ref, null, reason, false);
            return DurableTestEnvironment.this;
        }
    }
}
