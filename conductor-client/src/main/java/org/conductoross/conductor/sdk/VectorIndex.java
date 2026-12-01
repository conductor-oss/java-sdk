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

import java.util.Objects;

/**
 * A vector index on the server, for {@link Conductor#index} and {@link Conductor#search}: the
 * vector database (an instance configured on the server, {@code conductor.vectordb.instances}),
 * the index and namespace in it, and the model that turns text into embeddings ({@code
 * provider/model}). Documents and queries must be embedded by the same model.
 *
 * <pre>
 *   static final VectorIndex DOCS = VectorIndex.of("docs", "faq").embeddings("ollama/nomic-embed-text");
 * </pre>
 */
public record VectorIndex(String vectorDB, String index, String namespace, String embeddingProvider,
        String embeddingModel, Integer dimensions) {

    public VectorIndex {
        Objects.requireNonNull(vectorDB, "vectorDB");
        Objects.requireNonNull(index, "index");
        Objects.requireNonNull(namespace, "namespace");
    }

    /** An index of a vector database, in the namespace {@code default}. */
    public static VectorIndex of(String vectorDB, String index) {
        return new VectorIndex(vectorDB, index, "default", null, null, null);
    }

    public VectorIndex namespace(String namespace) {
        return new VectorIndex(vectorDB, index, namespace, embeddingProvider, embeddingModel, dimensions);
    }

    /** The model that embeds documents and queries: {@code provider/model}. */
    public VectorIndex embeddings(String providerAndModel) {
        int slash = providerAndModel.indexOf('/');
        if (slash <= 0) {
            throw new IllegalArgumentException("an embedding model is provider/model, not " + providerAndModel);
        }
        return new VectorIndex(vectorDB, index, namespace, providerAndModel.substring(0, slash),
                providerAndModel.substring(slash + 1), dimensions);
    }

    /** How many dimensions the embeddings have, when the model can make several sizes. */
    public VectorIndex dimensions(int dimensions) {
        if (dimensions < 1) {
            throw new IllegalArgumentException("dimensions must be 1 or more, not " + dimensions);
        }
        return new VectorIndex(vectorDB, index, namespace, embeddingProvider, embeddingModel, dimensions);
    }
}
