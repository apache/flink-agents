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

package org.apache.flink.agenticstreams.api.media;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Output of a finished generation, transcription, or synthesis. */
@Experimental(since = ApiVersions.V1_0_0)
public final class MediaResult<T extends DataContentBlock> {
    private final List<T> content;
    @Nullable private final Long expiresAtMs;
    private final Map<String, Object> usage;
    @Nullable private final String requestId;
    private final Map<String, Object> metadata;

    @JsonCreator
    public MediaResult(
            @JsonProperty(value = "content", required = true) List<T> content,
            @JsonProperty("expires_at_ms") @Nullable Long expiresAtMs,
            @JsonProperty("usage") @Nullable Map<String, Object> usage,
            @JsonProperty("request_id") @Nullable String requestId,
            @JsonProperty("metadata") @Nullable Map<String, Object> metadata) {
        // Kryo restores collections by adding entries, so the fields must stay mutable.
        this.content = new ArrayList<>(List.copyOf(Objects.requireNonNull(content, "content")));
        this.expiresAtMs = expiresAtMs;
        this.usage = usage == null ? new LinkedHashMap<>() : new LinkedHashMap<>(usage);
        this.requestId = requestId;
        this.metadata = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
    }

    public List<T> getContent() {
        return Collections.unmodifiableList(content);
    }

    @JsonProperty("expires_at_ms")
    @Nullable
    public Long getExpiresAtMs() {
        return expiresAtMs;
    }

    public Map<String, Object> getUsage() {
        return Collections.unmodifiableMap(usage);
    }

    @JsonProperty("request_id")
    @Nullable
    public String getRequestId() {
        return requestId;
    }

    public Map<String, Object> getMetadata() {
        return Collections.unmodifiableMap(metadata);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof MediaResult)) {
            return false;
        }
        MediaResult<?> other = (MediaResult<?>) obj;
        return Objects.equals(content, other.content)
                && Objects.equals(expiresAtMs, other.expiresAtMs)
                && Objects.equals(usage, other.usage)
                && Objects.equals(requestId, other.requestId)
                && Objects.equals(metadata, other.metadata);
    }

    @Override
    public int hashCode() {
        return Objects.hash(content, expiresAtMs, usage, requestId, metadata);
    }

    @Override
    public String toString() {
        return "MediaResult{"
                + "content="
                + content
                + ", expiresAtMs="
                + expiresAtMs
                + ", usage="
                + usage
                + ", requestId='"
                + requestId
                + "', metadata="
                + metadata
                + '}';
    }
}
