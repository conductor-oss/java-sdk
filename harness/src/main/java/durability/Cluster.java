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

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * A Conductor cluster on this machine, for tests that kill its parts: several servers (the server
 * jar, each its own process) sharing one Postgres database (the database, the queues, the index
 * and the execution lock), a round-robin load balancer in front of them that skips a server that
 * is down, and worker processes that reach the servers through the balancer only.
 *
 * <pre>
 *   driver, workers  ->  balancer  ->  server 0, server 1, server 2  ->  Postgres
 * </pre>
 *
 * The database is a Postgres of its own: a data directory made with {@code initdb} under the
 * output directory, on a free port, removed when the cluster closes. It needs the Postgres
 * binaries ({@code initdb}, {@code postgres}) on this machine and touches no other database.
 * Nothing here uses port 8080: every port is a free one the system hands out.
 *
 * <p>A server or a worker is killed with SIGKILL, as a pod that is deleted without notice or a
 * machine that loses power: no shutdown hook runs, nothing is flushed.
 */
public final class Cluster implements AutoCloseable {

    /** How the cluster is built. */
    public record Settings(String serverJar, String serverJava, String postgresBin, Path out, int servers, int workers,
            String workerMain, Map<String, String> workerEnvironment, List<String> serverArguments) {}

    private final Settings settings;
    private final Path out;
    private final int databasePort;
    private Process database;
    private final List<ServerNode> servers = new ArrayList<>();
    private Proxy balancer;
    private int balancerPort;
    private Processes.Workers workers;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private volatile boolean closed;

    private static final class ServerNode {
        final int index;
        final int port;
        volatile Process process;
        int starts;

        ServerNode(int index, int port) {
            this.index = index;
            this.port = port;
        }
    }

    private Cluster(Settings settings) throws IOException {
        this.settings = settings;
        this.out = Files.createDirectories(settings.out().toAbsolutePath());
        this.databasePort = freePort();
    }

    /**
     * Starts the database, the servers (the first alone, so that one server creates the schema),
     * the balancer and the workers. Returns when every server answers its health check; the
     * workers register their definitions after that, which {@link #awaitWorkers} waits for.
     */
    public static Cluster start(Settings settings) throws IOException {
        Cluster cluster = new Cluster(settings);
        Runtime.getRuntime().addShutdownHook(new Thread(cluster::close));
        try {
            cluster.startDatabase();
            for (int i = 0; i < settings.servers(); i++) {
                cluster.servers.add(new ServerNode(i, freePort()));
            }
            cluster.startServer(0);
            cluster.awaitServer(0, Duration.ofMinutes(2));
            for (int i = 1; i < settings.servers(); i++) {
                cluster.startServer(i);
            }
            for (int i = 1; i < settings.servers(); i++) {
                cluster.awaitServer(i, Duration.ofMinutes(2));
            }
            cluster.balancerPort = freePort();
            cluster.balancer = new Proxy(cluster.balancerPort, "127.0.0.1",
                    cluster.servers.stream().map(s -> s.port).toList());
            cluster.workers = new Processes.Workers(settings.workers(), cluster.api(), cluster.out,
                    settings.workerEnvironment(), settings.workerMain());
            Files.createDirectories(cluster.out.resolve("ledger"));
            cluster.workers.startAll();
            return cluster;
        } catch (IOException | RuntimeException e) {
            cluster.close();
            throw e;
        }
    }

    /** The API as every client sees it: through the balancer. */
    public String api() {
        return "http://127.0.0.1:" + balancerPort + "/api";
    }

    public Path out() {
        return out;
    }

    /** The port of the cluster's Postgres, to look at it: {@code psql -h 127.0.0.1 -p <port> -U conductor postgres}. */
    public int databasePort() {
        return databasePort;
    }

    // ---------------------------------------------------------------- servers

    public int serverCount() {
        return servers.size();
    }

    public boolean serverAlive(int index) {
        Process p = servers.get(index).process;
        return p != null && p.isAlive();
    }

