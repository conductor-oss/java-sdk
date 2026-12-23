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
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;

import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.llm;
import static org.conductoross.conductor.sdk.Conductor.fanOut;

/**
 * Story: A pull request opens. A coordinator agent splits the diff into file 
 * groups. One reviewer agent per group runs in parallel, covering security, 
 * tests and style. A writer agent merges the findings into one comment, which 
 * is posted to GitHub.
 * 
 * Steps: 
 * [HTTP] GitHub diff and comment APIs. 
 * [LLM] coordinator, N reviewers and writer. 
 * [CODE] grouping and dedupe. 
 * [WORKER] a linter in another language, to show the polyglot angle.
 * 
 * Edge case: One reviewer times out. It retries on its own, and the final 
 * comment notes any group that was skipped.
 * Demo: Tree view with the coordinator and its dynamic reviewer children, then 
 * the posted GitHub comment.
 * Painful without it: Multi-agent scripts where one failure loses all the work.

 */

public class PullReviewCrew {

    public record PullRequest(String apiUrl, String id, String title, String author) {}
    public record Diff(String id, String content) {}
    public record Group(String name, List<String> files) {}
    public record Groups(List<Group> groups) {}
    public record Finding(String file, int line, String message) {}
    public record Review(String group, List<Finding> findings) {}
    public record ReviewRequest(String group, String diff) {}
    public record Outcome(List<Review> reviews, List<String> skipped) {}

    public static class Reviewer {
        @Workflow(name = "pull_reviewer")
        public Review review(ReviewRequest req) {
            Review review = llm("reviewer")
                .model("litellm/reviewer")
                .prompt("Group: " + req.group() + "\nDiff: " + req.diff())
                .retries(2, Duration.ofSeconds(1))
                .as(Review.class);
            return review;
    }}

    @Workflow(name = "pull_review_crew")
    public Outcome review(PullRequest pr) {
        Diff diff = http("fetch_diff").get(pr.apiUrl + "/diff/" + pr.id).retries(2, Duration.ofSeconds(5)).as(Diff.class);
        Groups plan = llm("coordinator").model("litellm/coordinator")
            .system("""
                    You are a coordinator agent. Please take the following diff and group the files.""")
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
        List<Review> done = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Review r : results) {
            if (r.findings() == null) skipped.add(r.group());
            else done.add(r);
        }
        return new Outcome(done, skipped);
    }
    
    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        String apiUrl = System.getenv().getOrDefault("STUB_URL", "http://localhost:8765");
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(PullReviewCrew.class, Reviewer.class).init();

            // a stub: a call of its method runs the workflow on Conductor, not here
            PullReviewCrew crew = conductor.workflowStub(PullReviewCrew.class); 

            WorkflowHandle<Outcome> run = conductor.start(() -> crew.review(new PullRequest(apiUrl, "1042", "Add login", "Anna")));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        } finally {
            client.shutdown();
        }
    }
}

