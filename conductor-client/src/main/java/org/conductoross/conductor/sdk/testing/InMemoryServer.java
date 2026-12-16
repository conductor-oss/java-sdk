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

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.internal.Json;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.core.JacksonException;

/**
 * A Conductor server for native workflows in the test's own process, on an ephemeral local port:
 * the endpoints the SDK uses (specs/native-workflows/02-protocol.md §10), served from memory. The
 * SDK's real workers, replay and in-memory parking talk to it over HTTP as they would to a server.
 *
 * <p>Everything runs on one engine thread: requests, timers and the queues. Its clock is the wall
 * clock plus what it skipped: while a test waits for a result and nothing is in flight (no
 * continuation or task handed out and unanswered, no message waiting for a worker that polls), the
 * clock jumps to the next timer, retry or delayed message, so a workflow that sleeps for a month
 * finishes at once.
 */
final class InMemoryServer implements AutoCloseable {

    private static final long TICK_MILLIS = 5;
    private static final long POLLER_ACTIVE_MILLIS = 500;
    private static final long ACTIVE_WORKER_MILLIS = 10_000;

    private volatile HttpServer http;
    private volatile ExecutorService requests;
    private volatile ScheduledExecutorService loop;
    private volatile boolean stopped = true;
    final ServerEngine engine;
    private volatile long offset;
    private long seq;
    private final PriorityQueue<Timer> timers =
            new PriorityQueue<>(Comparator.comparingLong((Timer t) -> t.due).thenComparingLong(t -> t.seq));
    private final Map<String, LinkedHashMap<String, Msg>> queues = new HashMap<>();
    private final List<Waiter> waiters = new ArrayList<>();
    private final Map<String, Long> lastPollReal = new HashMap<>();
    private final Map<String, Long> lastPollVirtual = new HashMap<>();
    private final AtomicInteger waitingForResults = new AtomicInteger();
    private volatile long pinTimeoutMillis = 5000;
    private int quietTicks;
    /** Since when (wall clock) the server has been idle with nothing due while a test waits; 0 when not. */
    private volatile long stuckSince;
    /** Requests the server has no route for: what a test would need that is not served. */
    final List<String> unserved = new ArrayList<>();
    /** Fetches of an execution with its tasks ({@code GET /workflow/{id}}): what a replay reads. */
    final Map<String, AtomicInteger> fetches = new ConcurrentHashMap<>();
    /** Faults on the workers whose id starts with the key, and the gate their held requests wait on. */
    private final Map<String, Fault> faults = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Void>> gates = new ConcurrentHashMap<>();

    /** A fault on a worker, as the server sees it. */
    enum Fault {
        /** Cut off: its polls find nothing, and what it sends waits until it is healed. */
        PARTITION,
        /** Its completions of continuations wait until it is healed: a worker stalled before it answered. */
        HOLD_CONTINUATIONS
    }

    /**
     * Puts a fault on a host ({@link #url(String)}'s name), or on the workers whose id starts with
     * {@code key}.
     */
    void fault(String key, Fault fault) {
        gates.computeIfAbsent(key, k -> new CompletableFuture<>());
        faults.put(key, fault);
        if (fault == Fault.PARTITION) {
            call(() -> {
                dropWaitersOf(key); // its polls open now are cut off with it: nothing more is handed to it
                return null;
            });
        }
    }

    private void dropWaitersOf(String key) {
        for (Iterator<Waiter> it = waiters.iterator(); it.hasNext(); ) {
            Waiter w = it.next();
            if (key.equals(w.host) || (w.workerId != null && w.workerId.startsWith(key))) {
                w.result.complete(List.of());
                it.remove();
            }
        }
    }

    /** Hosts that died: what they send is refused, and nothing is handed to them again. */
    private final Set<String> dead = ConcurrentHashMap.newKeySet();

