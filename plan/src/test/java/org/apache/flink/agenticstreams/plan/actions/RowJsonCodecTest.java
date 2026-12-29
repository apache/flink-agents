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

import com.fasterxml.jackson.core.JsonProcessingException;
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
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Date;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Value and type preservation for structured chat output. */
class RowJsonCodecTest {
    @ParameterizedTest
    @MethodSource("basicFields")
    void roundTripsBasicFields(TypeInformation<?> type, Object value) throws Exception {
        RowJsonCodec codec = new RowJsonCodec(new RowTypeInfo(type));
        Row restored = codec.deserialize(codec.serialize(Row.of(value)));
        assertThat(restored.getField("f0")).isEqualTo(value);
        if (value != null) {
            assertThat(restored.getField("f0")).isInstanceOf(type.getTypeClass());
        }
    }

    static Stream<Arguments> basicFields() {
        return Stream.of(
                Arguments.of(BasicTypeInfo.STRING_TYPE_INFO, "订单\n\"quoted\""),
                Arguments.of(BasicTypeInfo.BOOLEAN_TYPE_INFO, true),
                Arguments.of(BasicTypeInfo.CHAR_TYPE_INFO, '文'),
                Arguments.of(BasicTypeInfo.BYTE_TYPE_INFO, Byte.MIN_VALUE),
                Arguments.of(BasicTypeInfo.SHORT_TYPE_INFO, Short.MAX_VALUE),
                Arguments.of(BasicTypeInfo.INT_TYPE_INFO, 42),
                Arguments.of(BasicTypeInfo.LONG_TYPE_INFO, 7L),
                Arguments.of(BasicTypeInfo.LONG_TYPE_INFO, Long.MAX_VALUE),
                Arguments.of(BasicTypeInfo.DOUBLE_TYPE_INFO, -0.0d),
                Arguments.of(BasicTypeInfo.FLOAT_TYPE_INFO, 0.1f),
                Arguments.of(BasicTypeInfo.DOUBLE_TYPE_INFO, -2.5d),
                Arguments.of(BasicTypeInfo.BIG_INT_TYPE_INFO, BigInteger.TEN.pow(30)),
                Arguments.of(
                        BasicTypeInfo.BIG_DEC_TYPE_INFO,
                        new BigDecimal("12345678901234567890.123400")),
                Arguments.of(BasicTypeInfo.DATE_TYPE_INFO, new Date(1234567890123L)),
                Arguments.of(
                        BasicTypeInfo.INSTANT_TYPE_INFO,
                        Instant.parse("2026-01-01T12:34:56.123456789Z")),
                Arguments.of(BasicTypeInfo.INSTANT_TYPE_INFO, null),
                Arguments.of(BasicTypeInfo.VOID_TYPE_INFO, null));
    }

    @Test
    void namedRowsUseSchemaOrderAndDistinguishMissingFromNull() throws Exception {
        RowJsonCodec codec =
                new RowJsonCodec(
                        new RowTypeInfo(
                                new TypeInformation<?>[] {
                                    BasicTypeInfo.LONG_TYPE_INFO, BasicTypeInfo.STRING_TYPE_INFO
                                },
                                new String[] {"qty", "label"}));
        Row row = Row.withNames();
        row.setField("label", null);
        row.setField("qty", 7L);
        String json = codec.serialize(row);
        assertThat(json).isEqualTo("{\"qty\":7,\"label\":null}");
        assertThat(codec.deserialize(json)).isEqualTo(row);
        assertThatThrownBy(() -> codec.deserialize("{\"qty\":7}"))
                .isInstanceOf(JsonProcessingException.class)
                .hasMessageContaining("label");
    }

    @Test
    void hybridRowsUseFieldNamesWhenPositionsDifferFromTheSchema() throws Exception {
        TypeInformation<?>[] types = {BasicTypeInfo.LONG_TYPE_INFO, BasicTypeInfo.LONG_TYPE_INFO};
        RowTypeInfo source = new RowTypeInfo(types, new String[] {"b", "a"});
        var serializer = source.createSerializer(new SerializerConfigImpl());
        var out = new DataOutputSerializer(32);
        serializer.serialize(Row.of(2L, 1L), out);
        Row hybrid = serializer.deserialize(new DataInputDeserializer(out.getCopyOfBuffer()));
        assertThat(hybrid.getField(0)).isEqualTo(2L);
        assertThat(hybrid.getField("a")).isEqualTo(1L);

        RowJsonCodec codec = new RowJsonCodec(new RowTypeInfo(types, new String[] {"a", "b"}));
        assertThat(codec.serialize(hybrid)).isEqualTo("{\"a\":1,\"b\":2}");
    }

