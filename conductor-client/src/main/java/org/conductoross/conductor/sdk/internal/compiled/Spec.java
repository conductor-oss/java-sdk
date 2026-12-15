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
package org.conductoross.conductor.sdk.internal.compiled;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.sdk.internal.Json;

/**
 * The specification of the compiled workflow language, as the compiler reads it: {@code spec.json}.
 * It names no programming language. Each construct (a type, an expression, an operation, a
 * statement, a step, a check of a valid program, what a front end may do before the run) has an id;
 * a binding ({@link Language}) says which constructs each of its rules is read as, and a rule that
 * reads a construct the specification does not have admits nothing.
 *
 * <p>{@code docs/compiled-workflows-spec.md} is generated from it: {@code ./gradlew
 * :conductor-client:compiledLanguageDoc}.
 */
public final class Spec {

    /** The kinds of construct, by the prefix of their ids. */
    public static final List<String> KINDS = List.of("type", "expr", "op", "stmt", "step", "check", "front");

    /** The kinds an operand or a result of an operation is declared with. */
    public static final Set<String> OPERAND_KINDS = Set.of("int", "double", "bool", "char", "text", "enum", "list", "map", "any", "value",
            "item", "item?", "same", "text?", "bool?");

    /** The fields an operation has: {@code args} names its operands, for the page. */
    private static final Set<String> OP_FIELDS = Set.of("name", "args", "params", "result", "fault");

    /** One operation: its operands' kinds, its result's kind, whether its operands may be null, and the fault where it has no result. */
    public record Op(String name, List<String> params, String result, boolean nullsafe, String fault, String noResult) {}

    private static final String RESOURCE = "spec.json";

    private static final class Holder {
        static final Spec SPEC = load();
    }

    /** The specification this SDK was built with. */
    public static Spec get() {
        return Holder.SPEC;
    }

    private final Map<String, Object> doc;
    private final String version;
    private final Map<String, String> constructs = new LinkedHashMap<>();
    private final Map<String, Op> ops = new LinkedHashMap<>();
    private final List<String> faults = new ArrayList<>();

    @SuppressWarnings("unchecked")
    private Spec(Map<String, Object> doc) {
        this.doc = doc;
        this.version = text(doc, "version");
        text(doc, "title");
        for (Map<String, Object> f : list(doc, "faults")) {
            faults.add(text(f, "name"));
        }
        for (String table : List.of("types", "expressions", "statements", "steps", "checks", "front")) {
            for (Map<String, Object> c : list(doc, table)) {
                add(text(c, "id"), table);
            }
        }
        for (Map<String, Object> row : list(doc, "operations")) {
            text(row, "means");
            boolean nullsafe = Boolean.TRUE.equals(row.get("nullsafe"));
            String noResult = (String) row.get("noResult");
            boolean anyFault = false;
            for (Map<String, Object> o : (List<Map<String, Object>>) row.get("ops")) {
                String name = text(o, "name");
                if (!OP_FIELDS.containsAll(o.keySet())) {
                    throw bad("operation " + name + " has a field this compiler does not read: " + o.keySet());
                }
                List<String> params = (List<String>) o.get("params");
                String result = text(o, "result");
                for (String k : params) {
                    if (!OPERAND_KINDS.contains(k)) {
                        throw bad("operation " + name + " has an operand of no kind: " + k);
                    }
                }
                if (!OPERAND_KINDS.contains(result)) {
                    throw bad("operation " + name + " has a result of no kind: " + result);
                }
                String fault = (String) o.get("fault");
                if (fault != null && !faults.contains(fault)) {
                    throw bad("operation " + name + " fails with " + fault + ", which is not a fault");
                }
                anyFault |= fault != null;
                add("op:" + name, "operations");
                ops.put(name, new Op(name, List.copyOf(params), result, nullsafe, fault, fault == null ? null : noResult));
            }
            if (anyFault != (noResult != null)) {
                throw bad("a row of operations says when it has no result, and only a row with a fault does: " + row.get("ops"));
            }
        }
        Set<String> tables = new LinkedHashSet<>(List.of("rules", "types", "expressions", "operations", "statements", "steps", "checks",
                "front"));
        for (Map<String, Object> s : list(doc, "sections")) {
            text(s, "title");
            for (Map<String, Object> block : list(s, "blocks")) {
                Object table = block.get("table");
                if (table != null && !tables.remove(table)) {
                    throw bad("the page shows the table " + table + " twice, or there is no such table");
                }
            }
        }
        if (!tables.isEmpty()) {
            throw bad("the page does not show the tables " + tables);
        }
    }

    private void add(String id, String table) {
        String kind = id.substring(0, Math.max(0, id.indexOf(':')));
        if (!KINDS.contains(kind)) {
            throw bad("the construct " + id + " has no kind: an id is " + KINDS + ", a colon, and a name");
        }
        if (constructs.put(id, table) != null) {
            throw bad("two constructs are " + id);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> m, String field) {
        if (!(m.get(field) instanceof List<?> l)) {
            throw bad("\"" + field + "\" is missing");
        }
        return (List<Map<String, Object>>) l;
    }

    private static String text(Map<String, ?> m, String field) {
        if (!(m.get(field) instanceof String s) || s.isBlank()) {
            throw bad("\"" + field + "\" is missing in " + (m.get("id") != null ? m.get("id") : m.keySet()));
        }
        return s;
    }

    private static IllegalStateException bad(String what) {
        return new IllegalStateException("the specification of the compiled workflow language (" + RESOURCE + ") is not valid: " + what);
    }

    @SuppressWarnings("unchecked")
    private static Spec load() {
        try (InputStream in = Spec.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw bad("the file is not on the class path");
            }
            return new Spec(Json.MAPPER.readValue(in, LinkedHashMap.class));
        } catch (IOException e) {
            throw bad(String.valueOf(e));
        }
    }

