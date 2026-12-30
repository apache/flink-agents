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
package org.apache.flink.agenticstreams.plan.actions;

import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.agents.OutputSchema;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporter;
import org.apache.flink.agenticstreams.plan.ChatFixtures;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.core.memory.DataInputDeserializer;
import org.apache.flink.core.memory.DataOutputSerializer;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

/** Tests for {@link ChatModelAction}. */
class ChatModelActionTest {

    private static final String PARSEABLE_CONTENT = "{\"answer\":\"42\"}";

    @Test
    void structuredOutputPreservesOriginalBlocks() throws Exception {
        ChatMessage original =
                new ChatMessage(
                        MessageRole.ASSISTANT,
                        List.of(
                                new TextBlock("```json\n{\"answer\":42}\n```"),
                                ImageBlock.fromBase64("image/png", "aGk=")),
                        Map.of("provider", "test"));
        Object parsed =
                ChatModelAction.generateStructuredOutput(new ChatResult(original), Map.class);
        assertEquals(Map.of("answer", 42), parsed);
        assertEquals(2, original.getBlocks().size());
        assertEquals("test", original.getMetadata().get("provider"));
        assertFalse(original.getMetadata().containsKey(Agent.STRUCTURED_OUTPUT));
    }

    private static OutputSchema rowSchema() {
        return new OutputSchema(
                new RowTypeInfo(
                        new TypeInformation<?>[] {
                            BasicTypeInfo.STRING_TYPE_INFO, BasicTypeInfo.INT_TYPE_INFO
                        },
                        new String[] {"name", "age"}));
    }

    @Test
    void rowSchemaOutputFillsEveryField() throws Exception {
        Row row =
                (Row)
                        ChatModelAction.generateStructuredOutput(
                                ChatFixtures.response("{\"name\":\"Ada\",\"age\":36}"),
                                rowSchema());
        assertEquals("Ada", row.getField("name"));
        assertEquals(36, row.getField("age"));
    }

    @Test
    void rowSchemaOutputUsesDeclaredTypesBeforeFlinkSerialization() throws Exception {
        RowTypeInfo type =
                new RowTypeInfo(
                        new TypeInformation<?>[] {
                            BasicTypeInfo.INT_TYPE_INFO, BasicTypeInfo.LONG_TYPE_INFO,
                            BasicTypeInfo.SHORT_TYPE_INFO, BasicTypeInfo.FLOAT_TYPE_INFO,
                            BasicTypeInfo.DOUBLE_TYPE_INFO, BasicTypeInfo.LONG_TYPE_INFO
                        },
                        new String[] {"count", "qty", "code", "ratio", "score", "optional"});
        Row row =
                (Row)
                        ChatModelAction.generateStructuredOutput(
                                ChatFixtures.response(
                                        "{\"qty\":7,\"code\":3,\"count\":7,\"ratio\":0.5,"
                                                + "\"score\":1,\"optional\":null,\"extra\":true}"),
                                new OutputSchema(type));

        var serializer = type.createSerializer(new SerializerConfigImpl());
        var out = new DataOutputSerializer(64);
        serializer.serialize(row, out);
        Row restored = serializer.deserialize(new DataInputDeserializer(out.getCopyOfBuffer()));
        assertEquals(7L, row.getField("qty"));
        assertEquals(Row.of(7, 7L, (short) 3, 0.5f, 1.0d, null), restored);
    }

    @Test
    void rowSchemaOutputKeepsExplicitNull() throws Exception {
        Row row =
                (Row)
                        ChatModelAction.generateStructuredOutput(
                                ChatFixtures.response("{\"name\":\"Ada\",\"age\":null}"),
                                rowSchema());
        assertNull(row.getField("age"));
    }

    @Test
    void rowSchemaOutputRejectsMissingField() throws Exception {
        RunnerContext ctx = reportingContext();
        MismatchedInputException error =
                assertThrows(
                        MismatchedInputException.class,
                        () ->
                                ChatModelAction.generateStructuredOutputWithReport(
                                        ctx,
                                        ChatFixtures.response("{\"name\":\"Ada\"}"),
                                        rowSchema()));
        assertTrue(error.getMessage().contains("'age'"));
        verify((ExecutionReporter) ctx)
                .reportExecutionFailed(
                        anyString(),
                        eq(ExecutionReporter.EntityTypes.PARSER),
                        eq(Agent.STRUCTURED_OUTPUT),
                        eq(Map.of()),
                        same(error),
                        eq(ExecutionReporter.ProblemCategories.MODEL_OUTPUT_PARSE_ERROR));
    }

    private static RunnerContext reportingContext() {
        return mock(RunnerContext.class, withSettings().extraInterfaces(ExecutionReporter.class));
    }

    static Stream<Arguments> responses() {
        String json = "{\"key\": \"value\"}";
        String multiline = "{\n  \"key\": \"value\"\n}";
        String embedded = "Here is the json: ```json " + json + " ```";
        return Stream.of(
                Arguments.of("```json\n" + json + "\n```", json),
                Arguments.of("```\n" + json + "\n```", json),
                Arguments.of("  ```json\n" + json + "\n```  ", json),
                Arguments.of(json, json),
                Arguments.of(embedded, embedded),
                Arguments.of("```json\n" + multiline + "\n```", multiline));
    }

    @ParameterizedTest
    @MethodSource("responses")
    void cleanLlmResponse(String input, String expected) {
        assertEquals(expected, ChatModelAction.cleanLlmResponse(input));
    }

    @Test
    void testStructuredOutputParsesToExpectedValue() throws Exception {
        Object parsed =
                ChatModelAction.generateStructuredOutputWithReport(
                        reportingContext(), ChatFixtures.response(PARSEABLE_CONTENT), Map.class);

        assertEquals(Map.of("answer", "42"), parsed);
    }

    @Test
    void testStructuredOutputPreservesResponseUsageAndMetadata() throws Exception {
        TokenUsage usage = new TokenUsage(100L, 0L);
        Map<String, Object> metadata = Map.of("provider", "test");
        ChatResult response =
                new ChatResult(
                        ChatMessage.assistant(PARSEABLE_CONTENT),
                        "provider-model",
                        "response-id",
                        usage,
                        "stop",
                        metadata);

        Object parsed =
                ChatModelAction.generateStructuredOutputWithReport(
                        reportingContext(), response, Map.class);

        assertEquals(Map.of("answer", "42"), parsed);
        assertEquals(usage, response.getUsage());
        assertEquals(metadata, response.getMetadata());
        assertEquals("provider-model", response.getModel());
        assertEquals("stop", response.getFinishReason());
        assertEquals(PARSEABLE_CONTENT, response.getText());
    }
}
