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

package org.apache.flink.agenticstreams.api.rerank;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Ranked documents from one synchronous rerank call. */
@Experimental(since = ApiVersions.V1_0_0)
public final class RerankResult {
    private final List<RerankHit> results;
    private final Map<String, Object> usage;
    @Nullable private final String requestId;

    /** Create a result. Use an empty list when no documents are returned. */
    @JsonCreator
    public RerankResult(
            @JsonProperty(value = "results", required = true) List<RerankHit> results,
            @JsonProperty("usage") @Nullable Map<String, Object> usage,
            @JsonProperty("request_id") @Nullable String requestId) {
        // Kryo restores collections by inserting entries. Keep mutable defensive copies
        // internally and expose only read-only views.
        this.results = new ArrayList<>(List.copyOf(Objects.requireNonNull(results, "results")));
        this.usage = usage == null ? new LinkedHashMap<>() : new LinkedHashMap<>(usage);
        this.requestId = requestId;
    }

    public List<RerankHit> getResults() {
        return Collections.unmodifiableList(results);
    }

    public Map<String, Object> getUsage() {
        return Collections.unmodifiableMap(usage);
    }

    @JsonProperty("request_id")
    @Nullable
    public String getRequestId() {
        return requestId;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof RerankResult)) {
            return false;
        }
        RerankResult other = (RerankResult) obj;
        return Objects.equals(results, other.results)
                && Objects.equals(usage, other.usage)
                && Objects.equals(requestId, other.requestId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(results, usage, requestId);
    }

    @Override
    public String toString() {
        return "RerankResult{"
                + "results="
                + results
                + ", usage="
                + usage
                + ", requestId='"
                + requestId
                + "'}";
    }
}
