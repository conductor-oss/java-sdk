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
import java.util.Map;

import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.Json;

/**
 * Adds a document to a vector index, on the server (LLM_INDEX_TEXT): the server embeds its text
 * with the index's model and stores it under its id; adding an id again replaces the document.
 *
 * <pre>
 *   index("add_faq", DOCS).metadata(Map.of("source", url)).add("faq-7", text);
 * </pre>
 */
public final class IndexCall {

    private final Command command;

    IndexCall(String ref, VectorIndex where) {
        command = new Command(Command.Kind.INDEX_TEXT, ref);
        command.explicitRef = ref;
        command.resultType = Void.class;
        VectorIndexes.put(command, where);
        retries(3, Duration.ofSeconds(1));
    }

    /** Retries after a failure, as {@link LlmCall#retries}: 1 or more, the delay rounded up to seconds. */
    public IndexCall retries(int count, Duration delay) {
        command.fields.put("taskDefinition", Entries.retryingDefinition(
                command.name, Entries.aiRetryCount(count), Entries.retryDelaySeconds(delay)));
        return this;
    }

    /** Data kept with the document and returned with it by a search. */
    public IndexCall metadata(Map<String, ?> metadata) {
        command.input.put("metadata", Json.plain(metadata));
        return this;
    }

    /** Embeds and stores the document; returns once it is in the index. */
    public void add(String docId, String text) {
        Command c = command.copy();
        c.input.put("docId", docId);
        c.input.put("text", text);
        Engine.current().call(c);
    }
}
