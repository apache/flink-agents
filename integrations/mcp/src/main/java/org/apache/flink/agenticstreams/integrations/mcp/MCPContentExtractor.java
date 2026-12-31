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

package org.apache.flink.agenticstreams.integrations.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.apache.flink.agenticstreams.api.chat.messages.AudioBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DocumentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.VideoBlock;

import java.util.Locale;

/**
 * Utility class for converting MCP content items to content blocks.
 *
 * <p>MCP servers can return various content types (text, images, audio, embedded resources). This
 * utility converts each one to the text or media block that is sent to the model.
 */
public class MCPContentExtractor {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Convert a single MCP content item to a content block.
     *
     * <p>Text and embedded text resources become text blocks. Images and audio become media blocks
     * with the item's media type. An embedded blob becomes an image, audio, video or document
     * block, chosen by its media type. Any other item, such as a resource link, becomes a text
     * block holding the item as JSON.
     *
     * @param contentItem A content item from MCP (TextContent, ImageContent, etc.)
     * @return The content block for the item
     * @throws IllegalArgumentException if an embedded blob resource has no media type
     */
    public static DataContentBlock toContentBlock(McpSchema.Content contentItem) {
        if (contentItem instanceof McpSchema.TextContent) {
            return new TextBlock(((McpSchema.TextContent) contentItem).text());
        } else if (contentItem instanceof McpSchema.ImageContent) {
            McpSchema.ImageContent image = (McpSchema.ImageContent) contentItem;
            return ImageBlock.fromBase64(image.mimeType(), image.data());
        } else if (contentItem instanceof McpSchema.AudioContent) {
            McpSchema.AudioContent audio = (McpSchema.AudioContent) contentItem;
            return AudioBlock.fromBase64(audio.mimeType(), audio.data());
        } else if (contentItem instanceof McpSchema.EmbeddedResource) {
            McpSchema.ResourceContents resource =
                    ((McpSchema.EmbeddedResource) contentItem).resource();
            if (resource instanceof McpSchema.TextResourceContents) {
                return new TextBlock(((McpSchema.TextResourceContents) resource).text());
            } else if (resource instanceof McpSchema.BlobResourceContents) {
                McpSchema.BlobResourceContents blob = (McpSchema.BlobResourceContents) resource;
                return toMediaBlock(blob.mimeType(), blob.blob());
            }
        }
        return new TextBlock(toJson(contentItem));
    }

    /** Choose the media block for an embedded blob by the essence of its media type. */
    private static DataContentBlock toMediaBlock(String mimeType, String data) {
        if (mimeType == null || mimeType.isBlank()) {
            throw new IllegalArgumentException(
                    "An embedded MCP blob resource has no media type (mimeType).");
        }
        String essence = mimeType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if (essence.startsWith("image/")) {
            return ImageBlock.fromBase64(mimeType, data);
        } else if (essence.startsWith("audio/")) {
            return AudioBlock.fromBase64(mimeType, data);
        } else if (essence.startsWith("video/")) {
            return VideoBlock.fromBase64(mimeType, data);
        }
        return DocumentBlock.fromBase64(mimeType, data);
    }

    private static String toJson(McpSchema.Content contentItem) {
        try {
            return MAPPER.writeValueAsString(contentItem);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "Cannot serialize MCP content of type " + contentItem.type(), e);
        }
    }

    /** Private constructor to prevent instantiation. */
    private MCPContentExtractor() {
        throw new UnsupportedOperationException("Utility class");
    }
}
