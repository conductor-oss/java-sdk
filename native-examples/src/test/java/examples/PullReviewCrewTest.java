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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import examples.PullReviewCrew.Finding;
import examples.PullReviewCrew.LintResult;
import examples.PullReviewCrew.Outcome;
import examples.PullReviewCrew.PullRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The models, the GitHub API and the Python linter are answered by the test: no server, no stub. */
class PullReviewCrewTest {

    private static final PullRequest PR = new PullRequest("http://api", "7", "Add login", "kim");

    @Test
    void aFindingReportedTwiceIsPostedOnce() {
        DurableTestEnvironment env = crew();
        // both reviewers give this answer, and the linter finds the same
        env.llm("reviewer").respond("""
                {"group": "style", "findings": [{"file": "Cart.java", "line": 21, "message": "Use a logger"}]}""");

        TestRun<Outcome> run = env.start(PullReviewCrew::review, PR);

        assertEquals(new Outcome("c-1", List.of()), run.result());
        assertEquals(2, run.tasks("pull_reviewer").size(), "a child workflow per group: " + run.ranTasks());
        assertEquals("- Cart.java: 21 Use a logger\n", run.inputOf("summary_writer").get("userInput"));
        assertEquals(Map.of("text", "One comment"), postedBody(run));
    }

    @Test
    void groupsWhoseReviewersFailAreSkippedAndTheCommentIsStillPosted() {
        DurableTestEnvironment env = crew();
        env.llm("reviewer").fail("the reviewer timed out");

        TestRun<Outcome> run = env.start(PullReviewCrew::review, PR);

        assertEquals(new Outcome("c-1", List.of("style", "docs")), run.result());
        assertEquals("- Cart.java: 21 Use a logger\n\nSkipped groups: style, docs\n",
                run.inputOf("summary_writer").get("userInput"));
        assertEquals(Map.of("text", "One comment"), postedBody(run));
    }

    /** A pull request with two groups to review, and a linter that finds one thing. */
    private static DurableTestEnvironment crew() {
        DurableTestEnvironment env = DurableTestEnvironment.inMemory()
                .workflows(PullReviewCrew.class, PullReviewCrew.Reviewer.class);
        env.http("fetch_diff").respond("""
                {"id": "7", "content": "the diff"}""");
        env.llm("coordinator").respond("""
                {"groups": [{"name": "style", "files": ["Cart.java"]}, {"name": "docs", "files": ["login.md"]}]}""");
        env.task("run_linter").respond(new LintResult(List.of(new Finding("Cart.java", 21, "Use a logger"))));
        env.llm("summary_writer").respond("One comment");
        env.http("post_comment").respond("""
                {"commentId": "c-1", "text": "One comment"}""");
        return env;
    }

    private static Object postedBody(TestRun<?> run) {
        return ((Map<?, ?>) run.inputOf("post_comment").get("http_request")).get("body");
    }
}
