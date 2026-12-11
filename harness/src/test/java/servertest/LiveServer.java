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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.ConductorClientRequest;

import tools.jackson.core.type.TypeReference;

/**
 * The Conductor server the server tests run against, one for the whole test run: a container of
 * the image {@code ./gradlew :harness:serverTest} builds ({@code -Dconductor.server.image}),
 * and beside it a container of {@code stubs/ai_stub.py}, the model, MCP server, A2A agents and HTTP
 * endpoints the AI and HTTP steps call. Both are on one Docker network: the server reaches the stub
 * at {@link #aiUrl()} and the stub calls the server back at {@code http://conductor:8080}. A pgvector
 * database is the server's vector database {@code docs}, and the stub makes its embeddings
 * ({@code ollama/...} models). They stop when the test JVM exits.
 *
 * <p>With {@code -Dconductor.server.url} the tests use that server instead, and {@code
 * -Dai.stub.url} as the stub's URL the server reaches.
 */
public final class LiveServer {

    private static final int PORT = 8080;
    private static final int STUB_PORT = 8765;
    /** The server's log, for a test that fails: {@code -Dconductor.server.log}, else under build. */
    private static final Path LOG = Path.of(System.getProperty("conductor.server.log", "build/conductor-server.log"));
    /** The AI stub's log: the requests the server made to the models, tools and agents. */
    private static final Path STUB_LOG = LOG.resolveSibling("ai-stub.log");

    private final String apiUrl;
    private final String aiUrl;
    private final boolean vectorDb;

    private LiveServer(String apiUrl, String aiUrl) {
        this(apiUrl, aiUrl, Boolean.getBoolean("conductor.server.vectordb"));
    }

    private LiveServer(String apiUrl, String aiUrl, boolean vectorDb) {
        this.apiUrl = apiUrl;
        this.aiUrl = aiUrl;
        this.vectorDb = vectorDb;
    }

    /** Whether the server has the vector database {@code docs}, which the RAG steps need. */
    public boolean hasVectorDb() {
        return vectorDb;
    }

    /** Started on first use, once for the JVM, without a lock: the holder class initialises once. */
    private static final class Holder {
        static final LiveServer SERVER = start();
    }

    public static LiveServer get() {
        return Holder.SERVER;
    }

    /**
     * A server of the suite's own, for a suite that loads a server alone (many workflows to register,
     * many executions at once): on this machine, a second server process and stub, so the suites do not
     * wait on each other's load. With a given server ({@code conductor.server.url}) or image, the shared one.
     */
    public static LiveServer own() {
        if (System.getProperty("conductor.server.url") != null || System.getProperty("conductor.server.image") != null) {
            return get();
        }
        return startLocal();
    }

    /** The server's API, as this JVM reaches it: {@code http://localhost:<port>/api}. */
    public String apiUrl() {
        return apiUrl;
    }

    /** The AI stub, as the server reaches it: for URLs a workflow gives its HTTP, MCP and agent steps. */
    public String aiUrl() {
        return aiUrl;
    }

    /** A client of the server; its owner shuts it down. */
    public ConductorClient client() {
        return ConductorClient.builder().basePath(apiUrl).build();
    }

    /** A {@code Conductor} over a client of its own, which {@link Hosted#close()} shuts down. */
    public Hosted conductor() {
        ConductorClient client = client();
        return new Hosted(Conductor.of(client), client);
    }

    /** A {@code Conductor} and its client, closed together. */
    public record Hosted(Conductor conductor, ConductorClient client) implements AutoCloseable {

        /**
         * Waits until the server has the definition of every {@code @Workflow} of these classes. A
         * start waits up to 30 s for its host to register; with every suite registering at once on
         * one SQLite server, registration can take longer.
         */
        public Hosted awaitDefinitions(Class<?>... workflowClasses) {
            Set<String> wanted = new HashSet<>();
            for (Class<?> type : workflowClasses) {
                for (Method m : type.getMethods()) {
                    Workflow w = m.getAnnotation(Workflow.class);
                    if (w != null) {
                        wanted.add(w.name());
                    }
                }
            }
            long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
            while (true) {
                List<Map<String, Object>> defs = client.execute(ConductorClientRequest.builder()
                                .method(ConductorClientRequest.Method.GET).path("/metadata/workflow").build(),
                        new TypeReference<List<Map<String, Object>>>() {}).getData();
                Set<String> missing = new HashSet<>(wanted);
                defs.forEach(d -> missing.remove(String.valueOf(d.get("name"))));
                if (missing.isEmpty()) {
                    return this;
                }
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("not registered within 2 minutes: " + missing);
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        }

        @Override
        public void close() {
            conductor.close();
            client.shutdown();
        }
    }

