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
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.conductoross.conductor.sdk.internal.Json;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * The specification of the compiled workflow language, read from {@code language.json}: every
 * instruction, constant, call, step, construction and type a compiled workflow may contain. The
 * compiler asks it for the entry that admits each thing it reads and refuses what has none, so
 * the language is what the file lists and nothing else. {@code docs/compiled-workflows-java.md}
 * is {@link #markdown()} of the same file.
 */
public final class Language {

    /** What an entry admits. */
    public enum Kind {
        /** A JVM instruction, by its opcode. */
        INSTRUCTION,
        /** A constant an instruction loads, by its kind. */
        CONSTANT,
        /** A construct the compiler recognises by its shape (a task call, a record accessor), by the rule's id. */
        FORM,
        /** A JDK method. */
        CALL,
        /** A method of the SDK that is, or builds, a step. */
        STEP,
        /** A constructor. */
        MAKE,
        /** The bootstrap method of a dynamic call site. */
        BOOTSTRAP,
        /** The declared type of a value from outside the workflow. */
        TYPE
    }

    /** Where a JDK call is admitted. */
    public enum On {
        /** On run-time values, translated for the server; on constants, computed by the compiler. */
        VALUES,
        /** On constants only, computed by the compiler. */
        CONSTANTS
    }

    /**
     * A rule: what is written, the constructs of the specification ({@link Spec}) it is read as,
     * what it becomes, the conditions it is admitted under, how it fails.
     */
    public record Rule(String id, String section, String java, List<String> reads, String server, String fails, List<String> when, On on) {}

    /** One thing a rule admits. Its key names it in refusals and in the record of what a compile used. */
    public record Entry(String key, Kind kind, Rule rule) {}

    /**
     * The constructs the compiler recognises by shape. A rule marked {@code "form": true} must be
     * one of these; one of these with no rule in the file is not in the language, and is refused.
     */
    static final Set<String> FORMS = Set.of(
            "program.method", "type.enum", "type.record", "field.stub", "field.enum", "field.switch-table", "cast.known",
            "cast.checked", "new.record", "call.task", "call.record", "call.enum.constant", "call.enum.value", "call.enum.equals",
            "call.lambda", "call.branch", "call.text.switch", "step.fork");

    /**
     * The declared types the server's check of a value from outside knows (with enums and records,
     * which are forms). The specification names its value types among these.
     */
    static final Set<String> TYPES = Set.of(
            "java.lang.String", "int", "long", "double", "boolean", "char", "java.lang.Integer", "java.lang.Long", "java.lang.Double",
            "java.lang.Boolean", "java.lang.Character", "java.util.List", "java.util.Map", "java.lang.Object");

    private static final String RESOURCE = "language.json";
    private static final Set<String> RULE_FIELDS = Set.of(
            "id", "java", "reads", "server", "fails", "when", "on", "form", "opcodes", "constants", "calls", "steps", "makes", "bootstraps",
            "types");

    private static final class Holder {
        static final Language SPEC = load();
    }

    /** The specification this SDK was built with. */
    public static Language get() {
        return Holder.SPEC;
    }

    private final Spec spec;
    private final Map<String, String> unread = new LinkedHashMap<>();
    private final String title;
    private final String version;
    private final List<String> summary;
    private final List<Map<String, String>> terms;
    private final List<Section> sections = new ArrayList<>();
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<Integer, Entry> instructions = new HashMap<>();

    private record Section(String id, String title, String text, List<Rule> rules) {}

    /** This binding without one entry. */
    private Language(Language from, String without) {
        spec = from.spec;
        unread.putAll(from.unread);
        title = from.title;
        version = from.version;
        summary = from.summary;
        terms = from.terms;
        sections.addAll(from.sections);
        entries.putAll(from.entries);
        if (entries.remove(without) == null) {
            throw new IllegalArgumentException("the specification has no entry " + without);
        }
        from.instructions.forEach((opcode, entry) -> {
            if (!entry.key().equals(without)) {
                instructions.put(opcode, entry);
            }
        });
    }

    /**
     * This specification with one entry taken out: what the compiler accepts then is the language
     * without it. (The tests compile with it, to show an entry is what admits its construct.)
     */
    public Language without(String entry) {
        return new Language(this, entry);
    }

    /**
     * This binding as it is for a specification without one construct: every rule that is read as
     * it admits nothing, so the code it admitted is refused. (The tests compile with it, to show
     * that what the compiler accepts is what the specification has.)
     */
    public Language withoutConstruct(String construct) {
        if (!spec.has(construct)) {
            throw new IllegalArgumentException("the specification has no construct " + construct);
        }
        Language out = this;
        for (Entry e : entries.values()) {
            if (e.rule().reads().contains(construct) && out.entries.containsKey(e.key())) {
                out = new Language(out, e.key());
            }
        }
        return out;
    }

    /** The specification's constructs the code admitted by these entries is read as. */
    public java.util.SortedSet<String> reads(Collection<String> entryKeys) {
        java.util.SortedSet<String> out = new java.util.TreeSet<>();
        for (String key : entryKeys) {
            Entry e = entries.get(key);
            if (e != null) {
                out.addAll(e.rule().reads());
            }
        }
        return out;
    }

    /** The specification this binding binds. */
    public Spec spec() {
        return spec;
    }

    /** The constructs of the specification this binding does not read, each with why. */
    public Map<String, String> unread() {
        return Collections.unmodifiableMap(unread);
    }

    @SuppressWarnings("unchecked")
    private Language(Map<String, Object> doc, Spec spec) {
        this.spec = spec;
        title = text(doc, "title");
        version = text(doc, "version");
        summary = (List<String>) doc.getOrDefault("summary", List.of());
        terms = (List<Map<String, String>>) doc.getOrDefault("terms", List.of());
        Map<String, Integer> opcodes = opcodes();
        for (Map<String, Object> s : (List<Map<String, Object>>) doc.get("sections")) {
            List<Rule> rules = new ArrayList<>();
            String section = text(s, "id");
            for (Map<String, Object> r : (List<Map<String, Object>>) s.get("rules")) {
                for (String field : r.keySet()) {
                    if (!RULE_FIELDS.contains(field)) {
                        throw bad("rule " + r.get("id") + " has a field this compiler does not read: " + field);
                    }
                }
                String on = (String) r.get("on");
                if ((on != null) != r.containsKey("calls")) {
                    throw bad("rule " + r.get("id") + ": \"on\" goes with \"calls\", and only with it");
                }
                if (!(r.get("reads") instanceof List<?> reads) || reads.isEmpty()) {
                    throw bad("rule " + r.get("id") + " reads no construct of the specification: a binding's rule is read as the"
                            + " constructs it names, and as nothing else");
                }
                for (Object construct : reads) {
                    if (!spec.has(String.valueOf(construct))) {
                        throw bad("rule " + r.get("id") + " reads " + construct + ", which the specification does not have");
                    }
                }
                Rule rule = new Rule(text(r, "id"), section, text(r, "java"), List.copyOf((List<String>) reads), text(r, "server"),
                        (String) r.get("fails"),
                        (List<String>) r.getOrDefault("when", List.of()), on == null ? null : On.valueOf(on.toUpperCase()));
                int before = entries.size();
                if (Boolean.TRUE.equals(r.get("form"))) {
                    if (!FORMS.contains(rule.id())) {
                        throw bad("rule " + rule.id() + " is marked as a form, and the compiler has no such form");
                    }
                    add(new Entry("form " + rule.id(), Kind.FORM, rule));
                }
                for (String name : (List<String>) r.getOrDefault("opcodes", List.of())) {
                    Integer opcode = opcodes.get(name);
                    if (opcode == null) {
                        throw bad("rule " + rule.id() + " names " + name + ", which is not a JVM instruction");
                    }
                    Entry e = new Entry("insn " + name, Kind.INSTRUCTION, rule);
                    add(e);
                    instructions.put(opcode, e);
                }
                for (String kind : (List<String>) r.getOrDefault("constants", List.of())) {
                    add(new Entry("ldc " + kind, Kind.CONSTANT, rule));
                }
                members(r, "calls", "#", "call ", Kind.CALL, rule);
                members(r, "steps", "#", "step ", Kind.STEP, rule);
                members(r, "makes", "#<init>", "make ", Kind.MAKE, rule);
                for (String bootstrap : (List<String>) r.getOrDefault("bootstraps", List.of())) {
                    add(new Entry("bootstrap " + bootstrap, Kind.BOOTSTRAP, rule));
                }
                for (String type : (List<String>) r.getOrDefault("types", List.of())) {
                    if (!TYPES.contains(type)) {
                        throw bad("rule " + rule.id() + " names " + type + ", a type the server's check of a value does not know");
                    }
                    add(new Entry("type " + type, Kind.TYPE, rule));
                }
                if (entries.size() == before) {
                    throw bad("rule " + rule.id() + " admits nothing");
                }
                rules.add(rule);
            }
            sections.add(new Section(section, text(s, "title"), (String) s.get("text"), rules));
        }
        for (Map.Entry<String, String> u : ((Map<String, String>) doc.getOrDefault("unread", Map.of())).entrySet()) {
            if (!spec.has(u.getKey())) {
                throw bad("\"unread\" names " + u.getKey() + ", which the specification does not have");
            }
            unread.put(u.getKey(), u.getValue());
        }
        long ids = sections.stream().flatMap(s -> s.rules().stream()).map(Rule::id).distinct().count();
        if (ids != sections.stream().mapToInt(s -> s.rules().size()).sum()) {
            throw bad("two rules have the same id");
        }
    }

    @SuppressWarnings("unchecked")
    private void members(Map<String, Object> r, String field, String join, String prefix, Kind kind, Rule rule) {
        for (Map.Entry<String, List<String>> owner : ((Map<String, List<String>>) r.getOrDefault(field, Map.of())).entrySet()) {
            for (String signature : owner.getValue()) {
                add(new Entry(prefix + owner.getKey() + join + signature, kind, rule));
            }
        }
    }

    private void add(Entry e) {
        if (entries.put(e.key(), e) != null) {
            throw bad("two rules admit " + e.key());
        }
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
    private static Language load() {
        try (InputStream in = Language.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw bad("the file is not on the class path");
            }
            return new Language(Json.MAPPER.readValue(in, LinkedHashMap.class), Spec.get());
        } catch (IOException e) {
            throw bad(String.valueOf(e));
        }
    }

    /** The JVM's instructions by name, read from ASM's constants. */
    private static Map<String, Integer> opcodes() {
        Map<String, Integer> names = new HashMap<>();
        for (java.lang.reflect.Field f : Opcodes.class.getFields()) {
            String name = f.getName();
            // ASM keeps its other constants (access flags, frame and array types, handles, versions) under these prefixes
            if (f.getType() != int.class || name.startsWith("ACC_") || name.startsWith("T_") || name.startsWith("H_")
                    || name.startsWith("F_") || name.startsWith("V_") || name.matches("V\\d.*") || name.startsWith("ASM")
                    || name.startsWith("SOURCE_")) {
                continue;
            }
            try {
                names.put(name, f.getInt(null));
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        return names;
    }

    private static final Map<Integer, String> NAMES = new HashMap<>();

    static {
        opcodes().forEach((name, opcode) -> NAMES.put(opcode, name));
    }

    /** A JVM instruction's name, for a refusal. */
    static String name(int opcode) {
        return NAMES.getOrDefault(opcode, "opcode " + opcode);
    }

    // ------------------------------------------------------------------ what the compiler asks

    /** The specification's version: part of a compiled definition's hash and its metadata. */
    public String version() {
        return version;
    }

    /** Every entry, in the specification's order. */
    public Collection<Entry> entries() {
        return Collections.unmodifiableCollection(entries.values());
    }

    /** The entry that admits a JVM instruction, or null. */
    Entry instruction(int opcode) {
        return instructions.get(opcode);
    }

    /** The entry that admits a constant an instruction loads, or null. */
    Entry constant(Object value) {
        String kind = value instanceof String ? "String" : value instanceof Integer ? "int" : value instanceof Long ? "long"
                : value instanceof Double ? "double" : value instanceof Float ? "float" : value instanceof Class<?> ? "class" : null;
        return kind == null ? null : entries.get("ldc " + kind);
    }

    /** The entry of a construct the compiler recognises by shape, or null when no rule has it. */
    Entry form(String id) {
        if (!FORMS.contains(id)) {
            throw new IllegalStateException("the compiler asks for a form it does not declare: " + id);
        }
        return entries.get("form " + id);
    }

    /** The entry that admits a call of a JDK method, or null. */
    Entry call(String owner, String name, String desc) {
        return member("call ", owner, "#" + name, desc);
    }

    /** The entry that admits a call of an SDK method that is, or builds, a step, or null. */
    Entry step(String owner, String name, String desc) {
        return member("step ", owner, "#" + name, desc);
    }

    /** The entry that admits a constructor, or null. */
    Entry make(String owner, String desc) {
        return member("make ", owner, "#<init>", desc);
    }

    /** The entry that admits a dynamic call site with this bootstrap method, or null. */
    Entry bootstrap(String owner, String name) {
        return entries.get("bootstrap " + owner.replace('/', '.') + "#" + name);
    }

    /** The entry that admits a declared type of a value from outside, by its class, or null. */
    Entry type(Class<?> raw) {
        return entries.get("type " + raw.getName());
    }

    /**
     * The conditions an entry's rule admits a method under, as text for a refusal: those the rule
     * gives for every method, and those it gives for this one (written {@code `name`: condition}).
     */
    String conditions(Entry entry, String method) {
        List<String> out = new ArrayList<>();
        for (String condition : entry.rule().when()) {
            java.util.regex.Matcher named = NAMED.matcher(condition);
            if (!named.matches()) {
                out.add(condition);
            } else if (named.group(1).equals(method)) {
                out.add(named.group(2));
            }
        }
        if (entry.rule().on() == On.CONSTANTS && out.isEmpty()) {
            out.add("the receiver and every argument are constants");
        }
        return String.join("; ", out).replace("`", "");
    }

    /** {@code `get`: the index is a constant}, {@code `List.of`: ...}, {@code `String.valueOf(Object)`: ...}: a condition of one method. */
    private static final java.util.regex.Pattern NAMED = java.util.regex.Pattern.compile("`(?:\\w+\\.)?(\\w+)(?:\\([^`]*\\))?`: (.*)");

    private Entry member(String prefix, String owner, String name, String desc) {
        String member = prefix + owner.replace('/', '.') + name;
        Type[] params = Type.getArgumentTypes(desc);
        StringBuilder exact = new StringBuilder(member).append('(');
        boolean array = false;
        for (int i = 0; i < params.length; i++) {
            exact.append(i == 0 ? "" : ", ").append(simple(params[i]));
            array |= params[i].getSort() == Type.ARRAY;
        }
        Entry e = entries.get(exact.append(')').toString());
        // name(*): every form of the method whose parameters are not arrays
        return e != null || array ? e : entries.get(member + "(*)");
    }

    /** A parameter's type as the specification writes it: {@code String}, {@code int}, {@code Functions.Fn1}, {@code Future[]}. */
    private static String simple(Type t) {
        return switch (t.getSort()) {
            case Type.ARRAY -> simple(t.getElementType()) + "[]".repeat(t.getDimensions());
            case Type.OBJECT -> {
                String name = t.getInternalName();
                yield name.substring(name.lastIndexOf('/') + 1).replace('$', '.');
            }
            default -> t.getClassName();
        };
    }

    // ------------------------------------------------------------------ the specification as a page

    /**
     * Writes the binding and the specification as Markdown to the files named:
     * {@code ./gradlew :conductor-client:compiledLanguageDoc}.
     */
    public static void main(String[] args) throws IOException {
        java.nio.file.Files.writeString(java.nio.file.Path.of(args[0]), get().markdown());
        java.nio.file.Files.writeString(java.nio.file.Path.of(args[1]), Spec.get().markdown());
    }

    /** The specification as Markdown: {@code docs/compiled-workflows-java.md}. */
    public String markdown() {
        StringBuilder md = new StringBuilder();
        md.append("# ").append(title).append(" (Beta)\n\n");
        md.append("<!-- Generated from conductor-client/src/main/resources/org/conductoross/conductor/sdk/internal/compiled/")
                .append(RESOURCE).append(". Edit that file, then run: ./gradlew :conductor-client:compiledLanguageDoc -->\n\n");
        md.append("Binding version ").append(version).append(", of the specification version ").append(spec.version()).append(". ");
        md.append("The guide to compiled workflows is [Compiled workflows](compiled-workflows.md).\n\n");
        for (String paragraph : summary) {
            md.append(paragraph).append("\n\n");
        }
        md.append("## Terms\n\n");
        for (Map<String, String> term : terms) {
            md.append("- **").append(term.get("term")).append("**: ").append(term.get("means")).append('\n');
        }
        md.append('\n');
        int n = 0;
        for (Section s : sections) {
            md.append("## ").append(++n).append(". ").append(s.title()).append("\n\n");
            if (s.text() != null) {
                md.append(s.text()).append("\n\n");
            }
            for (Rule r : s.rules()) {
                md.append("### `").append(r.id()).append("`\n\n");
                md.append("- **You write:** ").append(r.java()).append('\n');
                md.append("- **Is read as:** ").append(String.join(", ", r.reads().stream().map(c -> "`" + c + "`").toList())).append('\n');
                md.append("- **On the server:** ").append(r.server()).append('\n');
                if (!r.when().isEmpty()) {
                    md.append("- **Admitted when:**\n");
                    for (String condition : r.when()) {
                        md.append("  - ").append(condition).append('\n');
                    }
                }
                if (r.fails() != null) {
                    md.append("- **Fails:** ").append(r.fails()).append('\n');
                }
                admits(md, r);
                md.append('\n');
            }
        }
        return md.toString();
    }

    private void admits(StringBuilder md, Rule r) {
        Map<Kind, List<String>> byKind = new TreeMap<>();
        for (Entry e : entries.values()) {
            if (e.rule() == r && e.kind() != Kind.FORM) {
                byKind.computeIfAbsent(e.kind(), k -> new ArrayList<>()).add(shown(e));
            }
        }
        for (Map.Entry<Kind, List<String>> k : byKind.entrySet()) {
            String label = switch (k.getKey()) {
                case INSTRUCTION -> "Instructions";
                case CONSTANT -> "Constants";
                case CALL -> r.on() == On.CONSTANTS ? "Methods, on constants only" : "Methods, on run-time values and on constants";
                case STEP -> "SDK methods";
                case MAKE -> "Constructors";
                case BOOTSTRAP -> "Call sites";
                case TYPE -> "Types";
                default -> "Forms";
            };
            md.append("- **").append(label).append(":** ").append(String.join(", ", k.getValue())).append('\n');
        }
    }

    /** An entry as the page shows it: {@code String.valueOf(int)}, {@code new IllegalStateException(String)}, {@code IADD}. */
    private static String shown(Entry e) {
        String what = e.key().substring(e.key().indexOf(' ') + 1);
        if (e.kind() == Kind.CALL || e.kind() == Kind.STEP || e.kind() == Kind.MAKE || e.kind() == Kind.BOOTSTRAP) {
            String owner = what.substring(0, what.indexOf('#'));
            String member = what.substring(what.indexOf('#') + 1);
            owner = owner.substring(owner.lastIndexOf('.') + 1).replace('$', '.');
            what = e.kind() == Kind.MAKE ? "new " + owner + member.substring("<init>".length()) : owner + "." + member;
        }
        return "`" + what + "`";
    }
}
