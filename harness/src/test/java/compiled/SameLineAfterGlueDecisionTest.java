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

import java.time.Duration;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import servertest.LiveServer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A call that a glue decision's arm starts with, and a second call of the same method on the same
 * line: the second must not share the first's site count, or a later glue run cannot replay it.
 */
@Tag("fuzz")
class SameLineAfterGlueDecisionTest {

    private static final Duration WAIT = Duration.ofMinutes(1);
    private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
    private static LiveServer.Hosted hosted;
    private static Conductor conductor;

    public static class Tasks {
        @WorkerTask("slg_echo")
        public String echo(@InputParam("text") String text) {
            return text + ".";
        }
    }

    /** Minimal: a decision only Java makes, then a nested call of one method on one line, then another glue. */
    public static class Nested {
        private final Tasks tasks;

        public Nested(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "slg_nested_native")
        public String nativeRun(@InputParam("text") String text) {
            String tag = CODE.matcher(text).find() ? "code" : "none";
            String r = tasks.echo(tasks.echo(tag));
            return CODE.matcher(r).find() ? "a" + r : "b" + r;
        }

        @Workflow(name = "slg_nested", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            String tag = CODE.matcher(text).find() ? "code" : "none";
            String r = tasks.echo(tasks.echo(tag));
            return CODE.matcher(r).find() ? "a" + r : "b" + r;
        }
    }

    /** Control: the same calls on lines of their own. */
    public static class SplitLines {
        private final Tasks tasks;

        public SplitLines(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "slg_split_native")
        public String nativeRun(@InputParam("text") String text) {
            String tag = CODE.matcher(text).find() ? "code" : "none";
            String inner = tasks.echo(tag);
            String r = tasks.echo(inner);
            return CODE.matcher(r).find() ? "a" + r : "b" + r;
        }

        @Workflow(name = "slg_split", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            String tag = CODE.matcher(text).find() ? "code" : "none";
            String inner = tasks.echo(tag);
            String r = tasks.echo(inner);
            return CODE.matcher(r).find() ? "a" + r : "b" + r;
        }
    }

    /** Control: no decision only Java makes before the nested calls. */
    public static class NoGlueBefore {
        private final Tasks tasks;

        public NoGlueBefore(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "slg_no_glue_before_native")
        public String nativeRun(@InputParam("text") String text) {
            String r = tasks.echo(tasks.echo(text));
            return CODE.matcher(r).find() ? "a" + r : "b" + r;
        }

        @Workflow(name = "slg_no_glue_before", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            String r = tasks.echo(tasks.echo(text));
            return CODE.matcher(r).find() ? "a" + r : "b" + r;
        }
    }

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        conductor = hosted.conductor();
        Class<?>[] types = {Nested.class, SplitLines.class, NoGlueBefore.class};
        conductor.host().workflows(types).tasks(new Tasks()).startHosting();
        hosted.awaitDefinitions(types);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    private static String outcome(WorkflowHandle<?> run) {
        try {
            return "result " + run.result(WAIT);
        } catch (RuntimeException e) {
            return "failed " + e.getMessage();
        }
    }

    private static void pair(String name, WorkflowHandle<?> n, WorkflowHandle<?> c) {
        String no = outcome(n);
        String co = outcome(c);
        System.out.println(name + "\n  native:   " + no + "\n  compiled: " + co + " (" + c.workflowId() + ")");
        assertEquals(no, co, name);
    }

    @Test
    void nested() {
        for (String text : new String[] {"see [code]", "plain"}) {
            pair("Nested " + text, conductor.start(Nested::nativeRun, text), conductor.start(Nested::compiledRun, text));
        }
    }

    @Test
    void splitLines() {
        for (String text : new String[] {"see [code]", "plain"}) {
            pair("SplitLines " + text, conductor.start(SplitLines::nativeRun, text),
                    conductor.start(SplitLines::compiledRun, text));
        }
    }

    @Test
    void noGlueBefore() {
        for (String text : new String[] {"see [code]", "plain"}) {
            pair("NoGlueBefore " + text, conductor.start(NoGlueBefore::nativeRun, text),
                    conductor.start(NoGlueBefore::compiledRun, text));
        }
    }
}