    public boolean serverHealthy(int index) {
        try {
            HttpResponse<Void> r = http.send(HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:" + servers.get(index).port + "/health"))
                    .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.discarding());
            return r.statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public long healthyServers() {
        long n = 0;
        for (int i = 0; i < servers.size(); i++) {
            if (serverHealthy(i)) {
                n++;
            }
        }
        return n;
    }

    /** SIGKILL: the server is gone mid-request, holding whatever locks and queue messages it held. */
    public void killServer(int index) {
        Process p = servers.get(index).process;
        if (p != null) {
            p.destroyForcibly();
            try {
                p.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Starts a server that is not running; it is in rotation again once it answers its health check. */
    public void startServer(int index) throws IOException {
        ServerNode node = servers.get(index);
        if (closed || (node.process != null && node.process.isAlive())) {
            return;
        }
        List<String> command = new ArrayList<>(List.of(settings.serverJava(), "-Xmx768m", "-jar", settings.serverJar(),
                "--server.port=" + node.port,
                "--conductor.db.type=postgres",
                "--conductor.queue.type=postgres",
                "--conductor.indexing.enabled=true",
                "--conductor.indexing.type=postgres",
                "--conductor.workflow-execution-lock.type=postgres",
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + databasePort + "/postgres",
                "--spring.datasource.username=conductor",
                "--spring.datasource.password=conductor",
                "--conductor.workflow-message-queue.enabled=true"));
        command.addAll(settings.serverArguments());
        File log = out.resolve("server-" + index + "-start-" + (++node.starts) + ".log").toFile();
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        // no model provider's key reaches a server: nothing here calls a model
        builder.environment().keySet().removeIf(name -> name.endsWith("_API_KEY") || name.endsWith("_ORG_ID")
                || name.startsWith("AZURE_OPENAI_") || name.startsWith("AWS_") || name.startsWith("GOOGLE_")
                || name.startsWith("VERTEX_"));
        node.process = builder.start();
    }

    public void awaitServer(int index, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!serverHealthy(index)) {
            if (!serverAlive(index)) {
                throw new IllegalStateException("server " + index + " exited; its logs are in " + out);
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("server " + index + " was not healthy within " + timeout
                        + "; its logs are in " + out);
            }
            Processes.sleepMillis(200);
        }
    }

    // ---------------------------------------------------------------- workers

    public int workerCount() {
        return workers.slots().size();
    }

    /** The worker id of the process in a slot now: {@code w0}, or {@code w0-g1} after a replacement. */
    public String workerId(int index) {
        return workers.slots().get(index).workerId;
    }

    public boolean workerAlive(int index) {
        return workers.slots().get(index).alive();
    }

    /** SIGKILL: the worker is gone with the tasks and the workflow code it was running. */
    public void killWorker(int index) {
        try {
            workers.kill(workers.slots().get(index));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Starts a worker in a slot whose worker was killed: a new host with a new worker id, as a
     * replacement pod is. Nothing happens if the slot's worker is running.
     *
     * @return the worker id the slot runs under
     */
    public String startWorker(int index) throws IOException {
        Processes.Workers.Slot slot = workers.slots().get(index);
        if (closed || slot.alive()) {
            return slot.workerId;
        }
        String id = workers.freshId(slot);
        workers.start(slot, id);
        return id;
    }

    /** Waits until every worker's log holds {@code line}, which its main prints once it is polling. */
    public void awaitWorkers(String line, Duration timeout) throws IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            int ready = 0;
            for (Processes.Workers.Slot slot : workers.slots()) {
                Path log = out.resolve("worker-" + slot.workerId + ".log");
                if (Files.exists(log) && Files.readString(log).contains(line)) {
                    ready++;
                }
                if (!slot.alive()) {
                    throw new IllegalStateException("worker " + slot.workerId + " exited; see " + log);
                }
            }
            if (ready == workers.slots().size()) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(ready + " of " + workers.slots().size() + " workers were ready within "
                        + timeout + "; their logs are in " + out);
            }
            Processes.sleepMillis(200);
        }
    }

    // ---------------------------------------------------------------- reads

    /**
     * The body of a GET through the balancer, or null on 404. Plain HTTP, not the SDK under test,
     * and retried for up to a minute: a read during a fault waits for the cluster, it does not fail.
     */
    public String get(String path) {
        long deadline = System.nanoTime() + Duration.ofMinutes(1).toNanos();
        Exception last = null;
        while (true) {
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(api() + path))
                        .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 404) {
                    return null;
                }
                if (r.statusCode() == 200) {
                    return r.body();
                }
                last = new IOException("HTTP " + r.statusCode() + ": " + r.body());
            } catch (IOException e) {
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("GET " + path + " kept failing", last);
            }
            Processes.sleepMillis(300);
        }
    }

