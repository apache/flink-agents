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

package org.apache.flink.agenticstreams.api.embedding.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;

import javax.annotation.Nullable;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Embedding provider result with optional token usage metadata.
 *
 * <p>Each vector must be non-empty. A batch may contain no vectors.
 *
 * @param <T> {@code float[]} for a single input or {@code List<float[]>} for a batch
 */
@Stable(since = ApiVersions.V1_0_0)
public class EmbeddingResult<T> {
    private final T embeddings;

    @Nullable private final EmbeddingTokenUsage tokenUsage;

    @SuppressWarnings("unchecked")
    public EmbeddingResult(T embeddings, @Nullable EmbeddingTokenUsage tokenUsage) {
        if (embeddings instanceof List) {
            List<?> list = (List<?>) embeddings;
            list.forEach(EmbeddingResult::validateVector);
            this.embeddings = (T) copyForStateRestore(list);
        } else {
            validateVector(embeddings);
            this.embeddings = embeddings;
        }
        this.tokenUsage = tokenUsage;
    }

    private static List<?> copyForStateRestore(List<?> list) {
        Class<?> clazz = list.getClass();
        if (clazz == ArrayList.class) {
            return new ArrayList<>(list);
        }
        if (clazz == LinkedList.class) {
            return new LinkedList<>(list);
        }
        // Non-public java.util list wrappers (such as List.of, Collections.emptyList,
        // Collections.unmodifiableList, Arrays.asList, and subList views) cannot be restored by
        // Kryo's CollectionSerializer. Because their concrete classes are non-public, callers can
        // only infer a supertype of ArrayList (such as List), so replacing them with ArrayList
        // preserves the inferred type T while keeping Flink keyed state restorable. Public List
        // subclasses are preserved as-is so callers inferring a concrete subtype never hit
        // ClassCastException.
        if (!Modifier.isPublic(clazz.getModifiers())
                && "java.util".equals(clazz.getPackageName())) {
            return new ArrayList<>(list);
        }
        return list;
    }

    private static void validateVector(Object vector) {
        if (vector instanceof float[] && ((float[]) vector).length == 0) {
            throw new IllegalArgumentException("Embedding vectors must be non-empty");
        }
    }

    public T getEmbeddings() {
        return embeddings;
    }

    @Nullable
    public EmbeddingTokenUsage getTokenUsage() {
        return tokenUsage;
    }

    @JsonCreator
    private static EmbeddingResult<?> fromJson(
            @JsonProperty("embeddings") List<?> embeddings,
            @JsonProperty("tokenUsage") @Nullable EmbeddingTokenUsage tokenUsage) {
        if (embeddings == null) {
            throw new IllegalArgumentException("EmbeddingResult requires an embeddings array");
        }
        // With non-empty vectors, [] unambiguously represents an empty batch.
        if (embeddings.isEmpty() || embeddings.get(0) instanceof List) {
            return new EmbeddingResult<>(
                    embeddings.stream()
                            .map(vector -> EmbeddingModelUtils.toFloatArray((List<?>) vector))
                            .collect(Collectors.toList()),
                    tokenUsage);
        }
        return new EmbeddingResult<>(EmbeddingModelUtils.toFloatArray(embeddings), tokenUsage);
    }
}
