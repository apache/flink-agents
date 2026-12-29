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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.apache.flink.agenticstreams.api.chat.messages.AudioBlock;
import org.apache.flink.agenticstreams.api.chat.messages.Base64Source;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MediaBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnJre;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link MCPContentExtractor}. */
@DisabledOnJre(JRE.JAVA_11)
class MCPContentExtractorTest {

    private static final String DATA = "iVBORw0KGgo=";

    private static McpSchema.EmbeddedResource blob(String mimeType) {
        return new McpSchema.EmbeddedResource(
                null, new McpSchema.BlobResourceContents("file:///report.bin", mimeType, DATA));
    }

    @Test
    void textBecomesTextBlock() {
        assertThat(MCPContentExtractor.toContentBlock(new McpSchema.TextContent("hello")))
                .isEqualTo(new TextBlock("hello"));
    }

    @Test
    void imageKeepsMediaTypeAndData() {
        McpSchema.ImageContent image =
                new McpSchema.ImageContent(null, DATA, "image/png; name=chart");

        assertThat(MCPContentExtractor.toContentBlock(image))
                .isEqualTo(ImageBlock.fromBase64("image/png; name=chart", DATA));
    }

    @Test
    void audioBecomesAudioBlock() {
        McpSchema.AudioContent audio = new McpSchema.AudioContent(null, DATA, "audio/wav");

        assertThat(MCPContentExtractor.toContentBlock(audio))
                .isEqualTo(AudioBlock.fromBase64("audio/wav", DATA));
    }

    @Test
    void textResourceBecomesTextBlockWithoutUri() {
        McpSchema.EmbeddedResource resource =
                new McpSchema.EmbeddedResource(
                        null,
                        new McpSchema.TextResourceContents(
                                "file:///notes.txt", "text/plain", "notes"));

        assertThat(MCPContentExtractor.toContentBlock(resource)).isEqualTo(new TextBlock("notes"));
    }

    @ParameterizedTest
    @CsvSource({
        "image/png, image",
        "'IMAGE/PNG ; name=x', image",
        "audio/mpeg, audio",
        "video/mp4, video",
        "application/pdf, document",
        "'text/csv; charset=utf-8', document"
    })
    void blobResourceTypeFollowsMediaType(String mimeType, String blockType) {
        DataContentBlock block = MCPContentExtractor.toContentBlock(blob(mimeType));

        assertThat(block.getType()).isEqualTo(blockType);
        MediaBlock media = (MediaBlock) block;
        assertThat(media.getMediaType()).isEqualTo(mimeType);
        assertThat(((Base64Source) media.getSource()).getData()).isEqualTo(DATA);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   "})
    void blobWithoutMediaTypeIsRejected(String mimeType) {
        assertThatThrownBy(() -> MCPContentExtractor.toContentBlock(blob(mimeType)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("An embedded MCP blob resource has no media type (mimeType).");
    }

    @Test
    void resourceLinkBecomesJsonText() throws Exception {
        McpSchema.ResourceLink link =
                new McpSchema.ResourceLink(
                        "report", null, "file:///report.txt", null, null, null, null, null);

        DataContentBlock block = MCPContentExtractor.toContentBlock(link);

        assertThat(block).isInstanceOf(TextBlock.class);
        JsonNode json = new ObjectMapper().readTree(((TextBlock) block).getText());
        assertThat(json.get("uri").asText()).isEqualTo("file:///report.txt");
        assertThat(json.get("name").asText()).isEqualTo("report");
    }
}
