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

import javax.annotation.Nullable;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A document retrieved from vector store search.
 *
 * <p>Represents a single piece of content with associated metadata. This class is generic to
 * support different content types while maintaining consistent metadata and identification
 * structure.
 */
@Stable(since = ApiVersions.V1_0_0)
public class Document {

    /** Unique identifier of the document (if available). */
    private final String id;

    /** The actual content of the document. */
    private final String content;

    /** Document metadata such as source, author, timestamp, etc. */
    private final Map<String, Object> metadata;

    private @Nullable float[] embedding;

    /**
     * Relevance within this query. Higher scores indicate closer matches. The scale depends on the
     * store and metric. Null for ordinary reads and hits without a usable score.
     */
    private @Nullable Float score;

    public Document(String content, Map<String, Object> metadata, String id) {
        this(content, metadata, id, null, null);
    }

    public Document(
            String content, Map<String, Object> metadata, String id, @Nullable float[] embedding) {
        this(content, metadata, id, embedding, null);
    }

    @JsonCreator
    public Document(
            @JsonProperty("content") String content,
            @JsonProperty("metadata") Map<String, Object> metadata,
            @JsonProperty("id") String id,
            @JsonProperty("embedding") @Nullable float[] embedding,
            @JsonProperty("score") @Nullable Float score) {
        this.content = content;
        // Kryo restores maps by adding entries; older versions cannot restore Map.of().
        this.metadata = metadata == null ? null : new LinkedHashMap<>(metadata);
        this.id = id;
        this.embedding = embedding;
        this.score = SearchScoreConversions.finiteScore(score);
    }

    public String getContent() {
        return content;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public String getId() {
        return id;
    }

    public void setEmbedding(float[] embedding) {
        this.embedding = embedding;
    }

    @Nullable
    public float[] getEmbedding() {
        return embedding;
    }

    @Nullable
    public Float getScore() {
        return score;
    }

    public void setScore(@Nullable Float score) {
        this.score = SearchScoreConversions.finiteScore(score);
    }

    @Override
    public boolean equals(Object o) {
        if (o == null || getClass() != o.getClass()) return false;
        Document document = (Document) o;
        return Objects.equals(id, document.id)
                && Objects.equals(content, document.content)
                && Objects.equals(metadata, document.metadata)
                && Arrays.equals(embedding, document.embedding)
                && Objects.equals(score, document.score);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, content, metadata, Arrays.hashCode(embedding), score);
    }

    @Override
    public String toString() {
        return "Document{"
                + "id='"
                + id
                + '\''
                + ", content='"
                + content
                + '\''
                + ", metadata="
                + metadata
                + ", embedding="
                + Arrays.toString(embedding)
                + ", score="
                + score
                + '}';
    }
}
