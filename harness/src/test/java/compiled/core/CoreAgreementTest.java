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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal;
import org.conductoross.conductor.sdk.internal.compiled.Compiler;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The compiler and the core language say the same of every workflow of the test suites: a
 * workflow the compiler compiles is a valid program of the core language, and one it refuses is
 * either no program of the core language, or one with something the translation to Conductor
 * does not do, which the reader names. The workflows are read from their Java source
 * ({@link JavaReader}); the compiler is given their classes.
 */
class CoreAgreementTest {

    private record Group(String name, List<Path> sources, boolean compiledOnly) {}

    @Test
    void theCompilerAdmitsWhatTheCoreLanguageAdmits() throws IOException {
        List<Group> groups = new ArrayList<>();
        List<Path> suites = new ArrayList<>(List.of(Path.of("src/test/java/compiled/Fixtures.java"),
                Path.of("src/test/java/compiled/Conformance.java"), Path.of("src/test/java/compiled/AdversarialFixtures.java"),
                Path.of("src/test/java/compiled/fuzz/FuzzTypes.java"), Path.of("src/test/java/compiled/core/CoreRows.java")));
        add(suites, Path.of("../native-examples/src/main/java/examples/deterministic"), 0);
        groups.add(new Group("suites", suites, true));
        Path unit = Path.of("../conductor-client/src/test/java/org/conductoross/conductor/sdk/internal/compiled");
        if (Files.exists(unit.resolve("CompilerTest.java"))) {
            List<Path> sources = new ArrayList<>(List.of(unit.resolve("CompilerTest.java"), unit.resolve("LanguageTest.java")));
            add(sources, Path.of("../conductor-client/src/test/java/notsdk"), 0); // an exception class a fixture throws
            groups.add(new Group("unit tests", sources, false));
        }
        Path fuzz = Path.of("build/fuzz");
        if (Files.isDirectory(fuzz)) {
            try (Stream<Path> seeds = Files.list(fuzz)) {
                for (Path seed : seeds.filter(p -> Files.isDirectory(p.resolve("src/compiled/fuzz/gen"))).sorted().toList()) {
                    List<Path> programs = new ArrayList<>(List.of(Path.of("src/test/java/compiled/fuzz/FuzzTypes.java")));
                    add(programs, seed.resolve("src/compiled/fuzz/gen"), seed.resolve("src/compiled/fuzz/gen/P0.java").toFile().lastModified());
                    groups.add(new Group("fuzz " + seed.getFileName(), programs, true));
                }
            }
        }

        List<String> programs = new ArrayList<>();
        Map<String, Integer> cells = new TreeMap<>();
        Map<String, Integer> places = new TreeMap<>();
        List<String> elsewhere = new ArrayList<>();
        List<String> rows = new ArrayList<>();
        List<String> unexplained = new ArrayList<>();
        for (Group group : groups) {
            JavaReader reader = new JavaReader(group.sources());
            ClassLoader loader = JavaReader.classes(group.sources(), Path.of("build/core-agreement/classes", group.name().replace(' ', '-')),
                    getClass().getClassLoader());
            for (String workflow : reader.workflows()) {
                if (group.compiledOnly() && !reader.compiled(workflow)) {
                    continue;
                }
                String core;
                String coreSays = "";
                try {
                    JavaReader.Read read = reader.read(workflow);
                    Check.valid(read.program());
                    programs.add("// " + group.name() + ": " + workflow + "\n" + Core.print(read.program()));
                    core = read.limits().isEmpty() ? "program" : "program, not translated";
                    coreSays = String.join("; ", read.limits());
                } catch (JavaReader.NotRead e) {
                    core = switch (e.why) {
                        case RULE -> "no program: rule";
                        case OUTSIDE -> "no program: no word";
                        case UNREAD -> "not read";
                    };
                    coreSays = (e.rule == null ? "" : e.rule + ": ") + e.getMessage();
                } catch (Check.Invalid e) {
                    core = "INVALID";
                    coreSays = e.getMessage();
                } catch (RuntimeException e) {
                    core = "READER FAILED";
                    coreSays = e.toString();
                }
                String compiler;
                String compilerSays = "";
                try {
                    Class<?> type = Class.forName(reader.owner(workflow), false, loader);
                    WorkflowSpec spec = WorkflowSpec.of(type).stream()
                            .filter(s -> s.name.equals(reader.name(workflow)) && s.method.getName().equals(reader.method(workflow))).findFirst()
                            .orElseThrow(() -> new IllegalStateException("no workflow " + workflow + " in " + type.getName()));
                    Compiler.compile(spec);
                    compiler = "compiles";
                } catch (CompileRefusal refusal) {
                    compilerSays = refusal.refusals().get(0).toString();
                    // the compiler makes a method reference with the workflow's own class, which it can do
                    // only for a class of its own class loader: these classes were compiled by this test
                    compiler = compilerSays.contains("LambdaConversionException: Invalid caller") ? "cannot say" : "refuses";
                } catch (Throwable t) {
                    compiler = "COMPILER FAILED";
                    compilerSays = t.toString();
                }
                String cell = compiler + " / " + core;
                cells.merge(cell, 1, Integer::sum);
                if (compiler.equals("refuses") && !core.equals("not read")) {
                    // do the two refuse the same code? the line each names
                    String theirs = line(compilerSays.contains(": ") ? compilerSays.substring(0, compilerSays.indexOf(": ")) : "");
                    String ours = line(coreSays);
                    places.merge(ours == null ? "the core names no line (a type)" : ours.equals(theirs) ? "the same line" : "another line", 1,
                            Integer::sum);
                    if (ours != null && !ours.equals(theirs)) {
                        elsewhere.add(group.name() + ": " + workflow + ": core " + oneLine(coreSays) + " | compiler " + oneLine(compilerSays));
                    }
                }
                boolean agree = switch (cell) {
                    case "compiles / program", "refuses / no program: rule", "refuses / no program: no word", "refuses / program, not translated" -> true;
                    default -> core.equals("not read") || compiler.equals("cannot say");
                };
                String row = String.format("%-34s %-11s %-26s %s | %s", workflow, compiler, core, oneLine(coreSays), oneLine(compilerSays));
                rows.add((agree ? "  " : "! ") + group.name() + ": " + row);
                if (!agree) {
                    unexplained.add(group.name() + ": " + row);
                }
            }
        }
        List<String> out = new ArrayList<>();
        out.add("compiler / core language: workflows");
        cells.forEach((cell, n) -> out.add(String.format("  %-52s %d", cell, n)));
        out.add("where both refuse:");
        places.forEach((place, n) -> out.add(String.format("  %-52s %d", place, n)));
        elsewhere.forEach(e -> out.add("  another line: " + e));
        out.add("");
        out.addAll(rows);
        Path dir = Path.of("build/core-agreement");
        Files.createDirectories(dir);
        Files.write(dir.resolve("report.txt"), out);
        Files.write(dir.resolve("programs.txt"), programs);
        cells.forEach((cell, n) -> System.out.println(String.format("  %-52s %d", cell, n)));
        assertTrue(unexplained.isEmpty(), "the compiler and the core language disagree:\n  " + String.join("\n  ", unexplained));
    }

    private static final java.util.regex.Pattern LINE = java.util.regex.Pattern.compile("([\\w$]+\\.[\\w$<>]+:\\d+)\\)?\\s*$");

    /** The {@code Class.method:line} a message ends with, or null. */
    private static String line(String says) {
        java.util.regex.Matcher m = LINE.matcher(says);
        return m.find() ? m.group(1) : null;
    }

    private static String oneLine(String s) {
        String flat = s.replace('\n', ' ');
        return flat.length() > 170 ? flat.substring(0, 170) + "..." : flat;
    }

    /** The Java files of a directory; with {@code written}, those written within a minute of it (one round's programs). */
    private static void add(List<Path> sources, Path dir, long written) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.toString().endsWith(".java") && (written == 0 || Math.abs(p.toFile().lastModified() - written) < 60_000))
                    .sorted(Comparator.naturalOrder()).forEach(sources::add);
        }
    }
}