    @Test
    void ignoresNestedExtraFieldsAndKeepsDeclaredFieldOrder() throws Exception {
        RowJsonCodec codec =
                new RowJsonCodec(
                        new RowTypeInfo(
                                BasicTypeInfo.STRING_TYPE_INFO, BasicTypeInfo.INT_TYPE_INFO));
        Row row = codec.deserialize("{\"f1\":2,\"extra\":{\"f0\":[1]},\"f0\":\"ok\"}");
        assertThat(row.getFieldNames(false)).containsExactly("f0", "f1");
        assertThat(row.getField("f0")).isEqualTo("ok");
        assertThat(row.getField("f1")).isEqualTo(2);
    }

    @Test
    void rejectsMismatchedRowsBeforeWritingJson() {
        RowJsonCodec codec = new RowJsonCodec(new RowTypeInfo(BasicTypeInfo.LONG_TYPE_INFO));
        Row other = Row.withNames();
        other.setField("other", 1L);
        assertThatThrownBy(() -> codec.serialize(other))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.serialize(Row.of(1L, 2L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> codec.serialize(Row.of(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"f0\":", "{\"f0\":7", "{\"f0\":7} {}", "{\"f0\":7} trailing"})
    void requiresOneCompleteJsonObject(String json) {
        RowJsonCodec codec = new RowJsonCodec(new RowTypeInfo(BasicTypeInfo.INT_TYPE_INFO));
        assertThatThrownBy(() -> codec.deserialize(json))
                .isInstanceOf(JsonProcessingException.class);
    }

    @ParameterizedTest
    @MethodSource("invalidFields")
    void rejectsInvalidFieldsAsParseFailures(TypeInformation<?> type, String jsonValue) {
        RowJsonCodec codec = new RowJsonCodec(new RowTypeInfo(type));
        assertThatThrownBy(() -> codec.deserialize("{\"f0\":" + jsonValue + "}"))
                .isInstanceOf(JsonProcessingException.class);
    }

    static Stream<Arguments> invalidFields() {
        return Stream.of(
                Arguments.of(BasicTypeInfo.DATE_TYPE_INFO, "\"2025-02-29\""),
                Arguments.of(BasicTypeInfo.INSTANT_TYPE_INFO, "1e100"),
                Arguments.of(BasicTypeInfo.INSTANT_TYPE_INFO, "-1.5"),
                Arguments.of(BasicTypeInfo.INSTANT_TYPE_INFO, "\"-1.5\""),
                Arguments.of(BasicTypeInfo.INSTANT_TYPE_INFO, "\"2025-02-29T00:00:00Z\""),
                Arguments.of(BasicTypeInfo.INSTANT_TYPE_INFO, Long.toString(Long.MAX_VALUE)),
                Arguments.of(BasicTypeInfo.INSTANT_TYPE_INFO, Long.toString(Long.MIN_VALUE)),
                Arguments.of(BasicTypeInfo.BYTE_TYPE_INFO, "128"),
                Arguments.of(BasicTypeInfo.BYTE_TYPE_INFO, "-129"),
                Arguments.of(BasicTypeInfo.SHORT_TYPE_INFO, "32768"),
                Arguments.of(BasicTypeInfo.INT_TYPE_INFO, "2147483648"),
                Arguments.of(BasicTypeInfo.LONG_TYPE_INFO, "9223372036854775808"),
                Arguments.of(BasicTypeInfo.LONG_TYPE_INFO, "1.5"),
                Arguments.of(BasicTypeInfo.FLOAT_TYPE_INFO, "1e40"),
                Arguments.of(BasicTypeInfo.DOUBLE_TYPE_INFO, "1e310"),
                Arguments.of(BasicTypeInfo.BOOLEAN_TYPE_INFO, "1"),
                Arguments.of(BasicTypeInfo.INT_TYPE_INFO, "\"42\""),
                Arguments.of(BasicTypeInfo.STRING_TYPE_INFO, "2"),
                Arguments.of(BasicTypeInfo.DATE_TYPE_INFO, "\"\""),
                Arguments.of(BasicTypeInfo.CHAR_TYPE_INFO, "\"ab\""),
                Arguments.of(BasicTypeInfo.VOID_TYPE_INFO, "1"));
    }
}