    private static void append(Path file, String text) {
        try {
            Files.writeString(file, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            // the log is for reading after a failure; a test does not fail for want of it
        }
    }

    private static LiveServer start() {
        String url = System.getProperty("conductor.server.url");
        if (url != null) {
            return new LiveServer(url, System.getProperty("ai.stub.url", "http://localhost:" + STUB_PORT));
        }
        String image = System.getProperty("conductor.server.image");
        if (image == null) {
            return startLocal();
        }
        return startDocker(image);
    }

    /**
     * A server on this machine: the server jar run with {@code java -jar}, its state in SQLite, and the
     * AI stub as a Python process, each on a free port. Both stop when the tests do. A vector database
     * is used only when one is given ({@code conductor.server.vectordb.url}): the RAG steps need one.
     */
    private static LiveServer startLocal() {
        String jar = System.getProperty("conductor.server.jar");
        String java = System.getProperty("conductor.server.java", "java");
        if (jar == null) {
            throw new IllegalStateException("run the server tests with ./gradlew :harness:serverTest, which finds the"
                    + " server jar; or set -Dconductor.server.jar, -Dconductor.server.url or -Dconductor.server.image");
        }
        try {
            Files.createDirectories(LOG.toAbsolutePath().getParent());
            // the servers start at once: each waits for the first to clear the last run's state, or
            // the clearing deletes the directory another has just made for its database
            synchronized (CLEARED) {
                if (CLEARED.compareAndSet(false, true)) {
                    Files.deleteIfExists(LOG);
                    Files.deleteIfExists(STUB_LOG);
                    deleteTree(STATE);
                }
            }
            // each server's database, kept after the run to look at what an execution did; the next
            // run clears them
            Path state = Files.createDirectories(STATE.resolve("server-" + SERVERS.incrementAndGet()));
            int stubPort = freePort();
            Process stub = new ProcessBuilder("python3", "-u", System.getProperty("ai.stub.script"), String.valueOf(stubPort))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(STUB_LOG.toFile()))
                    .start();
            stopAtExit(stub, null);
            int port = freePort();
            String aiUrl = "http://localhost:" + stubPort;
            List<String> command = new java.util.ArrayList<>(List.of(java, "-jar", jar,
                    "--server.port=" + port,
                    "--spring.datasource.url=jdbc:sqlite:" + state.resolve("conductor.db")
                            + "?busy_timeout=15000&journal_mode=WAL&synchronous=NORMAL",
                    "--conductor.workflow-message-queue.enabled=true",
                    "--conductor.ai.litellm.baseURL=" + aiUrl,
                    // embeddings come from the stub too, through the server's Ollama provider
                    "--conductor.ai.ollama.baseURL=" + aiUrl,
                    "--conductor.a2a.callback.url=http://localhost:" + port));
            String vectors = System.getProperty("conductor.server.vectordb.url");
            if (vectors != null && !vectors.isBlank()) {
                command.add("--conductor.vectordb.instances[0].name=docs");
                command.add("--conductor.vectordb.instances[0].type=postgres");
                command.add("--conductor.vectordb.instances[0].postgres.datasourceURL=" + vectors);
                command.add("--conductor.vectordb.instances[0].postgres.user="
                        + System.getProperty("conductor.server.vectordb.user", "postgres"));
                command.add("--conductor.vectordb.instances[0].postgres.password="
                        + System.getProperty("conductor.server.vectordb.password", "postgres"));
            }
            ProcessBuilder serverProcess = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(LOG.toFile()));
            withoutProviderKeys(serverProcess.environment());
            Process server = serverProcess.start();
            stopAtExit(server, null);
            String api = "http://localhost:" + port;
            awaitHealthy(api, server);
            return new LiveServer(api + "/api", aiUrl, vectors != null && !vectors.isBlank());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The server reads model providers' keys from its environment (OPENAI_API_KEY and the like): one
     * set where the tests run would make the suite call the real provider, which the stub stands in
     * for. The server gets none of them.
     */
    private static void withoutProviderKeys(java.util.Map<String, String> environment) {
        environment.keySet().removeIf(name -> name.endsWith("_API_KEY") || name.endsWith("_ORG_ID")
                || name.startsWith("AZURE_OPENAI_") || name.startsWith("AWS_") || name.startsWith("GOOGLE_")
                || name.startsWith("VERTEX_"));
    }

    private static int freePort() throws IOException {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * Stops a process when the tests end: asked first, then forced if it has not stopped in 15
     * seconds. Its state directory, if it has one, goes with it.
     */
    private static void stopAtExit(Process process, Path state) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            process.descendants().forEach(ProcessHandle::destroy);
            process.destroy();
            try {
                if (!process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.destroyForcibly().waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
            }
            if (state != null) {
                try (java.util.stream.Stream<Path> files = Files.walk(state)) {
                    files.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
                } catch (IOException ignored) {
                    // a temporary directory: the system clears it in time
                }
            }
        }));
    }