    /**
     * A host dies: its requests fail from now on, and what it had taken and not answered is offered
     * again at once, as when its leases time out (a dead host never answers, so nothing is lost by
     * not waiting them out).
     */
    void kill(String host) {
        dead.add(host);
        CompletableFuture<Void> gate = gates.remove(host);
        if (gate != null) {
            gate.complete(null);
        }
        faults.remove(host);
        call(() -> {
            dropWaitersOf(host);
            long now = now();
            for (LinkedHashMap<String, Msg> q : queues.values()) {
                for (Msg m : q.values()) {
                    if (host.equals(m.holder) && m.handedOut) {
                        m.visibleAt = now;
                        m.handedOut = false;
                        m.holder = null;
                    }
                }
            }
            return null;
        });
    }

    /** Ends a fault (see {@link #fault}): what was sent meanwhile goes through now, late. */
    void heal(String key) {
        faults.remove(key);
        CompletableFuture<Void> gate = gates.remove(key);
        if (gate != null) {
            gate.complete(null);
        }
    }

    private String faulted(String host, String workerId) {
        for (String key : faults.keySet()) {
            if (key.equals(host) || (workerId != null && workerId.startsWith(key))) {
                return key;
            }
        }
        return null;
    }

    /**
     * Holds a request of a faulted host or worker until it is healed; a host killed meanwhile never
     * gets it through.
     */
    private void holdIfFaulted(String host, String workerId, boolean continuation) {
        String prefix = faulted(host, workerId);
        Fault fault = prefix == null ? null : faults.get(prefix);
        if (fault == Fault.PARTITION || (fault == Fault.HOLD_CONTINUATIONS && continuation)) {
            CompletableFuture<Void> gate = gates.get(prefix);
            if (gate != null) {
                gate.join();
            }
        }
        if (host != null && dead.contains(host)) {
            throw new ServerEngine.HttpError(503, "host " + host + " is down");
        }
    }

    private boolean partitioned(String host, String workerId) {
        String key = faulted(host, workerId);
        return key != null && faults.get(key) == Fault.PARTITION;
    }

    private record Timer(long due, long seq, Runnable task) {}

    private static final class Msg {
        long visibleAt;
        final long seq;
        boolean handedOut;
        /** The host, or else the worker, it was handed out to. */
        String holder;

        Msg(long visibleAt, long seq) {
            this.visibleAt = visibleAt;
            this.seq = seq;
        }
    }

    private static final class Waiter {
        final String queue;
        final String type;
        final String workerId;
        final String host;
        final int count;
        final long deadline;
        final CompletableFuture<List<Map<String, Object>>> result = new CompletableFuture<>();

        Waiter(String queue, String type, String workerId, String host, int count, long deadline) {
            this.queue = queue;
            this.type = type;
            this.workerId = workerId;
            this.host = host;
            this.count = count;
            this.deadline = deadline;
        }
    }

    private InMemoryServer(DurableTestEnvironment env) throws IOException {
        this.engine = new ServerEngine(this, env);
        startThreads();
    }

