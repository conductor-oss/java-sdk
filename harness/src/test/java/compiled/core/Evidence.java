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
package compiled.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.Compiler;

import servertest.LiveServer;

/**
 * Recorded runs, beside each workflow's program in the core language. The runs of
 * {@link CoreRows} are made here, on the server the suites use. On a server that is given
 * ({@code -PconductorServerUrl}) the runs the suites left there are read too
 * ({@code CompiledFidelityTest}, {@code AdversarialTest}, {@code DeterministicExamplesServerTest},
 * {@code CompiledFuzzTest}): a compiled workflow's, only when the definition on the server is the
 * one the compiler writes today (its hash says so); a workflow's, only those made since its
 * definition was last registered.
 */
final class Evidence {

    /** One recorded run, and the program it is a run of. */
    record Recording(String workflow, boolean compiled, Core.Program program, Replay.Recorded record, boolean own) {}

    final List<String> workflows = new ArrayList<>();
    final List<Recording> recordings = new ArrayList<>();
    final Map<String, Integer> notRead = new TreeMap<>();
    final Map<String, String> limited = new LinkedHashMap<>();
    final List<String> report = new ArrayList<>();
    /** Workflows read into a program the language's rules refuse, or that the reader failed on: none is expected. */
    final List<String> wrong = new ArrayList<>();
    int programs;
    int stale;
    /** Whether the server is one that keeps what the suites recorded: their runs are read too. */
    final boolean kept;

    private static Evidence gathered;

    static synchronized Evidence get() {
        if (gathered == null) {
            try {
                // a given server keeps what the suites recorded; one started for this JVM has what is run here
                gathered = new Evidence(LiveServer.get().apiUrl(), System.getProperty("conductor.server.url") != null,
                        Integer.getInteger("core.runs", 60));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return gathered;
    }

    /** The Java sources of the suites' workflows; the fuzz programs are those of the round run last. */
    static List<Path> sources(Path[] fuzzClasses) throws IOException {
        List<Path> sources = new ArrayList<>(List.of(Path.of("src/test/java/compiled/Fixtures.java"),
                Path.of("src/test/java/compiled/Conformance.java"), Path.of("src/test/java/compiled/AdversarialFixtures.java"),
                Path.of("src/test/java/compiled/fuzz/FuzzTypes.java"), Path.of("src/test/java/compiled/core/CoreRows.java")));
        Path examples = Path.of("../native-examples/src/main/java/examples/deterministic");
        if (Files.isDirectory(examples)) {
            try (Stream<Path> s = Files.list(examples)) {
                s.filter(p -> p.toString().endsWith(".java")).sorted().forEach(sources::add);
            }
        }
        Path fuzz = Path.of("build/fuzz");
        if (Files.isDirectory(fuzz)) {
            try (Stream<Path> seeds = Files.list(fuzz)) {
                Path newest = seeds.filter(p -> Files.isDirectory(p.resolve("src/compiled/fuzz/gen")))
                        .max(Comparator.comparingLong(p -> p.resolve("report.txt").toFile().lastModified())).orElse(null);
                if (newest != null) {
                    fuzzClasses[0] = newest.resolve("classes");
                    // a round writes its programs at once: an older file is a program of a longer round before it
                    long written = newest.resolve("src/compiled/fuzz/gen/P0.java").toFile().lastModified();
                    try (Stream<Path> s = Files.list(newest.resolve("src/compiled/fuzz/gen"))) {
                        s.filter(p -> p.toString().endsWith(".java") && Math.abs(p.toFile().lastModified() - written) < 60_000)
                                .sorted().forEach(sources::add);
                    }
                }
            }
        }
        return sources;
    }

    private Evidence(String base, boolean kept, int most) throws IOException {
        this.kept = kept;
        CoreRows.Recorded made = CoreRows.record(base);
        made.notes().forEach(note -> report.add("rows      " + note));
        Map<String, List<String>> rows = made.runs();
        Path[] fuzzClasses = new Path[1];
        JavaReader reader = new JavaReader(sources(fuzzClasses));
        ClassLoader loader = fuzzClasses[0] != null && Files.isDirectory(fuzzClasses[0])
                ? new java.net.URLClassLoader(new java.net.URL[] {fuzzClasses[0].toUri().toURL()}, getClass().getClassLoader())
                : getClass().getClassLoader();
        for (String workflow : reader.workflows()) {
            workflows.add(workflow);
            JavaReader.Read read;
            try {
                read = reader.read(workflow);
                Check.valid(read.program());
            } catch (JavaReader.NotRead e) {
                notRead.merge(e.why + (e.rule == null ? "" : " " + e.rule), 1, Integer::sum);
                report.add("not read  " + workflow + ": " + e.why + (e.rule == null ? "" : " (rule: " + e.rule + ")") + " " + e.getMessage());
                continue;
            } catch (Check.Invalid e) {
                report.add("INVALID   " + workflow + ": " + e.getMessage());
                wrong.add(workflow + " is read into a program the language's rules refuse: " + e.getMessage());
                continue;
            } catch (RuntimeException e) {
                report.add("CRASH     " + workflow + ": " + e);
                wrong.add(workflow + ": the reader failed: " + e);
                continue;
            }
            programs++;
            if (!read.limits().isEmpty()) {
                limited.put(workflow, String.join("; ", read.limits()));
            }
            if (!kept && !rows.containsKey(workflow)) {
                continue;
            }
            if (reader.compiled(workflow)) {
                // only the runs of the definition the compiler writes today say anything of it
                String today;
                try {
                    Class<?> type = Class.forName(reader.owner(workflow), false, loader);
                    today = Compiler.compile(WorkflowSpec.of(type).stream().filter(spec -> spec.name.equals(workflow)).findFirst()
                            .orElseThrow()).hash;
                } catch (RuntimeException | ClassNotFoundException e) {
                    today = null;
                }
                if (today == null || !today.equals(Replay.compiledFrom(base, workflow))) {
                    stale++;
                    report.add("stale     " + workflow + ": the server's definition is not the one the compiler writes today");
                    continue;
                }
            }
            int runs = 0;
            if (rows.containsKey(workflow)) {
                // the runs made just now, by their ids: the server's search may not have them yet
                for (String id : rows.get(workflow)) {
                    recordings.add(new Recording(workflow, reader.compiled(workflow), read.program(), Replay.fetch(base, id), true));
                    runs++;
                }
                report.add("read      " + workflow + ": " + runs + " runs");
                continue;
            }
            long since = Replay.registered(base, workflow);
            for (Map<String, Object> run : Replay.runs(base, workflow, most)) {
                Object started = run.get("startTime");
                if (since > 0 && started instanceof String at && java.time.Instant.parse(at).toEpochMilli() < since) {
                    continue;
                }
                recordings.add(new Recording(workflow, reader.compiled(workflow), read.program(),
                        Replay.fetch(base, String.valueOf(run.get("workflowId"))), false));
                runs++;
            }
            report.add("read      " + workflow + ": " + runs + " runs");
        }
    }
}
