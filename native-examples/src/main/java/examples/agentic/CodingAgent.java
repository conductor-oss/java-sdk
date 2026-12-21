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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.LlmCall.Message;
import org.conductoross.conductor.sdk.LlmCall.Reply;
import org.conductoross.conductor.sdk.LlmCall.Tool;
import org.conductoross.conductor.sdk.LlmCall.ToolCall;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;
import com.netflix.conductor.sdk.workflow.task.WorkflowInstanceIdInputParam;

import static org.conductoross.conductor.sdk.Conductor.llm;
import static org.conductoross.conductor.sdk.Conductor.task;

/**
 * Coding harness: a model writes code, and the harness compiles, runs and ships it.
 *
 * <p>Each turn the model answers with one of two things:
 *
 * <ul>
 *   <li><b>code</b>, in a fenced block: the harness writes it to the workspace (a task of its own,
 *       not a tool the model calls) and tells the model it is saved;
 *   <li><b>tool calls</b>: {@code compile}, {@code run}, {@code git_commit}, {@code git_push}, each a
 *       {@code @WorkerTask} run as a task of the execution, its result sent back to the model.
 * </ul>
 *
 * <p>A compile error goes back to the model, which answers with fixed code; it ends by committing,
 * pushing, and saying it is done. Every model turn, every write and every tool run is a step of the
 * execution, and a crash at any point resumes where it was, with the model's earlier answers read
 * back rather than asked again. The loop is plain Java with a cap on its turns.
 *
 * <p>The tools are dummies here: {@link Workspace} keeps each execution's files and commits in
 * memory, "compiles" by checking statement ends and braces, and "runs" a {@code println}. Give
 * them the same names and parameters over a real checkout (javac, a sandbox, git) and the workflow
 * does not change. They take the execution's id ({@link WorkflowInstanceIdInputParam}) to find its
 * workspace; the model never sees that parameter, nor has to send the file back to have it built.
 *
 * <p>Runs against the stand-in model {@code coder} of {@code native-examples/stubs/ai_stub.py}, which
 * writes a first version with a missing semicolon; see LlmCalls. Any model the server has a provider for
 * works the same: set {@code CODER_MODEL}, for example {@code anthropic/claude-sonnet-5-5} with
 * {@code conductor.ai.anthropic.apiKey} set on the server.
 */
public class CodingAgent {

    static final String MODEL = "anthropic/claude-sonnet-5-5";
    static final int MAX_TURNS = 12;

    /** What to build, the branch to push it to, and the model to write it ("provider/model"). */
    public record Assignment(String goal, String branch, String model) {
        public Assignment(String goal, String branch) {
            this(goal, branch, MODEL);
        }
    }

    /** What a tool did: which one, whether it worked, and what it printed. */
    public record Outcome(String tool, boolean ok, String output) {}

    public record Result(String summary, String file, List<String> log, int turns) {}

    /** The workspace and the tools over it. Dummies: see the class comment. */
    public static class Workspace {
        private final Map<String, Map<String, String>> files = new ConcurrentHashMap<>();
        private final Map<String, String> commits = new ConcurrentHashMap<>();

        /** Written by the harness when the model answers with code. */
        @WorkerTask("workspace_write_file")
        public String write(@WorkflowInstanceIdInputParam String run, @InputParam("file") String file,
                @InputParam("source") String source) {
            files.computeIfAbsent(run, r -> new ConcurrentHashMap<>()).put(file, source);
            return "wrote " + file;
        }

        @WorkerTask("workspace_compile")
        public Outcome compile(@WorkflowInstanceIdInputParam String run, @InputParam("file") String file) {
            String source = files.getOrDefault(run, Map.of()).get(file);
            if (source == null) {
                return new Outcome("compile", false, file + ": no such file");
            }
            // a return whose statement the next line closes a block on, without a ';'
            String[] lines = source.split("\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                int next = i + 1;
                while (next < lines.length && lines[next].isBlank()) {
                    next++;
                }
                if (line.startsWith("return") && !line.endsWith(";") && next < lines.length
                        && lines[next].trim().startsWith("}")) {
                    return new Outcome("compile", false, file + ":" + (i + 1) + ": error: ';' expected");
                }
            }
            long open = source.chars().filter(c -> c == '{').count();
            long close = source.chars().filter(c -> c == '}').count();
            return open == close
                    ? new Outcome("compile", true, "compiled " + file)
                    : new Outcome("compile", false, file + ": error: reached end of file while parsing");
        }