    // ---------------------------------------------------------------- database

    private void startDatabase() throws IOException {
        Path data = out.resolve("postgres");
        deleteTree(data);
        String bin = settings.postgresBin();
        Path initLog = out.resolve("postgres-init.log");
        int made = run(initLog, bin + "/initdb", "-D", data.toString(), "-U", "conductor", "-A", "trust", "-E", "UTF8",
                "--no-sync");
        if (made != 0) {
            throw new IllegalStateException("initdb failed; see " + initLog);
        }
        database = new ProcessBuilder(bin + "/postgres", "-D", data.toString(), "-p", String.valueOf(databasePort),
                "-c", "listen_addresses=127.0.0.1",
                // TCP only: a socket file's path is limited to about 100 characters
                "-c", "unix_socket_directories=",
                "-c", "max_connections=300",
                // nothing kills the database here, so it need not survive a crash of its own
                "-c", "fsync=off", "-c", "full_page_writes=off")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(out.resolve("postgres.log").toFile())).start();
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (run(null, bin + "/pg_isready", "-q", "-h", "127.0.0.1", "-p", String.valueOf(databasePort)) != 0) {
            if (!database.isAlive()) {
                throw new IllegalStateException("postgres exited; see " + out.resolve("postgres.log"));
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("postgres was not ready within a minute; see "
                        + out.resolve("postgres.log"));
            }
            Processes.sleepMillis(100);
        }
    }

    /**
     * Writes what {@code sql} gives to {@code file} in {@link #out()}, with {@code psql}: for the
     * record of a failure (the queues, as the servers left them). Never throws.
     */
    public void query(String sql, String file) {
        try {
            run(out.resolve(file), settings.postgresBin() + "/psql", "-h", "127.0.0.1", "-p", String.valueOf(databasePort),
                    "-U", "conductor", "-d", "postgres", "-X", "-A", "-F", "\t", "-c", sql);
        } catch (IOException | RuntimeException e) {
            System.err.println("[cluster] could not run psql: " + e);
        }
    }

    private static int run(Path log, String... command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.redirectOutput(log == null ? ProcessBuilder.Redirect.DISCARD : ProcessBuilder.Redirect.appendTo(log.toFile()));
        try {
            return builder.start().waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * The directory of {@code initdb} and {@code postgres}: {@code given} if it names one, else the
     * first on the PATH or in the places package managers install them.
     */
    public static String findPostgres(String given) {
        List<String> places = new ArrayList<>();
        if (given != null && !given.isBlank()) {
            places.add(given);
        }
        for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
            places.add(dir);
        }
        places.addAll(List.of("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin"));
        for (String root : List.of("/usr/lib/postgresql", "/opt/homebrew/opt", "/usr/local/opt", "/Library/PostgreSQL")) {
            File[] versions = new File(root).listFiles((dir, name) -> !root.contains("opt") || name.startsWith("postgresql"));
            if (versions != null) {
                Stream.of(versions).sorted(Comparator.reverseOrder()).forEach(v -> places.add(v.getPath() + "/bin"));
            }
        }
        for (String dir : places) {
            if (!dir.isBlank() && new File(dir, "initdb").canExecute() && new File(dir, "postgres").canExecute()) {
                return dir;
            }
        }
        throw new IllegalStateException("no Postgres binaries (initdb, postgres) on this machine: install Postgres"
                + " (brew install postgresql, apt install postgresql) or name their directory with -PpostgresBin=<dir>");
    }

    // ---------------------------------------------------------------- end

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (workers != null) {
            try {
                workers.stopAll();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (balancer != null) {
            try {
                balancer.close();
            } catch (IOException ignored) {
                // closing
            }
        }
        for (ServerNode node : servers) {
            if (node.process != null) {
                node.process.destroyForcibly();
            }
        }
        if (database != null && database.isAlive()) {
            Processes.signal(database.pid(), "INT"); // a fast shutdown: sessions are dropped
            try {
                if (!database.waitFor(15, TimeUnit.SECONDS)) {
                    database.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        try {
            deleteTree(out.resolve("postgres"));
        } catch (IOException ignored) {
            // the next run clears it
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> files = Files.walk(root)) {
            files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private static int freePort() throws IOException {
        while (true) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.bind(new InetSocketAddress("127.0.0.1", 0));
                int port = socket.getLocalPort();
                if (port != 8080) {
                    return port;
                }
            }
        }
    }
}
