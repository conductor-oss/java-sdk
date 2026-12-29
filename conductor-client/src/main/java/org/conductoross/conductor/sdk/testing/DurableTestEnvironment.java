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
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Functions.Fn0;
import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.Functions.Fn2;
import org.conductoross.conductor.sdk.Functions.Fn3;
import org.conductoross.conductor.sdk.Functions.Fn4;
import org.conductoross.conductor.sdk.Functions.Proc0;
import org.conductoross.conductor.sdk.Functions.Proc1;
import org.conductoross.conductor.sdk.Functions.Proc2;
import org.conductoross.conductor.sdk.Functions.Proc3;
import org.conductoross.conductor.sdk.Functions.Proc4;
import org.conductoross.conductor.sdk.LlmCall;
import org.conductoross.conductor.sdk.Workers;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.internal.Json;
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

    // written by the test, read on the in-memory server's thread
    final Map<String, Answer> answers = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, TaskStub> taskStubs = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Class<?>, Supplier<?>> factories = new LinkedHashMap<>();
    private final List<Object> taskObjects = new ArrayList<>();
    private final List<Class<?>> workflowTypes = new ArrayList<>();
    /** The workflow classes run in memory that have tasks of their own, with the object that runs them, once needed. */
    private final Map<Class<?>, Object> ownTaskObjects = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<Class<?>> withOwnTasks = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
    private final Map<String, String> settings = new HashMap<>();
    private final boolean realPath;
    private InMemoryServer server;
    private Conductor conductor;
    private Workers host;
    /** Whether the hosts run: started on first use, stopped by close or by another environment starting. */
    private volatile boolean running;
    private int hostCount = 1;
    private final List<Host> hostList = new ArrayList<>();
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

    /**
     * Hosts the workflows and tasks on {@code count} hosts instead of one, as {@code count} worker
     * processes would: each its own {@code Workers}, with its own client, worker id ({@code
     * host-0}, {@code host-1}, ...) and executions kept in memory. For tests of failover and chaos,
     * with {@link #host(int)} and {@link #chaos(long)}. {@link #inMemoryServer()} only; before the
     * first start.
     */
    public DurableTestEnvironment hosts(int count) {
        if (count < 1) {
            throw new IllegalArgumentException("at least one host");
        }
        if (running) {
            throw new SetupError("hosts(...) is set before the first start");
        }
        server(); // in-memory server only
        hostCount = count;
        return this;
    }

    /** One of the {@link #hosts(int)}, from 0, to kill, start again, cut off or heal. */
    public Host host(int index) {
        if (hostCount < 2) {
            throw new SetupError("host(...) needs two hosts or more: env.hosts(3)");
        }
        hosted();
        return hostList.get(index);
    }

    /** Every host, see {@link #hosts(int)}; empty with a single host. */
    public List<Host> allHosts() {
        hosted();
        return List.copyOf(hostList);
    }

    /** The hosts as they are, without starting anything: for the chaos thread. */
    List<Host> currentHosts() {
        return List.copyOf(hostList);
    }

    private final List<Chaos> chaosRuns = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Random faults on the {@link #hosts(int)} while executions run, from a seed: see {@link
     * Chaos}. Needs at least two hosts: one always stays up. Closing the environment stops it.
     */
    public Chaos chaos(long seed) {
        if (hostCount < 2) {
            throw new SetupError("chaos needs at least two hosts: env.hosts(3)");
        }
        hosted();
        Chaos chaos = new Chaos(this, seed);
        chaosRuns.add(chaos);
        return chaos;
    }

    /**
     * A host of the in-memory server, as a worker process: it can die and come back as a new
     * process, or be cut off from the server and reconnect. Safe to use from several threads.
     */
    public final class Host {
        /** One run of the host's process: what a start makes and a kill ends. */
        private record Process(String key, Conductor client, Workers workers) {
            void closeLater() {
                closing(() -> {
                    workers.close();
                    client.close();
                    client.client().shutdown();
                });
            }
        }

        private final int index;
        private final java.util.concurrent.atomic.AtomicInteger starts = new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicReference<Process> process =
                new java.util.concurrent.atomic.AtomicReference<>();
        /** The key of the process cut off, while it is. */
        private final java.util.concurrent.atomic.AtomicReference<String> cutOff =
                new java.util.concurrent.atomic.AtomicReference<>();

        Host(int index) {
            this.index = index;
        }

        /** {@code host-<index>}: its worker id. */
        public String name() {
            return "host-" + index;
        }

        public boolean up() {
            return process.get() != null;
        }

        public boolean partitioned() {
            return cutOff.get() != null;
        }

        /**
         * Kills it, as a process that died: what it kept in memory is gone, what it sends from now on
         * fails, and what it had taken and not answered is offered to the others at once, as when its
         * leases time out.
         */
        public void kill() {
            Process p = process.getAndSet(null);
            if (p == null) {
                return;
            }
            cutOff.compareAndSet(p.key(), null);
            server.kill(p.key());
            p.closeLater();
        }

        /** Starts it again, as a new process: it keeps nothing of the one before. */
        public void start() {
            if (process.get() != null) {
                return;
            }
            String key = name() + "." + starts.incrementAndGet();
            Conductor client = Conductor.of(ConductorClient.builder().basePath(server.url(key)).build());
            Process p = new Process(key, client, newWorkers(client, name()).startHosting());
            if (!process.compareAndSet(null, p)) {
                p.closeLater(); // started meanwhile by another thread
            }
        }

        /**
         * Cuts it off from the server while it keeps running: its polls find nothing, and what it
         * sends waits until {@link #heal()}, then arrives late. Its leases run out meanwhile, so
         * another host may take over what it held, and its late answers are refused.
         */
        public void partition() {
            Process p = process.get();
            if (p != null && cutOff.compareAndSet(null, p.key())) {
                server.fault(p.key(), InMemoryServer.Fault.PARTITION);
            }
        }

        /** Reconnects it: what it sent while cut off goes through now. */
        public void heal() {
            String key = cutOff.getAndSet(null);
            if (key != null) {
                server.heal(key);
            }
        }

        /** Stops it with the environment: no fault, and the server's threads may be stopping too. */
        void stop() {
            heal();
            Process p = process.getAndSet(null);
            if (p != null) {
                p.closeLater();
            }
        }
    }

    /** A host of this environment's workflows and tasks, not started. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private Workers newWorkers(Conductor client, String workerId) {
        Workers w = client.host().tasks(taskObjects.toArray());
        for (Class<?> type : workflowTypes) {
            Supplier factory = factories.get(type);
            if (factory != null) {
                w.workflows((Class) type, factory);
            } else {
                w.workflows(type);
            }
        }
        w.settings(this::settingOf);
        w.devMode(false); // the same tests wherever they run, CONDUCTOR_DEV set or not
        if (workerId != null) {
            w.workerId(workerId);
        }
        return w;
    }

    /** Waits until the hosts registered every workflow: a start before then finds no definition. */
    private void awaitDefinitions(InMemoryServer s) {
        List<String> names = new ArrayList<>();
        for (Class<?> type : workflowTypes) {
            for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                names.add(spec.name);
            }
        }
        long until = System.currentTimeMillis() + 30_000;
        while (!s.call(() -> s.engine.defs.keySet().containsAll(names))) {
            if (System.currentTimeMillis() > until) {
                throw new IllegalStateException("the hosts did not register " + names + " within 30 s");
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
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
     * A client of the in-memory server, with this environment's workflows and tasks hosted (by it,
     * or with {@link #hosts(int)} by the hosts): for what the test API does not cover, such as
     * {@code attach}. {@link #inMemoryServer()} only. Another environment starting stops it, as
     * it stops this one's hosts.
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

    @SuppressWarnings({"unchecked", "rawtypes"})
    <R> WorkflowHandle<R> attach(java.io.Serializable workflow, String workflowId) {
        hosted();
        return switch (workflow) {
            case Fn0 f -> conductor.attach(f, workflowId);
            case Fn1 f -> conductor.attach(f, workflowId);
            case Fn2 f -> conductor.attach(f, workflowId);
            case Fn3 f -> conductor.attach(f, workflowId);
            case Fn4 f -> conductor.attach(f, workflowId);
            case Proc0 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.attach(f, workflowId);
            case Proc1 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.attach(f, workflowId);
            case Proc2 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.attach(f, workflowId);
            case Proc3 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.attach(f, workflowId);
            case Proc4 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.attach(f, workflowId);
            default -> throw new IllegalArgumentException("not a workflow method reference: " + workflow);
        };
    }

    boolean realPath() {
        return realPath;
    }

    Duration resultTimeout() {
        return resultTimeout;
    }

    /** Starts the hosts on first use: the workflows and task objects registered so far. */
    private DurableTestEnvironment hosted() {
        if (!running) {
            // the hosts of environments a test left open stop: each polls and ticks for nothing
            for (DurableTestEnvironment other : HOSTING) {
                if (other != this) {
                    other.suspend();
                }
            }
            InMemoryServer s = server();
            if (conductor == null) {
                conductor = Conductor.of(ConductorClient.builder().basePath(s.url()).build());
                generation++;
            }
            if (hostCount == 1) {
                host = newWorkers(conductor, null).startHosting();
            } else {
                // the test's client hosts nothing: each host is a process of its own
                if (hostList.isEmpty()) {
                    for (int i = 0; i < hostCount; i++) {
                        hostList.add(new Host(i));
                    }
                }
                for (Host h : hostList) {
                    h.start();
                }
                awaitDefinitions(s);
            }
            running = true;
            HOSTING.add(this);
            // now() in the code reads the server's clock, which skips the time timers would take
            Replayer.clock(() -> Instant.ofEpochMilli(s.now()));
        }
        return this;
    }

    /**
     * Closes a host's workers aside, on a thread of its own. Not a virtual thread: closing waits
     * for the workers' threads while it holds a monitor, which keeps a virtual thread on its
     * carrier, and the in-memory server answers on virtual threads. On a machine of two
     * processors, two hosts closing at once left it none to answer on, and every execution stood
     * still until the closes gave up.
     */
    private static void closing(Runnable close) {
        Thread.ofPlatform().daemon().name("conductor-test-host-close").start(close);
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
        for (Chaos chaos : chaosRuns) {
            chaos.stop();
        }
        Replayer.clock(null);
        running = false;
        Workers stopped = host;
        host = null;
        if (stopped != null) {
            closing(stopped::close);
        }
        for (Host h : hostList) {
            h.stop();
        }
        closeClient();
        if (server != null) {
            server.stopThreads();
        }
    }

    /** The server as it is, for reading what it holds: a stopped one is not started again. */
    InMemoryServer serverAsIs() {
        return server != null ? server : server();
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
                compileIfCompiled(type);
            }
        }
        return this;
    }

    /**
     * A compiled workflow ({@code @Workflow(compiled = true)}) is compiled here, as a host compiles it
     * when it starts: a method the compiler refuses fails the test now, with each line and why. Its
     * runs here run its code, as a native workflow's do; that the compiled graph ends alike is the
     * compiler's to keep.
     */
    @SuppressWarnings("unchecked")
    private void compileIfCompiled(Class<?> type) {
        for (WorkflowSpec spec : WorkflowSpec.of(type)) {
            if (spec.compiled(this::settingOf)) {
                Supplier<?> factory = factories.get(type);
                if (factory != null) {
                    spec.factory((Supplier<Object>) factory);
                }
                org.conductoross.conductor.sdk.internal.compiled.Compiler.compile(spec);
            }
        }
    }

    /** A workflow class created by {@code factory}; {@code Conductor.stub(Tasks.class)} gives it task stubs. */
    public <T> DurableTestEnvironment workflows(Class<T> type, Supplier<T> factory) {
        factories.put(type, factory);
        return workflows(type);
    }

    /**
     * Objects with {@code @WorkerTask} methods; mocks of task classes work. A workflow class's own
     * tasks need none: they run on an instance created for them, unless one is given here.
     */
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
     *
     * On {@link #inMemoryServer()} a stub answers on the server's one thread: keep it quick, and do
     * not wait in it for the workflow.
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

    /**
     * Answers for a child workflow that is not a {@code @Workflow} method here: one called by name
     * ({@code child(name, version, input, R.class)}) or by a definition the code built
     * ({@code child(ref, definition, input, R.class)}). The answer is the child's output, a record
     * or a map, or a value for its {@code result}. Given for the child's reference name, else the
     * name in the code.
     */
    public OutputStub child(String ref) {
        return new OutputStub("child:" + ref);
    }

    /** Answers for an agent step: an {@code AgentResult}. */
    public OutputStub agent(String ref) {
        return new OutputStub("agent:" + ref);
    }

    /**
     * Answers for a vector search ({@code Conductor.search}): a list of {@code SearchCall.Hit}. A
     * document added to an index ({@code Conductor.index}) needs no answer.
     */
    public OutputStub search(String ref) {
        return new OutputStub("search:" + ref);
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
        return startRun(workflow, new Object[] {input});
    }

    /** Starts a workflow that takes no input: {@code env.start(Report::daily)}. */
    public <T, R> TestRun<R> start(Fn0<T, R> workflow) {
        return startRun(workflow, new Object[0]);
    }

    /** Starts a workflow of two parameters: {@code env.start(Transfer::run, from, to)}. */
    public <T, A, B, R> TestRun<R> start(Fn2<T, A, B, R> workflow, A a, B b) {
        return startRun(workflow, new Object[] {a, b});
    }

    /** Starts a workflow of three parameters. */
    public <T, A, B, C, R> TestRun<R> start(Fn3<T, A, B, C, R> workflow, A a, B b, C c) {
        return startRun(workflow, new Object[] {a, b, c});
    }

    /** Starts a workflow of four parameters. */
    public <T, A, B, C, D, R> TestRun<R> start(Fn4<T, A, B, C, D, R> workflow, A a, B b, C c, D d) {
        return startRun(workflow, new Object[] {a, b, c, d});
    }

    /** Starts a workflow that returns nothing. */
    public <T> TestRun<Void> start(Proc0<T> workflow) {
        return startRun(workflow, new Object[0]);
    }

    /** Starts a workflow that returns nothing. */
    public <T, A> TestRun<Void> start(Proc1<T, A> workflow, A input) {
        return startRun(workflow, new Object[] {input});
    }

    /** Starts a workflow that returns nothing. */
    public <T, A, B> TestRun<Void> start(Proc2<T, A, B> workflow, A a, B b) {
        return startRun(workflow, new Object[] {a, b});
    }

    /** Starts a workflow that returns nothing. */
    public <T, A, B, C> TestRun<Void> start(Proc3<T, A, B, C> workflow, A a, B b, C c) {
        return startRun(workflow, new Object[] {a, b, c});
    }

    /** Starts a workflow that returns nothing. */
    public <T, A, B, C, D> TestRun<Void> start(Proc4<T, A, B, C, D> workflow, A a, B b, C c, D d) {
        return startRun(workflow, new Object[] {a, b, c, d});
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private <R> TestRun<R> startRun(java.io.Serializable workflow, Object[] args) {
        Method method = MethodRefs.resolve(workflow);
        Class<?> type = MethodRefs.receiver(workflow); // the class started, which may inherit the method
        WorkflowSpec.startInput(method, args); // as a client checks the arguments, on both engines
        if (realPath) {
            if (!workflowTypes.contains(type)) {
                if (running) {
                    throw new SetupError(type.getSimpleName()
                            + " was not listed with env.workflows(...) before the first start");
                }
                workflows(type);
            }
            hosted();
            WorkflowHandle<R> handle = switch (workflow) {
                case Fn0 f -> conductor.start(f);
                case Fn1 f -> conductor.start(f, args[0]);
                case Fn2 f -> conductor.start(f, args[0], args[1]);
                case Fn3 f -> conductor.start(f, args[0], args[1], args[2]);
                case Fn4 f -> conductor.start(f, args[0], args[1], args[2], args[3]);
                case Proc0 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.start(f);
                case Proc1 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.start(f, args[0]);
                case Proc2 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.start(f, args[0], args[1]);
                case Proc3 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.start(f, args[0], args[1], args[2]);
                case Proc4 f -> (WorkflowHandle<R>) (WorkflowHandle) conductor.start(f, args[0], args[1], args[2], args[3]);
                default -> throw new IllegalArgumentException("not a workflow method reference: " + workflow);
            };
            return new TestRun<>(this, type, method, args, handle, workflow);
        }
        return new TestRun<>(this, type, method, args, null, null);
    }

    @Override
    public void close() {
        for (Chaos chaos : chaosRuns) {
            chaos.stop();
        }
        if (HOSTING.remove(this)) {
            Replayer.clock(null);
        }
        running = false;
        if (host != null) {
            host.close();
            host = null;
        }
        for (Host h : hostList) {
            h.stop();
        }
        closeClient();
        if (server != null) {
            server.close();
        }
    }

    // ------------------------------------------------------------------ internals

    Object newInstance(WorkflowSpec spec) {
        if (TaskStubs.isTaskType(spec.type)) {
            withOwnTasks.add(spec.type);
        }
        Supplier<?> factory = factories.get(spec.type);
        return factory != null ? factory.get() : spec.newInstance();
    }

    Object runChild(Method childMethod, Object[] args) {
        WorkflowSpec spec = WorkflowSpec.forMethod(childMethod);
        DirectEngine engine = new DirectEngine(this, "child-" + UUID.randomUUID());
        return DirectEngine.runWorkflow(spec, newInstance(spec), WorkflowSpec.startInput(childMethod, args), engine);
    }

    Object taskObjectFor(Class<?> type) {
        for (Object o : taskObjects) {
            if (type.isInstance(o)) {
                return o;
            }
        }
        for (Class<?> own : List.copyOf(withOwnTasks)) {
            if (type.isAssignableFrom(own)) {
                return ownTaskObject(own);
            }
        }
        throw new SetupError("no task object of type " + type.getSimpleName()
                + "; register one with env.tasks(...), or stub its tasks with env.task(name)");
    }

    /** The object a workflow class's own tasks run on, as a host creates it. */
    private Object ownTaskObject(Class<?> type) {
        return ownTaskObjects.computeIfAbsent(type, t -> TaskStubs.newTaskObject(t, p -> taskObjects.stream()
                .filter(p.getType()::isInstance)
                .findFirst()
                .orElse(null)));
    }

    Map.Entry<Object, Method> taskByName(String name) {
        for (Object o : taskObjects) {
            Method m = TaskStubs.workerMethods(o.getClass()).get(name);
            if (m != null) {
                return Map.entry(o, m);
            }
        }
        for (Class<?> own : List.copyOf(withOwnTasks)) {
            Method m = TaskStubs.workerMethods(own).get(name);
            if (m != null) {
                return Map.entry(ownTaskObject(own), m);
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
        private volatile Function<Map<String, Object>, Object> answer;

        TaskStub(String nameOrRef) {
            this.nameOrRef = nameOrRef;
        }

        /**
         * The worker's output, for every call: a map is the output, an object's properties are, and
         * any other value is its {@code result}, as for a Java worker's return value. For a task
         * method whose result is named with {@code @OutputParam("hosts")}, the worker's output is
         * {@code {"hosts": ...}}: respond with that map.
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

        /**
         * The model asks for tools instead of answering: {@code callTools(new ToolCall("c1",
         * "order_status", Map.of("orderId", "7")))}. The reply's {@code toolCalls} are these.
         */
        public DurableTestEnvironment callTools(LlmCall.ToolCall... calls) {
            answer("llm:" + ref, new ToolCalls(List.of(calls)), null, false);
            return DurableTestEnvironment.this;
        }

        public DurableTestEnvironment fail(String reason) {
            answer("llm:" + ref, null, reason, false);
            return DurableTestEnvironment.this;
        }
    }

    /** An LLM stub's answer that asks for tools. */
    record ToolCalls(List<LlmCall.ToolCall> calls) {}

    /**
     * An LLM step's output as the server gives it: the answer under {@code result} (parsed when the
     * code asked for JSON), or the tools asked for under {@code toolCalls}; why it stopped; and
     * token counts, here the words of what was sent and of the answer.
     */
    /** The answer as the server keeps it: a JSON object (in a ```json fence or not) as a map, other text as it is. */
    private static Object jsonObjectOr(String text) {
        String body = text.trim();
        if (body.startsWith("```json") && body.endsWith("```")) {
            body = body.substring("```json".length(), body.length() - "```".length()).trim();
        }
        if (!body.startsWith("{")) {
            return text;
        }
        try {
            return Json.MAPPER.readValue(body, Map.class);
        } catch (tools.jackson.core.JacksonException e) {
            return text;
        }
    }

    static Map<String, Object> llmOutput(Object answer, Map<String, Object> input) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (answer instanceof ToolCalls tools) {
            List<Map<String, Object>> calls = new ArrayList<>();
            for (LlmCall.ToolCall c : tools.calls()) {
                Map<String, Object> args = new LinkedHashMap<>(c.arguments());
                args.put("method", c.name()); // as the server adds it
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("taskReferenceName", c.id());
                call.put("name", c.name());
                call.put("type", "SIMPLE");
                call.put("inputParameters", args);
                calls.add(call);
            }
            out.put("result", "");
            out.put("toolCalls", calls);
            out.put("finishReason", "TOOL_CALLS");
        } else {
            Object result = answer;
            if (Boolean.TRUE.equals(input.get("jsonOutput")) && result instanceof String text) {
                result = Waits.parse(text); // a JSON answer, as the server parses it
            } else if (result instanceof String text) {
                // the server reads any answer that is a JSON object into one, asked for or not
                result = jsonObjectOr(text);
            }
            out.put("result", result);
            out.put("finishReason", "STOP");
        }
        out.put("promptTokens", words(Json.plain(input.get("messages"))) + words(input.get("userInput")));
        out.put("completionTokens", answer instanceof String text ? words(text) : 0);
        return out;
    }

    private static int words(Object value) {
        if (value == null) {
            return 0;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? 0 : text.split("\\s+").length;
    }
}
