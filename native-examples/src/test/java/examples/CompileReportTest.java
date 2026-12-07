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
package examples;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal;
import org.conductoross.conductor.sdk.internal.compiled.Compiler;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which examples compile into a workflow the server runs on its own, and why the others do not:
 * each refusal names the line. A refusal is information; a crash of the compiler is a failure.
 */
class CompileReportTest {

    @Test
    void everyExampleCompilesOrSaysWhyNot() throws Exception {
        Path root = Path.of(examples.HelloWorld.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .resolve("examples");
        List<Class<?>> types = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
                String name = "examples." + root.relativize(p).toString().replace('/', '.').replace(".class", "");
                Class<?> c = Class.forName(name, false, CompileReportTest.class.getClassLoader());
                for (Method m : c.getDeclaredMethods()) {
                    if (m.isAnnotationPresent(Workflow.class)) {
                        types.add(c);
                        break;
                    }
                }
            }
        }
        List<String> report = new ArrayList<>();
        List<String> crashes = new ArrayList<>();
        int compiled = 0;
        for (Class<?> type : types) {
            for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                String where = type.getName().replace("examples.", "") + "#" + spec.method.getName();
                try {
                    Compiler.Compiled c = Compiler.compile(spec);
                    int[] tasks = {0};
                    int[] glue = {0};
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> entries = (List<Map<String, Object>>) c.definition.get("tasks");
                    Entries.forEachEntry(entries, e -> {
                        tasks[0]++;
                        if (c.glueType.equals(e.get("name"))) {
                            glue[0]++;
                        }
                    });
                    report.add(String.format("COMPILED  %-58s %3d steps, %2d glue", where, tasks[0], glue[0]));
                    compiled++;
                } catch (CompileRefusal r) {
                    report.add(String.format("REFUSED   %-58s %s", where, r.refusals().get(0)));
                    for (int i = 1; i < Math.min(r.refusals().size(), 3); i++) {
                        report.add(String.format("          %-58s %s", "", r.refusals().get(i)));
                    }
                } catch (RuntimeException e) {
                    crashes.add(where + ": " + e);
                    report.add(String.format("CRASHED   %-58s %s", where, e));
                }
            }
        }
        System.out.println(String.join("\n", report));
        System.out.println(compiled + " of " + report.stream().filter(l -> !l.startsWith(" ")).count() + " compile");
        assertTrue(crashes.isEmpty(), "the compiler crashed on:\n" + String.join("\n", crashes));
    }
}
