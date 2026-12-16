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
package org.conductoross.conductor.sdk;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.internal.WorkflowSpec;

import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.run.SearchResult;
import com.netflix.conductor.common.run.Workflow.WorkflowStatus;
import com.netflix.conductor.common.run.WorkflowSummary;

/**
 * A search for the executions of one workflow, of any version, newest first:
 *
 * <pre>{@code
 * List<WorkflowHandle<OrderResult>> running = conductor.search(Orders::process)
 *         .status(WorkflowStatus.RUNNING)
 *         .startedAfter(Instant.now().minus(Duration.ofDays(1)))
 *         .limit(20)
 *         .list();
 * }</pre>
 *
 * <p>It has the conditions every Conductor server has an index for, and all that are given must
 * hold. Workflow variables are not indexed: read them with {@link WorkflowHandle#query} from the
 * executions found. A server adds to its index a moment after an execution starts or changes, so a
 * search can miss the latest change; {@link WorkflowHandle#status()} never does.
 */
public final class WorkflowSearch<R> {

    private static final int PAGE = 500;

    /** What the server's query language reads as its own, with no way to escape it. */
    private static final Pattern NOT_A_VALUE = Pattern.compile("[\"'(),*]| AND ");

    private final Conductor conductor;
    private final WorkflowClient client;
    private final Method workflow;
    private final List<String> conditions = new ArrayList<>();
    private String text = "*";
    private int offset;
    private int limit = 100;

    WorkflowSearch(Conductor conductor, Method workflow) {
        this.conductor = conductor;
        this.client = new WorkflowClient(conductor.client());
        this.workflow = workflow;
        conditions.add("workflowType=\"" + value("workflow name", WorkflowSpec.nameOf(workflow)) + "\"");
    }

    /** Executions with one of these statuses. */
    public WorkflowSearch<R> status(WorkflowStatus first, WorkflowStatus... others) {
        conditions.add("status IN (" + Stream.concat(Stream.of(first), Stream.of(others))
                .map(WorkflowStatus::name).distinct().collect(Collectors.joining(",")) + ")");
        return this;
    }

    /** Executions started with this correlation id. */
    public WorkflowSearch<R> correlationId(String correlationId) {
        conditions.add("correlationId=\"" + value("correlation id", correlationId) + "\"");
        return this;
    }

    public WorkflowSearch<R> startedAfter(Instant time) {
        conditions.add("startTime>" + time.toEpochMilli());
        return this;
    }

    public WorkflowSearch<R> startedBefore(Instant time) {
        conditions.add("startTime<" + time.toEpochMilli());
        return this;
    }

    /** Executions with this text in their input or output. How text is matched depends on the server's index. */
    public WorkflowSearch<R> text(String text) {
        if (text.isBlank()) {
            throw new IllegalArgumentException("the text to search for is blank");
        }
        this.text = text;
        return this;
    }

    /** At most this many executions; 100 by default. */
    public WorkflowSearch<R> limit(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1, was " + limit);
        }
        this.limit = limit;
        return this;
    }

    /** Leaves out this many of the newest ones: for pages, {@code offset(page * size).limit(size)}. */
    public WorkflowSearch<R> offset(int offset) {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must not be negative, was " + offset);
        }
        this.offset = offset;
        return this;
    }

    /** Runs the search. Reads nothing more of the executions than their ids. */
    public List<WorkflowHandle<R>> list() {
        // a set: an execution that starts between two pages moves the last of one into the next
        Set<String> ids = new LinkedHashSet<>();
        for (int read = 0; read < limit; read += PAGE) {
            int size = Math.min(PAGE, limit - read);
            List<WorkflowSummary> page = page(offset + read, size).getResults();
            page.forEach(summary -> ids.add(summary.getWorkflowId()));
            if (page.size() < size) {
                break;
            }
        }
        return ids.stream().map(id -> new WorkflowHandle<R>(conductor, id, workflow.getGenericReturnType())).toList();
    }

    /** How many executions match, whatever {@link #limit} and {@link #offset} are. */
    public long count() {
        return page(0, 1).getTotalHits();
    }

    private SearchResult<WorkflowSummary> page(int start, int size) {
        return client.search(start, size, "startTime:DESC", text, String.join(" AND ", conditions));
    }

    private static String value(String what, String value) {
        if (value.isBlank() || NOT_A_VALUE.matcher(value).find()) {
            throw new IllegalArgumentException("the server cannot search for the " + what + " '" + value
                    + "': it must not be blank, or have quotes, parentheses, commas, * or ' AND ' in it");
        }
        return value;
    }
}