    // ------------------------------------------------------------------ what a binding and a model read

    /** The specification's version: part of a compiled definition's hash and its metadata. */
    public String version() {
        return version;
    }

    /** Whether the specification has this construct. */
    public boolean has(String id) {
        return constructs.containsKey(id);
    }

    /** Every construct's id, in the specification's order. */
    public Set<String> constructs() {
        return Collections.unmodifiableSet(constructs.keySet());
    }

    /** The operations, by name, in the order of the table. */
    public Map<String, Op> ops() {
        return Collections.unmodifiableMap(ops);
    }

    /** The kinds of fault: every way an operation has no result. */
    public List<String> faults() {
        return Collections.unmodifiableList(faults);
    }

    // ------------------------------------------------------------------ the specification as a page

    /** The specification as Markdown: {@code docs/compiled-workflows-spec.md}. */
    @SuppressWarnings("unchecked")
    public String markdown() {
        StringBuilder md = new StringBuilder();
        md.append("# ").append(doc.get("title")).append(" (Beta)\n\n");
        md.append("<!-- Generated from conductor-client/src/main/resources/org/conductoross/conductor/sdk/internal/compiled/")
                .append(RESOURCE).append(". Edit that file, then run: ./gradlew :conductor-client:compiledLanguageDoc -->\n\n");
        md.append("Version ").append(version).append(".\n\n");
        for (String paragraph : (List<String>) doc.get("intro")) {
            md.append(paragraph).append("\n\n");
        }
        int n = 0;
        for (Map<String, Object> s : list(doc, "sections")) {
            md.append("## ").append(++n).append(". ").append(s.get("title")).append("\n\n");
            for (Map<String, Object> block : list(s, "blocks")) {
                if (block.get("md") instanceof String text) {
                    md.append(fill(text)).append("\n\n");
                } else {
                    table(md, (String) block.get("table"));
                    md.append('\n');
                }
            }
        }
        return md.toString().replaceAll("\n+$", "\n");
    }

    private static final List<String> NUMBERS = List.of("No", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten");

    /** A paragraph with the counts and lists the specification's data gives. */
    private String fill(String text) {
        long partial = ops.values().stream().filter(o -> o.fault() != null).count();
        List<String> quoted = faults.stream().map(f -> "`" + f + "`").toList();
        String faultList = String.join(", ", quoted.subList(0, quoted.size() - 1)) + " and " + quoted.get(quoted.size() - 1);
        return text.replace("{partialOps}", partial < NUMBERS.size() ? NUMBERS.get((int) partial) : String.valueOf(partial))
                .replace("{faultCount}", NUMBERS.get(faults.size()).toLowerCase())
                .replace("{faults}", faultList);
    }

    @SuppressWarnings("unchecked")
    private void table(StringBuilder md, String table) {
        switch (table) {
            case "rules" -> {
                md.append("| # | Rule | Without it |\n|---|---|---|\n");
                for (Map<String, Object> r : list(doc, "rules")) {
                    md.append("| ").append(r.get("n")).append(" | ").append(r.get("rule")).append(" | ").append(r.get("without")).append(" |\n");
                }
            }
            case "types" -> rows(md, "types", "Type", "Its values", "type", "values");
            case "expressions" -> rows(md, "expressions", "Expression", "Value", "form", "value");
            case "statements" -> rows(md, "statements", "Statement", "Does", "form", "does");
            case "checks" -> rows(md, "checks", "Check", "Holds when", "check", "holds");
            case "front" -> rows(md, "front", "A front end may", "What", "may", "what");
            case "steps" -> {
                md.append("| Step | Asks the world to | Its answer | Id |\n|---|---|---|---|\n");
                for (Map<String, Object> r : list(doc, "steps")) {
                    md.append("| ").append(r.get("form")).append(" | ").append(r.get("asks")).append(" | ").append(r.get("answer"))
                            .append(" | `").append(r.get("id")).append("` |\n");
                }
            }
            case "operations" -> {
                md.append("| Operation | Operands and result | No result when |\n|---|---|---|\n");
                for (Map<String, Object> row : list(doc, "operations")) {
                    List<String> names = ((List<Map<String, Object>>) row.get("ops")).stream()
                            .map(o -> "`" + o.get("name") + (o.get("args") == null ? "" : "(" + o.get("args") + ")") + "`").toList();
                    String noResult = (String) row.get("noResult");
                    md.append("| ").append(String.join(" ", names)).append(" | ").append(row.get("means")).append(" |")
                            .append(noResult == null ? "" : " " + noResult).append(" |\n");
                }
            }
            default -> throw bad("no table " + table);
        }
    }

    private void rows(StringBuilder md, String table, String first, String second, String firstField, String secondField) {
        md.append("| ").append(first).append(" | ").append(second).append(" | Id |\n|---|---|---|\n");
        for (Map<String, Object> r : list(doc, table)) {
            md.append("| ").append(r.get(firstField)).append(" | ").append(r.get(secondField)).append(" | `").append(r.get("id")).append("` |\n");
        }
    }
}