    /**
     * Serves again, on a new local port, from what the server holds: after {@link #stopThreads}.
     * Clients of the old port need to be made again.
     */
    void startThreads() {
        if (!stopped) {
            return;
        }
        try {
            requests = Executors.newVirtualThreadPerTaskExecutor();
            loop = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "in-memory-conductor");
                t.setDaemon(true);
                return t;
            });
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.setExecutor(requests);
            server.start();
            http = server;
            stopped = false;
            loop.scheduleWithFixedDelay(this::tick, TICK_MILLIS, TICK_MILLIS, TimeUnit.MILLISECONDS);
        } catch (IOException e) {
            throw new IllegalStateException("cannot start the in-memory server", e);
        }
    }

    /**
     * Stops serving and every thread of the server; what it holds stays, for {@link
     * #startThreads}. A test that left its environment open costs nothing then.
     */
    void stopThreads() {
        if (stopped) {
            return;
        }
        stopped = true;
        http.stop(0);
        loop.shutdownNow();
        requests.shutdownNow();
        try {
            loop.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (Waiter w : waiters) {
            w.result.complete(List.of());
        }
        waiters.clear();
    }

    boolean stopped() {
        return stopped;
    }

    static InMemoryServer start(DurableTestEnvironment env) {
        try {
            return new InMemoryServer(env);
        } catch (IOException e) {
            throw new IllegalStateException("cannot start the in-memory server", e);
        }
    }

    /**
     * The API base URL for a host named {@code host}: its requests say which host sent them, so a
     * host can be cut off or killed apart from the others in this process.
     */
    String url(String host) {
        return "http://127.0.0.1:" + http.getAddress().getPort() + "/h/" + host + "/api";
    }

    /** The API base URL, for {@code ConductorClient.builder().basePath(...)}. */
    String url() {
        return "http://127.0.0.1:" + http.getAddress().getPort() + "/api";
    }

    /** The server's clock: the wall clock plus every jump it made. */
    long now() {
        return System.currentTimeMillis() + offset;
    }

    long pinTimeoutMillis() {
        return pinTimeoutMillis;
    }

    void pinTimeout(Duration timeout) {
        pinTimeoutMillis = timeout.toMillis();
    }

    /**
     * Runs on the engine thread and waits for it. With the server's threads stopped, nothing else
     * touches its state, and the work runs on the calling thread: reading what a stopped server
     * holds does not start it again.
     */
    <T> T call(Callable<T> work) {
        if (stopped) {
            try {
                return work.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        try {
            return loop.submit(() -> {
                T value = work.call();
                serveWaiters();
                return value;
            }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(e.getCause());
        }
    }

    /** Moves the clock forward, as if that much time passed; timers due by then fire. */
    void skip(Duration duration) {
        call(() -> {
            offset += duration.toMillis();
            tick();
            return null;
        });
    }

    /** While a test waits for a result, the clock may jump over idle time. */
    void waitingForResult(boolean waiting) {
        if (waiting) {
            waitingForResults.incrementAndGet();
        } else {
            waitingForResults.decrementAndGet();
        }
    }

    @Override
    public void close() {
        stopThreads();
    }

    // ------------------------------------------------------------------ timers and queues (engine thread)

    void at(long dueVirtual, Runnable task) {
        timers.add(new Timer(dueVirtual, ++seq, task));
    }

    /** Adds a message unless the queue has it already (pushIfNotExists). */
    void push(String queue, String id, long delayMillis) {
        queues.computeIfAbsent(queue, q -> new LinkedHashMap<>()).computeIfAbsent(id, i -> new Msg(now() + delayMillis, ++seq));
    }

    void remove(String queue, String id) {
        LinkedHashMap<String, Msg> q = queues.get(queue);
        if (q != null) {
            q.remove(id);
        }
    }

    void setUnackTimeout(String queue, String id, long millis) {
        LinkedHashMap<String, Msg> q = queues.get(queue);
        Msg m = q == null ? null : q.get(id);
        if (m != null) {
            m.visibleAt = now() + millis;
            m.handedOut = millis > 0;
        }
    }

    private List<String> pop(String queue, int count) {
        LinkedHashMap<String, Msg> q = queues.get(queue);
        if (q == null || q.isEmpty()) {
            return List.of();
        }
        long now = now();
        List<Map.Entry<String, Msg>> visible = new ArrayList<>();
        for (Map.Entry<String, Msg> e : q.entrySet()) {
            if (e.getValue().visibleAt <= now) {
                visible.add(e);
            }
        }
        visible.sort(Comparator.comparingLong((Map.Entry<String, Msg> e) -> e.getValue().visibleAt)
                .thenComparingLong(e -> e.getValue().seq));
        List<String> ids = new ArrayList<>();
        for (Map.Entry<String, Msg> e : visible.subList(0, Math.min(count, visible.size()))) {
            e.getValue().visibleAt = now + 60_000;
            e.getValue().handedOut = true;
            ids.add(e.getKey());
        }
        return ids;
    }

    private boolean hasVisible(String queue) {
        LinkedHashMap<String, Msg> q = queues.get(queue);
        if (q == null) {
            return false;
        }
        long now = now();
        for (Msg m : q.values()) {
            if (m.visibleAt <= now) {
                return true;
            }
        }
        return false;
    }

    /** A worker of this type in this domain answered or polled: it counts as polling its queue. */
    void polled(String type, String domain) {
        lastPollVirtual.put(type + "|" + (domain == null ? "" : domain), now());
    }

    /** Whether a worker polled this domain's queue of the type lately, as a task domain counts as active. */
    boolean polledLately(String type, String domain) {
        String queue = domain + ":" + type;
        for (Waiter w : waiters) {
            if (w.queue.equals(queue)) {
                return true;
            }
        }
        Long last = lastPollVirtual.get(type + "|" + domain);
        return last != null && last > now() - ACTIVE_WORKER_MILLIS;
    }

    private List<Map<String, Object>> pollNow(String queue, String type, String workerId, String host, int count) {
        if (host != null && dead.contains(host)) {
            return List.of(); // killed after its poll arrived: nothing is handed to it
        }
        lastPollReal.put(queue, System.currentTimeMillis());
        int domainEnd = queue.indexOf(':');
        polled(type, domainEnd < 0 ? null : queue.substring(0, domainEnd));
        List<Map<String, Object>> tasks = new ArrayList<>();
        while (tasks.size() < count) {
            List<String> ids = pop(queue, count - tasks.size());
            if (ids.isEmpty()) {
                break;
            }
            for (String id : ids) {
                Map<String, Object> task = engine.lease(queue, id, type, workerId);
                if (task != null) {
                    tasks.add(task);
                    LinkedHashMap<String, Msg> q = queues.get(queue);
                    Msg m = q == null ? null : q.get(id);
                    if (m != null) {
                        m.holder = host != null ? host : workerId;
                    }
                    if (domainEnd >= 0) {
                        // taken from a pinned queue: the copy waiting on the shared queue is the same lease
                        LinkedHashMap<String, Msg> shared = queues.get(queue.substring(domainEnd + 1));
                        Msg copy = shared == null ? null : shared.get(id);
                        if (copy != null) {
                            copy.holder = host != null ? host : workerId;
                        }
                    }
                }
            }
        }
        return tasks;
    }

    private void serveWaiters() {
        long real = System.currentTimeMillis();
        for (Iterator<Waiter> it = waiters.iterator(); it.hasNext(); ) {
            Waiter w = it.next();
            if (w.result.isDone()) {
                it.remove();
                continue;
            }
            if (hasVisible(w.queue)) {
                List<Map<String, Object>> tasks = pollNow(w.queue, w.type, w.workerId, w.host, w.count);
                if (!tasks.isEmpty()) {
                    w.result.complete(tasks);
                    it.remove();
                    continue;
                }
            }
            if (real >= w.deadline) {
                w.result.complete(List.of());
                it.remove();
            }
        }
    }

    private void tick() {
        try {
            long now = now();
            while (!timers.isEmpty() && timers.peek().due <= now) {
                Timer t = timers.poll();
                try {
                    t.task.run();
                } catch (RuntimeException e) {
                    engine.problems.add("a timer failed: " + e);
                }
            }
            serveWaiters();
            maybeSkip();
        } catch (RuntimeException e) {
            engine.problems.add("the engine loop failed: " + e);
        }
    }

    /**
     * Jumps the clock to the next thing due, while a test waits for a result and the server has
     * been idle for a few ticks: nothing handed out and unanswered, no message visible to a worker
     * that polls.
     */
    private void maybeSkip() {
        if (waitingForResults.get() == 0 || !idle()) {
            quietTicks = 0;
            stuckSince = 0;
            return;
        }
        if (++quietTicks < 4) {
            return;
        }
        quietTicks = 0;
        long now = now();
        long next = Long.MAX_VALUE;
        if (!timers.isEmpty()) {
            next = timers.peek().due;
        }
        for (LinkedHashMap<String, Msg> q : queues.values()) {
            for (Msg m : q.values()) {
                // a delayed message, or a lease held by a host that is down or cut off: it runs out
                if ((!m.handedOut || unanswerable(m.holder)) && m.visibleAt > now) {
                    next = Math.min(next, m.visibleAt);
                }
            }
        }
        if (next != Long.MAX_VALUE && next > now) {
            offset += next - now;
            stuckSince = 0;
        } else if (next == Long.MAX_VALUE && stuckSince == 0) {
            stuckSince = System.currentTimeMillis();
        }
    }

    /**
     * Whether a waiting test can never get its result: for a second the server has had nothing in
     * flight, nothing a worker polls for, and nothing due.
     */
    boolean stuck() {
        long since = stuckSince;
        return since != 0 && System.currentTimeMillis() - since > 1000;
    }

    private boolean idle() {
        long now = now();
        long real = System.currentTimeMillis();
        for (Map.Entry<String, LinkedHashMap<String, Msg>> q : queues.entrySet()) {
            boolean polled = pollerActive(q.getKey(), real);
            for (Msg m : q.getValue().values()) {
                if (m.handedOut && m.visibleAt > now && !unanswerable(m.holder)) {
                    return false; // handed out and not answered yet
                }
                if (m.visibleAt <= now && polled) {
                    return false; // a worker will take it
                }
            }
        }
        return true;
    }

    /** Whether what was handed out to this host or worker can be answered now: it is not dead or cut off. */
    private boolean unanswerable(String holder) {
        if (holder == null) {
            return false;
        }
        if (dead.contains(holder)) {
            return true;
        }
        String key = faulted(holder, holder);
        return key != null && faults.get(key) == Fault.PARTITION;
    }

    private boolean pollerActive(String queue, long real) {
        for (Waiter w : waiters) {
            if (w.queue.equals(queue)) {
                return true;
            }
        }
        Long last = lastPollReal.get(queue);
        return last != null && real - last < POLLER_ACTIVE_MILLIS;
    }

    /** What the server holds for an execution, for a test that timed out waiting for it. */
    String describe(String workflowId) {
        return call(() -> {
            StringBuilder sb = new StringBuilder();
            ServerEngine.Run run = engine.runs.get(workflowId);
            if (run == null) {
                return "no execution " + workflowId;
            }
            sb.append(run.name).append(' ').append(run.status);
            if (run.reason != null) {
                sb.append(" (").append(run.reason).append(')');
            }
            for (ServerEngine.Row row : run.rows) {
                sb.append("\n  ").append(row.ref).append(' ').append(row.status)
                        .append(" in=").append(abbreviate(row.input)).append(" out=").append(abbreviate(row.output));
                if (row.reason != null) {
                    sb.append(" (").append(row.reason).append(')');
                }
                if (row.queue != null && !row.terminal()) {
                    sb.append(" in queue ").append(row.queue);
                    if (!pollerActive(row.queue, System.currentTimeMillis())) {
                        sb.append(", which no worker polls: register a task object with a @WorkerTask(\"")
                                .append(row.name).append("\") method with env.tasks(...), or stub it with env.task(\"")
                                .append(row.name).append("\")");
                    }
                } else if (!row.terminal()) {
                    sb.append(" (").append(row.type).append(')');
                }
            }
            for (String p : engine.problems) {
                sb.append("\n  problem: ").append(p);
            }
            for (String u : unserved) {
                sb.append("\n  not served: ").append(u);
            }
            return sb.toString();
        });
    }

    private static String abbreviate(Object value) {
        String s = String.valueOf(value);
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    // ------------------------------------------------------------------ HTTP

    private record Reply(int status, String contentType, byte[] body) {
        static Reply json(Object value) {
            try {
                return new Reply(200, "application/json", Json.MAPPER.writeValueAsBytes(value));
            } catch (JacksonException e) {
                throw new IllegalStateException(e);
            }
        }

        static Reply text(String value) {
            return new Reply(200, "text/plain", value.getBytes(StandardCharsets.UTF_8));
        }

        static Reply empty() {
            return new Reply(204, null, new byte[0]);
        }
    }

    private void handle(HttpExchange exchange) {
        Reply reply;
        try {
            reply = route(exchange);
        } catch (ServerEngine.HttpError e) {
            reply = error(e.status, e.getMessage());
        } catch (RuntimeException | IOException e) {
            reply = error(500, String.valueOf(e));
        }
        try (exchange) {
            if (reply.contentType != null) {
                exchange.getResponseHeaders().set("Content-Type", reply.contentType);
            }
            if (reply.status == 204) {
                exchange.sendResponseHeaders(204, -1);
            } else {
                exchange.sendResponseHeaders(reply.status, reply.body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(reply.body);
                }
            }
        } catch (IOException e) {
            // the client went away
        }
    }

    private static Reply error(int status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("message", message);
        Reply json = Reply.json(body);
        return new Reply(status, json.contentType, json.body);
    }

    @SuppressWarnings("unchecked")
    private Reply route(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        URI uri = exchange.getRequestURI();
        String full = uri.getPath();
        String host = null;
        if (full.startsWith("/h/")) {
            int end = full.indexOf('/', 3);
            host = full.substring(3, end);
            full = full.substring(end);
            if (dead.contains(host)) {
                throw new ServerEngine.HttpError(503, "host " + host + " is down");
            }
        }
        String path = full.startsWith("/api") ? full.substring(4) : full;
        Map<String, String> query = query(uri.getRawQuery());
        byte[] raw = exchange.getRequestBody().readAllBytes();
        Object body = raw.length == 0 ? null : readBody(raw);
        String[] p = path.replaceAll("^/+", "").split("/");

        if (path.equals("/metadata/workflow") && method.equals("PUT")) {
            call(() -> {
                engine.putWorkflowDefs(body);
                return null;
            });
            return Reply.json(Map.of());
        }
        if (path.equals("/metadata/taskdefs") && method.equals("POST")) {
            call(() -> {
                engine.putTaskDefs(body);
                return null;
            });
            return Reply.json(Map.of());
        }
        if (path.equals("/metadata/taskdefs") && method.equals("GET")) {
            return Reply.json(call(() -> new ArrayList<>(engine.taskDefs.values())));
        }
        if (path.equals("/schema")) {
            return method.equals("GET") ? Reply.json(List.of()) : Reply.json(Map.of()); // accepted, not kept
        }
        if (path.equals("/scheduler/schedules") && method.equals("POST")) {
            return Reply.json(Map.of()); // @Schedule: accepted, never run
        }
        if (path.equals("/workflow") && method.equals("POST")) {
            return Reply.text(call(() -> engine.start((Map<String, Object>) body)));
        }
        if (path.equals("/workflow/search") && method.equals("GET")) {
            int start = Integer.parseInt(query.getOrDefault("start", "0"));
            int size = Integer.parseInt(query.getOrDefault("size", "100"));
            return Reply.json(call(() -> engine.search(query.get("query"), query.get("freeText"), start, size)));
        }
        if (p.length == 3 && p[0].equals("workflow")
                && (method + " " + p[2]).matches("PUT pause|PUT resume|POST restart|POST retry")) {
            call(() -> {
                switch (p[2]) {
                    case "pause" -> engine.pause(p[1]);
                    case "resume" -> engine.resume(p[1]);
                    case "retry" -> engine.retry(p[1]);
                    default -> engine.restart(p[1]);
                }
                return null;
            });
            return Reply.empty();
        }
        if (p.length == 3 && p[0].equals("workflow") && p[2].equals("rerun") && method.equals("POST")) {
            Object from = body instanceof Map<?, ?> request ? request.get("reRunFromTaskId") : null;
            call(() -> {
                engine.rerun(p[1], from == null ? null : from.toString());
                return null;
            });
            return Reply.text(p[1]);
        }
        if (p.length == 2 && p[0].equals("workflow") && method.equals("GET")) {
            boolean tasks = !"false".equals(query.get("includeTasks"));
            if (tasks) {
                fetches.computeIfAbsent(p[1], k -> new AtomicInteger()).incrementAndGet();
            }
            return Reply.json(call(() -> engine.workflowJson(p[1], tasks)));
        }
        if (p.length == 2 && p[0].equals("workflow") && method.equals("DELETE")) {
            String reason = query.getOrDefault("reason", "terminated");
            call(() -> {
                engine.terminate(p[1], reason);
                return null;
            });
            return Reply.empty();
        }
        if (p.length == 3 && p[0].equals("workflow") && p[2].equals("messages") && method.equals("POST")) {
            call(() -> {
                engine.message(p[1], (Map<String, Object>) body);
                return null;
            });
            return Reply.text("ok");
        }
        if (p.length == 4 && p[0].equals("tasks") && p[1].equals("poll") && p[2].equals("batch") && method.equals("GET")) {
            if (partitioned(host, query.get("workerid"))) {
                sleepQuietly(Math.min(100, query.get("timeout") == null ? 100 : Long.parseLong(query.get("timeout"))));
                return Reply.json(List.of()); // cut off: it reaches nothing
            }
            return Reply.json(poll(p[3], query, host));
        }
        if (path.equals("/tasks") && method.equals("POST")) {
            Map<String, Object> result = (Map<String, Object>) body;
            holdIfFaulted(host, (String) result.get("workerId"),
                    result.get("outputData") instanceof Map<?, ?> out && out.containsKey("protocol"));
            call(() -> {
                engine.update(result);
                return null;
            });
            return Reply.text(String.valueOf(result.get("taskId")));
        }
        if (path.equals("/tasks/update-v2") && method.equals("POST")) {
            Map<String, Object> result = (Map<String, Object>) body;
            holdIfFaulted(host, (String) result.get("workerId"),
                    result.get("outputData") instanceof Map<?, ?> out && out.containsKey("protocol"));
            call(() -> {
                engine.update(result);
                return null;
            });
            return Reply.empty(); // hands back no next task: the worker's own poll takes it
        }
        if (p.length == 4 && p[0].equals("tasks") && method.equals("POST")) {
            Map<String, Object> output = body instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
            call(() -> {
                engine.completeByRef(p[1], p[2], p[3], output);
                return null;
            });
            return Reply.text("ok");
        }
        if (p.length == 3 && p[0].equals("tasks") && p[2].equals("log") && method.equals("POST")) {
            return Reply.text("true"); // Workers logs a lane's error on its task
        }
        String what = method + " " + path;
        call(() -> unserved.add(what));
        throw new ServerEngine.HttpError(404, "the in-memory server does not serve " + what);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Object readBody(byte[] raw) {
        try {
            return Json.MAPPER.readValue(raw, Object.class);
        } catch (JacksonException e) {
            return new String(raw, StandardCharsets.UTF_8);
        }
    }

    /** A batch poll: what is visible now, else a long poll for up to its timeout. */
    private List<Map<String, Object>> poll(String type, Map<String, String> query, String host) {
        String domain = query.get("domain");
        String queue = domain == null || domain.isBlank() ? type : domain + ":" + type;
        String workerId = query.get("workerid");
        int count = query.get("count") == null ? 1 : Integer.parseInt(query.get("count"));
        long timeout = query.get("timeout") == null ? 100 : Long.parseLong(query.get("timeout"));
        CompletableFuture<List<Map<String, Object>>> result = call(() -> {
            List<Map<String, Object>> tasks = pollNow(queue, type, workerId, host, count);
            if (!tasks.isEmpty() || timeout <= 0) {
                return CompletableFuture.completedFuture(tasks);
            }
            if (host != null && dead.contains(host)) {
                return CompletableFuture.completedFuture(List.<Map<String, Object>>of());
            }
            Waiter w = new Waiter(queue, type, workerId, host, count, System.currentTimeMillis() + timeout);
            waiters.add(w);
            return w.result;
        });
        try {
            return result.get(timeout + 1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (ExecutionException | TimeoutException e) {
            return List.of();
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> q = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return q;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            q.put(k, v);
        }
        return q;
    }
}
