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

import org.conductoross.conductor.sdk.internal.Command;

/** Puts a {@link VectorIndex} in a command's input, as the server's vector tasks read it. */
final class VectorIndexes {

    private VectorIndexes() {}

    static void put(Command command, VectorIndex where) {
        command.input.put("vectorDB", where.vectorDB());
        command.input.put("index", where.index());
        command.input.put("namespace", where.namespace());
        if (where.embeddingModel() != null) {
            command.input.put("embeddingModelProvider", where.embeddingProvider());
            command.input.put("embeddingModel", where.embeddingModel());
        }
        if (where.dimensions() != null) {
            command.input.put("dimensions", where.dimensions());
        }
    }
}
