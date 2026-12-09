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

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.Json;

/**
 * Finds the documents of a vector index nearest to a query, on the server (LLM_SEARCH_INDEX): the
 * server embeds the query with the index's model and returns the closest documents, nearest first.
 *
 * <pre>
 *   List&lt;Hit&gt; hits = search("find", DOCS).maxResults(3).query(question);
 * </pre>
 */
public final class SearchCall {

    /** A document found: its id, its text, how close it is (lower is nearer), and its metadata. */
    public record Hit(String docId, String text, double score, Map<String, Object> metadata) {}

    private final Command command;

    SearchCall(String ref, VectorIndex where) {
        command = new Command(Command.Kind.SEARCH_INDEX, ref);
        command.explicitRef = ref;
        command.outputKey = "result";
        command.resultType = Json.MAPPER.getTypeFactory().constructCollectionType(List.class, Hit.class);
        VectorIndexes.put(command, where);
        command.input.put("maxResults", 3);
        retries(3, Duration.ofSeconds(1));
    }

    /** Retries after a failure, as {@link LlmCall#retries}: 1 or more, the delay rounded up to seconds. */
    public SearchCall retries(int count, Duration delay) {
        command.fields.put("taskDefinition", Entries.retryingDefinition(
                command.name, Entries.aiRetryCount(count), Entries.retryDelaySeconds(delay)));
        return this;
    }

    /** How many documents to return at most; 3 by default. */
    public SearchCall maxResults(int maxResults) {
        if (maxResults < 1) {
            throw new IllegalArgumentException("maxResults must be 1 or more, not " + maxResults);
        }
        command.input.put("maxResults", maxResults);
        return this;
    }

    /** The documents nearest to the query, nearest first. */
    @SuppressWarnings("unchecked")
    public List<Hit> query(String text) {
        Command c = command.copy();
        c.input.put("query", text);
        List<Hit> hits = (List<Hit>) Engine.current().call(c);
        return hits == null ? List.of() : hits;
    }
}