    /**
     * Waits for the server's health check, for up to five minutes; fails at once if it exits. A suite's
     * own server starts while the other suites load the machine: on a CI runner it can take over two
     * minutes where it takes 30 s alone.
     */
    private static void awaitHealthy(String api, Process server) {
        java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
        java.net.http.HttpRequest health = java.net.http.HttpRequest.newBuilder(java.net.URI.create(api + "/health")).build();
        long deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (!server.isAlive()) {
                throw new IllegalStateException("the server exited with " + server.exitValue() + "; its log is " + LOG.toAbsolutePath());
            }
            try {
                if (http.send(health, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
            } catch (IOException e) {
                // not listening yet
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("the server was not healthy within five minutes; its log is " + LOG.toAbsolutePath());
    }

    /** The logs are cleared once a run, by the first server: every server of the run appends to them. */
    private static final java.util.concurrent.atomic.AtomicBoolean CLEARED = new java.util.concurrent.atomic.AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicInteger SERVERS = new java.util.concurrent.atomic.AtomicInteger();
    /** The servers' databases (SQLite), one directory each. */
    private static final Path STATE = Path.of("build", "server-state").toAbsolutePath();

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (java.util.stream.Stream<Path> files = Files.walk(root)) {
            for (Path f : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(f);
            }
        }
    }

    /** A server in Docker, with a vector database: only when an image is asked for. */
    private static LiveServer startDocker(String image) {
        try {
            Files.createDirectories(LOG.toAbsolutePath().getParent());
            Files.deleteIfExists(LOG);
            Files.deleteIfExists(STUB_LOG);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Network network = Network.newNetwork();
        GenericContainer<?> stub = new GenericContainer<>(DockerImageName.parse("python:3.12-alpine"))
                .withNetwork(network)
                .withNetworkAliases("ai-stub")
                .withCopyFileToContainer(MountableFile.forHostPath(System.getProperty("ai.stub.script")), "/stub/ai_stub.py")
                .withCommand("python3", "-u", "/stub/ai_stub.py", String.valueOf(STUB_PORT))
                .withLogConsumer(frame -> append(STUB_LOG, frame.getUtf8String()))
                .withExposedPorts(STUB_PORT)
                .waitingFor(Wait.forListeningPort());
        // a vector database for the RAG steps (Conductor.index and search), as the server's "docs"
        GenericContainer<?> vectors = new GenericContainer<>(DockerImageName.parse("pgvector/pgvector:pg16"))
                .withNetwork(network)
                .withNetworkAliases("pgvector")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "vectors")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2));
        stub.start();
        vectors.start();
        try {
            // the server's Postgres vector store expects the extension to be there
            vectors.execInContainer("psql", "-U", "postgres", "-d", "vectors", "-c", "CREATE EXTENSION IF NOT EXISTS vector");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        String aiUrl = "http://ai-stub:" + STUB_PORT;
        GenericContainer<?> server = new GenericContainer<>(DockerImageName.parse(image))
                .withNetwork(network)
                .withNetworkAliases("conductor")
                .withExposedPorts(PORT)
                .withCommand(
                        "--spring.datasource.url=jdbc:sqlite:/tmp/conductor.db?busy_timeout=15000&journal_mode=WAL&synchronous=NORMAL",
                        "--conductor.workflow-message-queue.enabled=true",
                        "--conductor.ai.litellm.baseURL=" + aiUrl,
                        // embeddings come from the stub too, through the server's Ollama provider
                        "--conductor.ai.ollama.baseURL=" + aiUrl,
                        "--conductor.vectordb.instances[0].name=docs",
                        "--conductor.vectordb.instances[0].type=postgres",
                        "--conductor.vectordb.instances[0].postgres.datasourceURL=jdbc:postgresql://pgvector:5432/vectors",
                        "--conductor.vectordb.instances[0].postgres.user=postgres",
                        "--conductor.vectordb.instances[0].postgres.password=postgres",
                        "--conductor.a2a.callback.url=http://conductor:" + PORT)
                .withLogConsumer(frame -> append(LOG, frame.getUtf8String()))
                .waitingFor(Wait.forHttp("/health").forPort(PORT).withStartupTimeout(Duration.ofMinutes(2)));
        server.start();
        return new LiveServer("http://" + server.getHost() + ":" + server.getMappedPort(PORT) + "/api", aiUrl, true);
    }
}
