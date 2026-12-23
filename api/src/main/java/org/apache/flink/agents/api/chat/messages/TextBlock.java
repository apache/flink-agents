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

package org.apache.flink.agents.api.chat.messages;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.annotation.Stable;

import javax.annotation.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * A plain-text, immutable part of a {@link ChatMessage}. Its optional read-only metadata holds
 * provider- or application-specific data that belongs to this block, as for the other block types.
 */
@Stable(since = ApiVersions.V1_0_0)
public final class TextBlock extends DataContentBlock {

    private final String text;

    // A mutable copy, so that Flink 1.20's Kryo can rebuild it from state; getMetadata() returns an
    // unmodifiable view.
    private final Map<String, Object> metadata;

    public TextBlock(String text) {
        this(text, null);
    }

    /** Creates a text block with provider- or application-specific metadata. */
    public TextBlock(String text, @Nullable Map<String, Object> metadata) {
        if (text == null) {
            throw new IllegalArgumentException("A text block requires non-null text.");
        }
        this.text = text;
        this.metadata = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
    }

    /**
     * Wire-format construction, matching the Python model: an omitted {@code text} defaults to the
     * empty string, while an explicit {@code null} or a non-string value is rejected. The parameter
     * is a {@link JsonNode} because a {@code String} parameter cannot tell those two cases apart —
     * Jackson passes {@code null} for both.
     */
    @JsonCreator
    static TextBlock fromJson(
            @JsonProperty("text") JsonNode text,
            @JsonProperty("metadata") @Nullable Map<String, Object> metadata) {
        if (text == null) {
            return new TextBlock("", metadata);
        }
        if (!text.isTextual()) {
            throw new IllegalArgumentException(
                    "A text block's text must be a string, got " + text.getNodeType() + ".");
        }
        return new TextBlock(text.textValue(), metadata);
    }

    public static TextBlock of(String text) {
        return new TextBlock(text);
    }

    public String getText() {
        return text;
    }

    @Override
    public String getType() {
        return "text";
    }

    @Override
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, Object> getMetadata() {
        return Collections.unmodifiableMap(metadata);
    }

    @Override
    @Internal
    public Map<String, Object> sanitize() {
        Map<String, Object> safe = new LinkedHashMap<>();
        safe.put("type", getType());
        safe.put("text", text);
        if (!metadata.isEmpty()) {
            safe.put("metadata", getMetadata());
        }
        return safe;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TextBlock)) return false;
        TextBlock that = (TextBlock) o;
        return Objects.equals(text, that.text) && metadata.equals(that.metadata);
    }

    @Override
    public int hashCode() {
        return Objects.hash(text, metadata);
    }

    @Override
    public String toString() {
        return text;
    }
}
