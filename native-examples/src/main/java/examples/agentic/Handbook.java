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

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.SearchCall.Hit;
import org.conductoross.conductor.sdk.VectorIndex;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;

import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.index;
import static org.conductoross.conductor.sdk.Conductor.llm;
import static org.conductoross.conductor.sdk.Conductor.search;

/**
 * RAG: answers from your own documents, with their sources.
 *
 * <p>One workflow adds documents to a vector index: the server embeds each with the index's model
 * and stores it in the vector database, every document at once in a lane of its own. Another
 * answers a question: it finds the documents nearest to it, gives them to the model as the only
 * context, and returns the answer with the ids it came from. The vector database and the models
 * are configured on the server; the code names them.
 *
 * <pre>
 *   VectorIndex.of(db, index).embeddings("provider/model")   where the documents are, and the model
 *                                                            that embeds them and the questions
 *   index(ref, DOCS).metadata(...).add(id, text)            add (or replace) a document
 *   search(ref, DOCS).maxResults(n).query(text)             the nearest documents, nearest first
 * </pre>
 *
 * <p>Needs a vector database on the server ({@code conductor.vectordb.instances}, here one named
 * {@code docs}: Postgres with pgvector) and an embedding model; {@code
 * native-examples/stubs/ai_stub.py} serves stand-in embeddings at {@code /api/embed} for the server's
 * Ollama provider ({@code conductor.ai.ollama.baseURL}) and the stand-in model {@code rag-answerer}.
 */
public class Handbook {

    static final VectorIndex DOCS = VectorIndex.of("docs", "handbook").namespace("Handbook").embeddings("ollama/stub-embed");
    static final String ANSWERER = "litellm/rag-answerer";

    public record Doc(String id, String title, String text) {}

    public record Answer(String text, List<String> sources) {}

    @Workflow(name = "ingest_handbook")
    public int ingest(List<Doc> docs) {
        // every document at once, each in a lane of its own
        fanOut("add_docs", docs, doc -> {
            index("add", DOCS).metadata(Map.of("title", doc.title())).add(doc.id(), doc.text());
            return doc.id();
        });
        return docs.size();
    }

    @Workflow(name = "ask_handbook")
    public Answer ask(String question) {
        List<Hit> hits = search("find", DOCS).maxResults(2).query(question);
        StringBuilder context = new StringBuilder();
        for (Hit hit : hits) {
            context.append('[').append(hit.docId()).append("] ").append(hit.text()).append('\n');
        }
        String answer = llm("answer").model(ANSWERER)
                .system("Answer only from the context. Cite the [id] of what you use. If it is not there, say so.")
                .prompt("Context:\n" + context + "\nQuestion: " + question)
                .as(String.class);
        return new Answer(answer, hits.stream().map(Hit::docId).toList());
    }

    static final List<Doc> HANDBOOK = List.of(
            new Doc("refunds", "Refunds", "Refunds are paid back to the card within five days."),
            new Doc("shipping", "Shipping", "Orders ship within two days and arrive in a week."),
            new Doc("returns", "Returns", "Items can be returned within thirty days with the receipt."));

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(Handbook.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here, and waits for its result
            Handbook handbook = conductor.proxy(Handbook.class, Duration.ofSeconds(60));
            System.out.println("added:  " + handbook.ingest(HANDBOOK));
            WorkflowHandle<Answer> run = conductor.start(() -> handbook.ask("How long do refunds take?"));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(60)));
        } finally {
            client.shutdown();
        }
    }
}
