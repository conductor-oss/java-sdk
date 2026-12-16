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
package org.conductoross.conductor.sdk.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Which objects a restore of the variables keeps: code paused in the middle of an expression holds
 * them, and writes to them when it goes on. After every restore the variables have the values
 * restored, whichever objects were kept.
 */
class RestoreVariablesTest {

    public static class Team {
        public String name;
        public List<String> members = new ArrayList<>();
        public Lead lead = new Lead();
    }

    public static class Lead {
        public String name = "ana";
        public List<String> notes = new ArrayList<>();
    }

    public record Sprint(String name, List<String> goals) {}

    public static class Plan {

        @Variable
        List<String> log = new ArrayList<>();

        @Variable
        Map<String, List<String>> byTeam = new LinkedHashMap<>();

        @Variable
        List<List<String>> rows = new ArrayList<>();

        @Variable
        Team team = new Team();

        @Variable
        Sprint sprint = new Sprint("s1", new ArrayList<>());

        @Variable
        List<String> fixed = List.of("a");

        @Variable
        int count;

        @Workflow(name = "rv_plan")
        public String run() {
            return "";
        }
    }

    private final WorkflowSpec spec = WorkflowSpec.of(Plan.class).get(0);
    private final Plan plan = new Plan();

    /** The variables as the server has them, with one changed. */
    private Map<String, Object> with(String name, Object value) {
        Map<String, Object> values = spec.captureVariables(plan);
        values.put(name, value);
        return values;
    }

    private void restore(Map<String, Object> values) {
        spec.restoreVariables(plan, values);
        assertEquals(spec.captureVariablesOf(values), spec.captureVariables(plan), "the variables have the values restored");
    }

    @Test
    void aVariableWithTheValueRestoredKeepsItsObjects() {
        plan.byTeam.put("dev", new ArrayList<>(List.of("a")));
        List<String> log = plan.log;
        List<String> dev = plan.byTeam.get("dev");
        Team team = plan.team;

        restore(spec.captureVariables(plan));

        assertSame(log, plan.log);
        assertSame(dev, plan.byTeam.get("dev"));
        assertSame(team, plan.team);
    }

    @Test
    void aListIsRefilled() {
        List<String> log = plan.log;

        restore(with("log", List.of("a", "b")));

        assertSame(log, plan.log);
    }

    @Test
    void aMapKeepsTheValueOfEachKeyThatStaysInTheOrderRestored() {
        plan.byTeam.put("dev", new ArrayList<>(List.of("a")));
        plan.byTeam.put("qa", new ArrayList<>(List.of("b")));
        plan.byTeam.put("old", new ArrayList<>());
        Map<String, List<String>> byTeam = plan.byTeam;
        List<String> dev = plan.byTeam.get("dev");
        List<String> qa = plan.byTeam.get("qa");

        Map<String, Object> restored = new LinkedHashMap<>();
        restored.put("ops", List.of("c"));
        restored.put("qa", List.of("b"));
        restored.put("dev", List.of("a", "x"));
        restore(with("byTeam", restored));

        assertSame(byTeam, plan.byTeam);
        assertSame(dev, plan.byTeam.get("dev"), "changed by the restore, and the same list");
        assertSame(qa, plan.byTeam.get("qa"));
        assertEquals(List.of("ops", "qa", "dev"), List.copyOf(plan.byTeam.keySet()));
    }

    /** An element has no name: the one a restore removed must not pass its object to its neighbour. */
    @Test
    void aListKeepsOnlyTheElementsWhoseValueIsAsItWas() {
        plan.rows.add(new ArrayList<>(List.of("first")));
        plan.rows.add(new ArrayList<>(List.of("second")));
        plan.rows.add(new ArrayList<>(List.of("third")));
        List<List<String>> rows = plan.rows;
        List<String> first = rows.get(0);
        List<String> second = rows.get(1);
        List<String> third = rows.get(2);

        restore(with("rows", List.of(List.of("second"), List.of("third", "changed"))));

        assertSame(rows, plan.rows);
        assertSame(second, plan.rows.get(0));
        assertNotSame(third, plan.rows.get(1), "its value changed: nothing says it is the row it was");
        assertNotSame(first, plan.rows.get(1));
    }

    @Test
    void anObjectKeepsWhatItsFieldsReferTo() {
        Team team = plan.team;
        List<String> members = team.members;
        Lead lead = team.lead;
        List<String> notes = lead.notes;

        restore(with("team", Map.of("name", "core", "members", List.of("bo"),
                "lead", Map.of("name", "cy", "notes", List.of("n1")))));

        assertSame(team, plan.team);
        assertEquals("core", team.name);
        assertSame(members, team.members);
        assertSame(lead, team.lead);
        assertEquals("cy", lead.name);
        assertSame(notes, lead.notes);
    }

    @Test
    void aRecordIsKeptWhileOnlyWhatItRefersToChanges() {
        Sprint sprint = plan.sprint;
        List<String> goals = sprint.goals();

        restore(with("sprint", Map.of("name", "s1", "goals", List.of("ship"))));
        assertSame(sprint, plan.sprint);
        assertSame(goals, plan.sprint.goals());

        restore(with("sprint", Map.of("name", "s2", "goals", List.of("ship"))));
        assertNotSame(sprint, plan.sprint, "a record's own values cannot change: it is replaced");
    }

    @Test
    void whatCannotBeChangedInPlaceIsReplaced() {
        restore(with("fixed", List.of("a", "b")));
        assertEquals(List.of("a", "b"), plan.fixed);

        restore(with("count", 3));
        assertEquals(3, plan.count);

        restore(with("log", null));
        restore(with("log", List.of("again")));
        assertEquals(List.of("again"), plan.log);
    }
}
