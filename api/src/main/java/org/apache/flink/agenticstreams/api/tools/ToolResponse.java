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

package org.apache.flink.agenticstreams.api.tools;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Represents the content and status of one tool execution.
 *
 * <p>The ordered {@link #getBlocks() blocks} contain the text and media sent to the model, whether
 * the call succeeded or failed. {@link #getError() error} is a diagnostic for the application: the
 * call failed exactly when it is set, and it is never added to what the model receives. Optional
 * {@link #getMetadata() metadata} holds application data and is not copied into the model's
 * tool-result message. A tool does not have to duplicate its content in metadata.
 *
 * <p>Use {@link #text(String)} for text, {@link #success(List)} for explicit content blocks, and
 * {@link #error(String)} for an unsuccessful operation. Function-tool adapters convert ordinary
 * return values into text blocks before constructing a response. Media content still requires
 * support from the selected model and provider adapter.
 *
 * <p>The framework sets the call ID and tool name on the responses of a {@code ToolResponseEvent}.
 * Both are {@code null} before that, including inside tools and tool hooks.
 */
@Stable(since = ApiVersions.V1_0_0)
// Without this, Jackson would accept and ignore "success" instead of rejecting it.
@JsonAutoDetect(isGetterVisibility = JsonAutoDetect.Visibility.NONE)
public class ToolResponse {

    private final String callId;
    private final String toolName;
    private final List<DataContentBlock> blocks;
    private final Map<String, Object> metadata;
    private final String error;

    @JsonCreator
    private ToolResponse(
            @JsonProperty("call_id") String callId,
            @JsonProperty("tool_name") String toolName,
            @JsonProperty("blocks") List<? extends DataContentBlock> blocks,
            @JsonProperty("metadata") Map<String, Object> metadata,
            @JsonProperty("error") String error) {
        // Kryo restores collections by adding entries; older versions cannot restore Map.of().
        this.blocks = blocks == null ? new ArrayList<>() : new ArrayList<>(List.copyOf(blocks));
        if (error != null && this.blocks.isEmpty()) {
            throw new IllegalArgumentException(
                    "A failed ToolResponse requires at least one content block for the model. Use "
                            + "ToolResponse.error(...) or supply blocks.");
        }
        this.callId = callId;
        this.toolName = toolName;
        this.metadata = metadata == null ? new HashMap<>() : new HashMap<>(metadata);
        this.error = error;
    }

    /** Create a successful response with ordered text and media blocks. */
    public static ToolResponse success(List<? extends DataContentBlock> blocks) {
        return new ToolResponse(null, null, blocks, null, null);
    }

    /** Create a successful response containing one text block. */
    public static ToolResponse text(String text) {
        return success(List.of(new TextBlock(text)));
    }

    /**
     * Create a failed response that uses the message as both the model-facing text and the
     * diagnostic. Use {@link #withBlocks} to show the model something else.
     */
    public static ToolResponse error(String error) {
        Objects.requireNonNull(error, "error cannot be null");
        return new ToolResponse(null, null, List.of(new TextBlock(error)), null, error);
    }

    /**
     * Create a failed response from an exception message, or the exception's simple class name when
     * it has no message. Like {@link #error(String)}, this shows the message to the model.
     */
    public static ToolResponse error(Throwable throwable) {
        String message = throwable.getMessage();
        if (message == null || message.isEmpty()) {
            message = throwable.getClass().getSimpleName();
        }
        return error(message);
    }

    /** Return the ID of the tool call, or {@code null} until the framework sets it. */
    @Nullable
    @Experimental(since = ApiVersions.V1_0_0)
    @JsonProperty("call_id")
    public String getCallId() {
        return callId;
    }

    /** Return the requested tool name, or {@code null} until the framework sets it. */
    @Nullable
    @JsonProperty("tool_name")
    public String getToolName() {
        return toolName;
    }

    /** Return the ordered content sent to the model, for successful and failed calls. */
    public List<DataContentBlock> getBlocks() {
        return Collections.unmodifiableList(blocks);
    }

    /** Return application data, which is not automatically sent to the model. */
    public Map<String, Object> getMetadata() {
        return metadata;
    }

    /** Return a copy with other model-facing content. A failed response requires a block. */
    public ToolResponse withBlocks(List<? extends DataContentBlock> blocks) {
        return new ToolResponse(callId, toolName, blocks, metadata, error);
    }

    public ToolResponse withMetadata(Map<String, Object> metadata) {
        return new ToolResponse(callId, toolName, blocks, metadata, error);
    }

    /**
     * Return a copy identifying the tool call this response answers, as a {@link
     * org.apache.flink.agenticstreams.api.event.ToolResponseEvent} requires. Tools do not need to
     * call this, because the framework identifies their responses.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public ToolResponse withCall(String callId, String toolName) {
        return new ToolResponse(callId, toolName, blocks, metadata, error);
    }

    /** Project the model-facing content, leaving out metadata and the diagnostic. */
    @Internal
    public ToolResultBlock toResultBlock() {
        return new ToolResultBlock(callId, blocks, isError());
    }

    /** Concatenate text blocks in order; media and metadata are excluded. */
    @JsonIgnore
    public String getText() {
        return blocks.stream()
                .filter(TextBlock.class::isInstance)
                .map(block -> ((TextBlock) block).getText())
                .collect(Collectors.joining());
    }

    public boolean isSuccess() {
        return error == null;
    }

    public boolean isError() {
        return error != null;
    }

    /** Return the application diagnostic, or {@code null} when the call succeeded. */
    @Nullable
    public String getError() {
        return error;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        ToolResponse that = (ToolResponse) o;
        return Objects.equals(callId, that.callId)
                && Objects.equals(toolName, that.toolName)
                && Objects.equals(blocks, that.blocks)
                && Objects.equals(metadata, that.metadata)
                && Objects.equals(error, that.error);
    }

    @Override
    public int hashCode() {
        return Objects.hash(callId, toolName, blocks, metadata, error);
    }

    @Override
    public String toString() {
        return isSuccess() ? getText() : error;
    }
}
