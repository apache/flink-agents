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

package org.apache.flink.agents.api.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.java.typeutils.runtime.kryo.KryoSerializer;
import org.apache.flink.core.memory.DataInputDeserializer;
import org.apache.flink.core.memory.DataOutputSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ToolResponseTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void onlyContentBlocksAreProjectedIntoTheModelMessage() throws Exception {
        ToolResponse response =
                ToolResponse.success(
                                List.of(
                                        new TextBlock("before"),
                                        ImageBlock.fromBytes("image/png", new byte[] {1}),
                                        new TextBlock("after")))
                        .withMetadata(Map.of("private", "internal"));
        ToolResultBlock result = response.withCall("call", "tool").toResultBlock();
        assertThat(result.getBlocks()).containsExactlyElementsOf(response.getBlocks());
        assertThat(result.getMetadata()).isEmpty();
        assertThat(response.getText()).isEqualTo("beforeafter");
        assertThat(mapper.writeValueAsString(result)).doesNotContain("internal");
        JsonNode wire = mapper.valueToTree(response);
        assertThat(wire.has("result")).isFalse();
        assertThat(wire.has("text")).isFalse();
        assertThat(wire.size()).isEqualTo(5);
        assertThat(mapper.treeToValue(wire, ToolResponse.class)).isEqualTo(response);
    }

    @Test
    void emptyContentDoesNotFallBackToNullText() {
        ToolResponse response = ToolResponse.success(List.of());
        assertThat(response.getText()).isEmpty();
        assertThat(response.withCall("call", "tool").toResultBlock().getBlocks()).isEmpty();
    }

    @Test
    void errorsProduceModelFacingTextWithoutApplicationMetadata() {
        ToolResponse response =
                ToolResponse.error("failed")
                        .withMetadata(Map.of("binary", new byte[] {(byte) 0xff}));
        ToolResultBlock result = response.withCall("call", "tool").toResultBlock();
        assertThat(result.isError()).isTrue();
        assertThat(result.getText()).isEqualTo("failed");
        assertThat(result.getMetadata()).isEmpty();
    }

    @Test
    void errorUsesTheMessageAsTextAndDiagnostic() {
        ToolResponse response = ToolResponse.error("not found");

        assertThat(response.getBlocks()).containsExactly(new TextBlock("not found"));
        assertThat(response.getError()).isEqualTo("not found");
        assertThat(ToolResponse.error("").isError()).isTrue();
        assertThat(ToolResponse.error(new IllegalStateException()).getError())
                .isEqualTo("IllegalStateException");
        assertThat(ToolResponse.error(new IllegalStateException("why")).getError())
                .isEqualTo("why");
    }

    @Test
    void theErrorAloneDecidesFailure() {
        assertThat(ToolResponse.success(List.of(new TextBlock("failed"))).isSuccess()).isTrue();
        assertThat(ToolResponse.error("shown").withBlocks(List.of(new TextBlock("x"))).isError())
                .isTrue();
    }

    @Test
    void anErrorResponseWithoutBlocksIsRejectedOnCreationAndFromJson() {
        assertThatThrownBy(() -> ToolResponse.error("failed").withBlocks(List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one content block");
        assertThatThrownBy(
                        () ->
                                mapper.readValue(
                                        "{\"blocks\":[],\"error\":\"failed\"}", ToolResponse.class))
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one content block");
    }

    @Test
    void anErrorResponseSendsItsOwnBlocksAndNeverTheDiagnostic() throws Exception {
        ToolResponse response =
                ToolResponse.error("connection refused: db-7")
                        .withBlocks(List.of(new TextBlock("try another query")))
                        .withCall("call", "tool");

        ToolResultBlock block = response.toResultBlock();

        assertThat(block.isError()).isTrue();
        assertThat(block.getText()).isEqualTo("try another query");
        assertThat(mapper.writeValueAsString(block)).doesNotContain("db-7");
    }

    @Test
    void withBlocksAndWithMetadataKeepEveryOtherField() {
        ToolResponse base =
                ToolResponse.error("why").withMetadata(Map.of("k", "v")).withCall("c", "t");

        ToolResponse replaced = base.withBlocks(List.of(new TextBlock("shown")));

        assertThat(replaced.getCallId()).isEqualTo("c");
        assertThat(replaced.getToolName()).isEqualTo("t");
        assertThat(replaced.getError()).isEqualTo("why");
        assertThat(replaced.getMetadata()).containsEntry("k", "v");
        assertThat(replaced.withMetadata(Map.of()).getBlocks())
                .containsExactly(new TextBlock("shown"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"success\":true",
                "\"success\":false",
                "\"execution_time_ms\":7",
                "\"callId\":\"c\""
            })
    void aWirePayloadWithARemovedOrMisspelledFieldIsRejected(String extra) {
        String json = "{\"blocks\":[{\"type\":\"text\",\"text\":\"x\"}]," + extra + "}";

        assertThatThrownBy(() -> mapper.readValue(json, ToolResponse.class))
                .isInstanceOf(com.fasterxml.jackson.databind.JsonMappingException.class);
    }

    @Test
    void theWireUsesErrorAndSnakeCaseNames() throws Exception {
        ToolResponse response =
                ToolResponse.error("why")
                        .withBlocks(List.of(new TextBlock("shown")))
                        .withCall("c", "t");

        JsonNode wire = mapper.valueToTree(response);

        assertThat(wire.get("error").asText()).isEqualTo("why");
        assertThat(wire.get("call_id").asText()).isEqualTo("c");
        assertThat(wire.get("tool_name").asText()).isEqualTo("t");
        assertThat(wire.has("success")).isFalse();
        assertThat(mapper.treeToValue(wire, ToolResponse.class)).isEqualTo(response);
    }

    @Test
    void metadataSurvivesKryoRoundTrip() throws Exception {
        KryoSerializer<ToolResponse> serializer =
                new KryoSerializer<>(
                        ToolResponse.class, new ExecutionConfig().getSerializerConfig());
        for (ToolResponse response :
                List.of(
                        ToolResponse.text("result"),
                        ToolResponse.error("failed"),
                        ToolResponse.text("result").withMetadata(Map.of()),
                        ToolResponse.text("result").withMetadata(Map.of("id", "x")),
                        ToolResponse.text("result").withMetadata(Map.of("id", "x", "count", 2)))) {
            DataOutputSerializer output = new DataOutputSerializer(128);
            serializer.serialize(response, output);
            ToolResponse restored =
                    serializer.deserialize(new DataInputDeserializer(output.getCopyOfBuffer()));
            assertThat(restored).isEqualTo(response);
            assertThat(restored.getMetadata().toString())
                    .isEqualTo(response.getMetadata().toString());
        }
    }
}
