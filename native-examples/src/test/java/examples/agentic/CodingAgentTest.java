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
package examples.agentic;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.LlmCall.ToolCall;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import examples.agentic.CodingAgent.Assignment;
import examples.agentic.CodingAgent.Result;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The model's turns are given by the test; the workspace and its tools are the real (dummy) workers. */
class CodingAgentTest {

    static final String DRAFT = """
            public class Reverse {
                static String reverse(String s) {
                    return new StringBuilder(s).reverse().toString()
                }

                public static void main(String[] args) {
                    System.out.println(reverse("conductor"));
                }
            }
            """;

    static final Assignment ASSIGNMENT = new Assignment("Write a string reverse.", "feature/reverse");

    private final DurableTestEnvironment env =
            DurableTestEnvironment.inMemory().workflows(CodingAgent.class).tasks(new CodingAgent.Workspace());

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

    private static ToolCall call(String tool, Map<String, Object> args) {
        return new ToolCall("call-" + tool, tool, args);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aCompileErrorGoesBackToTheModelWhichFixesTheCodeThenItIsRunCommittedAndPushed() {
        env.llm("coder").respond("Here is a first version:\n```java\n" + DRAFT + "```");
        env.llm("coder_2").callTools(call("workspace_compile", Map.of("file", "Reverse.java")));
        env.llm("coder_3").respond("Fixed:\n```java\n" + DRAFT.replace(".toString()\n", ".toString();\n") + "```");
        env.llm("coder_4").callTools(call("workspace_compile", Map.of("file", "Reverse.java")));
        env.llm("coder_5").callTools(call("workspace_run", Map.of("file", "Reverse.java")));
        env.llm("coder_6").callTools(call("workspace_git_commit", Map.of("message", "Add Reverse.reverse")));
        env.llm("coder_7").callTools(call("workspace_git_push", Map.of("branch", "feature/reverse")));
        env.llm("coder_8").respond("Done: pushed to feature/reverse.");

        TestRun<Result> run = env.start(CodingAgent::code, ASSIGNMENT);
        Result result = run.result();

        assertEquals("Done: pushed to feature/reverse.", result.summary());
        assertEquals("Reverse.java", result.file());
        assertEquals(8, result.turns());
        List<String> log = result.log();
        assertEquals(List.of("wrote Reverse.java", "workspace_compile: Reverse.java:3: error: ';' expected", "wrote Reverse.java",
                "workspace_compile: compiled Reverse.java", "workspace_run: rotcudnoc"), log.subList(0, 5));
        assertTrue(log.get(5).matches("workspace_git_commit: [0-9a-f]{7} Add Reverse.reverse"), log.get(5));
        assertTrue(log.get(6).matches("workspace_git_push: pushed [0-9a-f]{7} to origin/feature/reverse"), log.get(6));

        // the model saw the compiler's error as the result of its compile call
        List<Map<String, Object>> turns = (List<Map<String, Object>>) run.inputOf("coder_3").get("messages");
        Map<String, Object> last = turns.get(turns.size() - 1);
        assertEquals("tool", last.get("role"));
        Map<String, Object> answered = ((List<Map<String, Object>>) last.get("toolCalls")).get(0);
        assertEquals(Map.of("tool", "compile", "ok", false, "output", "Reverse.java:3: error: ';' expected"), answered.get("output"));
        // the harness wrote the file; the model never sent it to a tool
        assertEquals(Map.of("file", "Reverse.java"), run.inputOf("workspace_compile"));
    }

    @Test
    void aModelThatNeverFinishesIsStoppedAfterTwelveTurns() {
        env.llm("coder").respond("```java\n" + DRAFT + "```");

        Result result = env.start(CodingAgent::code, ASSIGNMENT).result();

        assertEquals("Stopped after 12 turns.", result.summary());
        assertEquals(12, result.log().size());
    }
}