        @WorkerTask("workspace_run")
        public Outcome run(@WorkflowInstanceIdInputParam String run, @InputParam("file") String file) {
            Outcome compiled = compile(run, file);
            if (!compiled.ok()) {
                return new Outcome("run", false, compiled.output());
            }
            Matcher printed = Pattern.compile("reverse\\(\"([^\"]*)\"\\)").matcher(files.get(run).get(file));
            return new Outcome("run", true, printed.find() ? new StringBuilder(printed.group(1)).reverse().toString() : "");
        }

        @WorkerTask("workspace_git_commit")
        public Outcome commit(@WorkflowInstanceIdInputParam String run, @InputParam("message") String message) {
            String sha = sha(files.getOrDefault(run, Map.of()) + message).substring(0, 7);
            commits.put(run, sha);
            return new Outcome("commit", true, sha + " " + message);
        }

        @WorkerTask("workspace_git_push")
        public Outcome push(@WorkflowInstanceIdInputParam String run, @InputParam("branch") String branch) {
            String sha = commits.get(run);
            return sha == null
                    ? new Outcome("push", false, "nothing committed")
                    : new Outcome("push", true, "pushed " + sha + " to origin/" + branch);
        }

        private static String sha(String text) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8));
                return String.format("%040x", new BigInteger(1, digest));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** The tools the model may call: their names, what they do, and their parameters, read from the methods. */
    static final List<Tool> TOOLS = List.of(
            Tool.of(Workspace::compile, "Compiles a file of the workspace; returns the compiler's errors, if any."),
            Tool.of(Workspace::run, "Compiles and runs a file of the workspace; returns what it printed."),
            Tool.of(Workspace::commit, "Commits the workspace with a message."),
            Tool.of(Workspace::push, "Pushes the last commit to a branch of origin."));

    static final String INSTRUCTIONS = """
            You write Java. Answer with the whole file in one ```java block, or call a tool. After you
            write a file, compile it; fix what fails; run it; when it works, commit it and push it to
            the branch you are given. Then say you are done, with no code.""";

    @Workflow(name = "coding_agent")
    public Result code(Assignment assignment) {
        List<Message> conversation = new ArrayList<>(List.of(Message.user(assignment.goal())));
        List<String> log = new ArrayList<>();
        String file = null;
        String model = assignment.model() == null ? MODEL : assignment.model();
        for (int turn = 1; turn <= MAX_TURNS; turn++) {
            Reply reply = llm("coder").model(model).system(INSTRUCTIONS).messages(conversation).tools(TOOLS).reply();

            // code: the harness saves it, also when the same answer goes on to call a tool
            Matcher block = CODE.matcher(reply.text() == null ? "" : reply.text());
            boolean wrote = block.find();
            if (wrote) {
                String source = block.group(1);
                Matcher named = CLASS.matcher(source);
                file = (named.find() ? named.group(1) : "Main") + ".java";
                task("workspace_write_file").input("file", file).input("source", source).run();
                log.add("wrote " + file);
            }

            if (reply.wantsTools()) {
                // tools: each a task of the execution; its result goes back to the model
                conversation.add(Message.toolCalls(reply));
                for (ToolCall call : reply.toolCalls()) {
                    Map<String, Object> outcome = call.run();
                    log.add(call.name() + ": " + outcome.get("output"));
                    conversation.add(Message.toolResult(call, outcome));
                }
                continue;
            }

            if (wrote) {
                // and tells the model
                conversation.add(Message.assistant(reply.text()));
                conversation.add(Message.user("Saved " + file + ". Compile it, run it, and when it works commit it and"
                        + " push it to branch " + assignment.branch() + "."));
                continue;
            }

            // neither: the model is done
            return new Result(reply.text(), file, log, turn);
        }
        return new Result("Stopped after " + MAX_TURNS + " turns.", file, log, MAX_TURNS);
    }

    private static final Pattern CODE = Pattern.compile("```(?:java)?\\s*\\n(.*?)```", Pattern.DOTALL);
    private static final Pattern CLASS = Pattern.compile("\\bclass\\s+(\\w+)");

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(CodingAgent.class).tasks(new Workspace()).init();

            // a stub: a call of its method runs the workflow on Conductor, not here
            CodingAgent codingAgent = conductor.workflowStub(CodingAgent.class);
            Assignment assignment = new Assignment("Write a Java class with a static method that reverses a string,"
                    + " and a main that prints it for \"conductor\".", "feature/reverse",
                    System.getenv().getOrDefault("CODER_MODEL", MODEL));
            WorkflowHandle<Result> run = conductor.start(() -> codingAgent.code(assignment));
            System.out.println("execution: " + run.workflowId());
            Result result = run.result(Duration.ofMinutes(5));
            result.log().forEach(line -> System.out.println("  " + line));
            System.out.println("result:    " + result.summary());
        } finally {
            client.shutdown();
        }
    }
}
