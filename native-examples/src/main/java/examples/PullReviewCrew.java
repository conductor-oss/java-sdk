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

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;

import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.llm;

/**
 * Pull request review workflow with coordinator and reviewers. Groups files and runs reviewers in
 * parallel, each in a child workflow of its own; a writer merges the findings into one comment.
 *
 * <pre>
 *   http(ref)                               fetches the diff, and posts the comment
 *   llm(ref)...as(Groups.class)             the coordinator's groups, read into a record
 *   fanOut(name, groups, g -> child(...))   a child workflow per group; the model chooses how many
 *   Conductor.task("run_linter")            a worker in Python, called by its name
 * </pre>
 *
 * <p>A reviewer that fails is retried on its own. One that keeps failing loses only its group, which the
 * comment and the result name as skipped. With the stub, the tests group recovers and the docs group is
 * skipped.
 *
 * <p>Runs against the stand-in models and GitHub API of {@code native-examples/stubs/ai_stub.py}, with the
 * server's {@code conductor.ai.litellm.baseURL} set to the stub (see the README):
 *
 * <pre>
 *   export CONDUCTOR_SERVER_URL=http://localhost:8080/api
 *   python3 native-examples/stubs/ai_stub.py 8765 &amp;
 *   python3 native-examples/workers/linter_worker.py &amp;
 *   ./gradlew :native-examples:pullReviewCrew
 * </pre>
 */
public class PullReviewCrew {

    public record PullRequest(String apiUrl, String id, String title, String author) {}
    public record Diff(String id, String content) {}
    public record Group(String name, List<String> files) {}
    public record Groups(List<Group> groups) {}
    public record Finding(String file, int line, String message) {}
    public record Review(String group, List<Finding> findings) {}
    public record ReviewRequest(String group, String diff) {}
    public record LintResult(List<Finding> findings) {}
    public record Posted(String commentId, String text) {}
    public record Outcome(String commentId, List<String> skipped) {}

    public static class Reviewer {
        @Workflow(name = "pull_reviewer")
        public Review review(ReviewRequest req) {
            Review review = llm("reviewer")
                .model("litellm/reviewer")
                .system("""
                    You are a reviewer agent.
                    Answer only with JSON: {"group": "...", "findings": [{"file": "...", "line": 1, "message": "..."}]}""")
                .prompt("Group: " + req.group() + "\nDiff: " + req.diff())
                .retries(2, Duration.ofSeconds(1))
                .as(Review.class);
            return review;
        }
    }

    @Workflow(name = "pull_review_crew")
    public Outcome review(PullRequest pr) {
        Diff diff = http("fetch_diff").get(pr.apiUrl + "/diff/" + pr.id).retries(2, Duration.ofSeconds(5)).as(Diff.class);
        Groups plan = llm("coordinator").model("litellm/coordinator")
            .system("""
                    You are a coordinator agent. Please take the following diff and group the files.
                    Answer only with JSON:  {"groups": [{"name": "...", "files": ["..."]}]}""")
            .prompt(diff.content())
            .as(Groups.class);
        List<Review> results = fanOut("reviews", plan.groups(), group -> {
            try
            {
                return child(Reviewer::review, new ReviewRequest(group.name(), diff.content()));
            } catch (TaskFailure e) {
                return new Review(group.name(), null);
            }
        });
        LintResult lint = Conductor.task("run_linter")
            .input("diff", diff.content())
            .as(LintResult.class);
        List<Review> done = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Review r : results) {
            if (r.findings() == null) skipped.add(r.group());
            else done.add(r);
        }
        Set<Finding> findings = new LinkedHashSet<>();
        for (Review r : done) findings.addAll(r.findings());
        findings.addAll(lint.findings());
        StringBuilder notes = new StringBuilder();
        for (Finding f : findings) {
            notes.append("- ").append(f.file()).append(":").append(f.line()).append(" ").append(f.message()).append("\n");
        }
        if (!skipped.isEmpty()) {
            notes.append("\nSkipped groups: ").append(String.join(", ", skipped)).append("\n");
        }
        String comment = llm("summary_writer")
            .model("litellm/summary_writer")
            .system("""
                    Please merge the findings into one comment and name any groups that were skipped.""")
            .prompt(notes.toString())
            .as(String.class);
        Posted posted = http("post_comment").post(pr.apiUrl() + "/comment")
            .body(Map.of("text", comment))
            .as(Posted.class);
        return new Outcome(posted.commentId(), skipped);
    }
    
    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        String apiUrl = System.getenv().getOrDefault("STUB_URL", "http://localhost:8765");
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(PullReviewCrew.class, Reviewer.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            PullReviewCrew crew = conductor.proxy(PullReviewCrew.class); 

            WorkflowHandle<Outcome> run = conductor.start(() -> crew.review(new PullRequest(apiUrl, "1042", "Add login", "Anna")));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        } finally {
            client.shutdown();
        }
    }
}
