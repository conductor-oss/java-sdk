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
package compiled;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal;
import org.conductoross.conductor.sdk.internal.compiled.Compiler;
import org.conductoross.conductor.sdk.internal.compiled.Language;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The specification of the compiled workflow language ({@code language.json}) holds nothing that
 * is not checked: every entry is used by a workflow that {@link CompiledFidelityTest} runs as
 * native Java and as compiled, on a server, and compares. An entry no such workflow uses fails
 * this test: give it a pair in {@link Conformance}, or take it out of the language.
 */
class SpecCoverageTest {

    /**
     * Each entry is what admits its construct: for every entry of the specification there is a
     * workflow pair that compiles with it, and every workflow an entry admitted is refused by the
     * same compiler given the specification without that entry.
     */
    @Test
    void everyEntryOfTheSpecificationIsWhatAdmitsTheCodeThatUsesIt() {
        Language language = Language.get();
        Set<String> shown = new TreeSet<>();
        List<String> stillCompiled = new ArrayList<>();
        for (Class<?> type : CompiledFidelityTest.WORKFLOWS) {
            for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                if (!spec.compiled(key -> null)) {
                    continue;
                }
                for (String entry : Compiler.compile(spec).admittedBy) {
                    try {
                        Compiler.compile(spec, language.without(entry));
                        stillCompiled.add(spec.name + " without " + entry);
                    } catch (CompileRefusal refused) {
                        shown.add(entry);
                    }
                }
            }
        }
        assertTrue(stillCompiled.isEmpty(), "compiled without an entry that admitted it:\n  " + String.join("\n  ", stillCompiled));
        Set<String> all = new TreeSet<>();
        language.entries().forEach(e -> all.add(e.key()));
        assertEquals(all, shown, "the entries whose removal refuses a workflow that used them");
    }

    /**
     * The binding is read from the specification ({@code spec.json}): every construct of it that
     * the binding reads is what admits the code made of it. For each construct a workflow pair is
     * made of, the compiler given the specification without that construct refuses the workflow;
     * and every construct the binding reads is in some workflow pair.
     */
    @Test
    void everyConstructOfTheSpecificationIsWhatAdmitsTheCodeMadeOfIt() {
        Language language = Language.get();
        Set<String> shown = new TreeSet<>();
        List<String> stillCompiled = new ArrayList<>();
        for (Class<?> type : CompiledFidelityTest.WORKFLOWS) {
            for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                if (!spec.compiled(key -> null)) {
                    continue;
                }
                for (String construct : Compiler.compile(spec).reads) {
                    try {
                        Compiler.compile(spec, language.withoutConstruct(construct));
                        stillCompiled.add(spec.name + " without " + construct);
                    } catch (CompileRefusal refused) {
                        shown.add(construct);
                    }
                }
            }
        }
        assertTrue(stillCompiled.isEmpty(), "compiled without a construct it is made of:\n  " + String.join("\n  ", stillCompiled));
        Set<String> read = new TreeSet<>(language.spec().constructs());
        read.removeAll(language.unread().keySet());
        assertEquals(read, shown, "the constructs whose removal refuses a workflow pair made of them");
    }

    @Test
    void everyEntryOfTheSpecificationIsUsedByAWorkflowThatRunsBothWays() {
        Set<String> used = new TreeSet<>();
        Set<String> translated = new TreeSet<>();
        for (Class<?> type : CompiledFidelityTest.WORKFLOWS) {
            for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                if (spec.compiled(key -> null)) {
                    Compiler.Compiled compiled = Compiler.compile(spec);
                    used.addAll(compiled.admittedBy);
                    translated.addAll(compiled.translated);
                }
            }
        }
        List<String> unused = new ArrayList<>();
        for (Language.Entry entry : Language.get().entries()) {
            // a JDK call admitted on run-time values is checked on run-time values: computed on
            // constants, it would only show that the JDK agrees with itself
            boolean onValues = entry.kind() == Language.Kind.CALL && entry.rule().on() == Language.On.VALUES;
            if (!(onValues ? translated : used).contains(entry.key())) {
                unused.add(entry.rule().id() + ": " + entry.key() + (onValues && used.contains(entry.key()) ? " (used on constants only)" : ""));
            }
        }
        assertTrue(unused.isEmpty(), "entries of the specification that no workflow pair of CompiledFidelityTest uses:\n  "
                + String.join("\n  ", unused));
        // and the reverse: a compile records only entries of the specification
        Set<String> known = new TreeSet<>();
        Language.get().entries().forEach(e -> known.add(e.key()));
        used.removeAll(known);
        assertTrue(used.isEmpty(), "admitted by entries the specification does not have: " + used);
    }
}
