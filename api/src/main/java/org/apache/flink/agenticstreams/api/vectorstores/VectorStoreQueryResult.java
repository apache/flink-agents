/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.flink.agenticstreams.api.vectorstores;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;

import java.util.ArrayList;
import java.util.List;

/**
 * Result of a vector store query.
 *
 * <p>Wraps the list of {@link Document} instances returned by a {@link BaseVectorStore} query in a
 * simple value object.
 */
@Stable(since = ApiVersions.V1_0_0)
public class VectorStoreQueryResult {
    /** The documents matched by the query, ordered by relevance. */
    private final List<Document> documents;

    /**
     * Creates a new query result.
     *
     * @param documents the matched documents
     */
    @JsonCreator
    public VectorStoreQueryResult(@JsonProperty("documents") List<Document> documents) {
        // Kryo restores lists by adding entries; keep a mutable copy so unmodifiable or
        // immutable lists survive Flink keyed-state reads and checkpoint recovery.
        this.documents = documents == null ? null : new ArrayList<>(documents);
    }

    /** Returns the matched documents. */
    public List<Document> getDocuments() {
        return documents;
    }
}
