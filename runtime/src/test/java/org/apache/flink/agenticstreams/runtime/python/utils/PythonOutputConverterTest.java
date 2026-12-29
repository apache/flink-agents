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
package org.apache.flink.agenticstreams.runtime.python.utils;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.tuple.Tuple2;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests reconstruction from Event JSON without an embedded Python interpreter. */
class PythonOutputConverterTest {
    @Test
    void restoresBasicTypesFromNamedPythonRow() throws Exception {
        BigInteger large = BigInteger.TEN.pow(30);
        TypeInformation<Row> type =
                Types.ROW_NAMED(
                        new String[] {"qty", "letter", "price", "time", "seq"},
                        Types.BIG_INT,
                        Types.CHAR,
                        Types.BIG_DEC,
                        Types.INSTANT,
                        Types.INT);
        Map<String, Object> payload =
                Map.of(
                        "type", "Row",
                        "fields", List.of("time", "price", "letter", "qty", "seq"),
                        "values",
                                List.of(
                                        List.of(-1, 123456789),
                                        "12345678901234567890.123400",
                                        "€",
                                        large,
                                        99),
                        "value_types", Map.of("0", "Instant", "1", "BigDecimal"));
        assertThat(fromJson(type, payload))
                .isEqualTo(
                        Row.of(
                                large,
                                '€',
                                new BigDecimal("12345678901234567890.123400"),
                                Instant.ofEpochSecond(-1, 123456789),
                                99));
        assertThat(fromJson(type, Arrays.asList(7, null, null, null, 99)))
                .isEqualTo(Row.of(BigInteger.valueOf(7), null, null, null, 99));
    }

    @Test
    void convertsNestedValuesAndMapKeys() throws Exception {
        assertThat(
                        fromJson(
                                Types.MAP(Types.CHAR, Types.LIST(Types.BIG_INT)),
                                Map.of("A", List.of(7))))
                .isEqualTo(Map.of('A', List.of(BigInteger.valueOf(7))));
        assertThat(fromJson(Types.MAP(Types.BIG_INT, Types.BIG_DEC), Map.of("7", "0.1200")))
                .isEqualTo(Map.of(BigInteger.valueOf(7), new BigDecimal("0.1200")));
        assertThat(
                        fromJson(
                                Types.MAP(Types.BIG_DEC, Types.INSTANT),
                                Map.of("1.20", List.of(-1, 42))))
                .isEqualTo(Map.of(new BigDecimal("1.20"), Instant.ofEpochSecond(-1, 42)));
        assertThat(
                        fromJson(
                                Types.MAP(Types.INSTANT, Types.BIG_DEC),
                                Map.of("1970-01-01T00:00:00Z", 7)))
                .isEqualTo(Map.of(Instant.EPOCH, BigDecimal.valueOf(7)));
    }

    @Test
    void rejectsInvalidBasicValues() {
        assertThatThrownBy(() -> fromJson(Types.BIG_INT, 1.5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fromJson(Types.BIG_DEC, "NaN"))
                .isInstanceOf(IllegalArgumentException.class);
        for (String value : List.of("", "ab", "😀", "\uD800")) {
            assertThatThrownBy(() -> new PythonOutputConverter(Types.CHAR).convert(value))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (Object value :
                List.of(
                        7,
                        "123",
                        List.of(1),
                        List.of(1.5, 0),
                        List.of(1, 0.5),
                        List.of(1, -1),
                        List.of(1, 1_000_000_000),
                        List.of(Long.MAX_VALUE, 0))) {
            assertThatThrownBy(() -> fromJson(Types.INSTANT, value))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void restoresRowFieldsByNameAndConvertsNumbers() throws Exception {
        Object result =
                fromJson(
                        Types.ROW_NAMED(new String[] {"label", "score"}, Types.STRING, Types.LONG),
                        Map.of("score", 42, "label", "ok"));
        assertThat(result).isEqualTo(Row.of("ok", 42L));
    }

    @Test
    void collectionsHaveIndependentRowsAndTuples() throws Exception {
        TypeInformation<Row> rowType = Types.ROW_NAMED(new String[] {"value"}, Types.INT);
        Row result =
                (Row)
                        fromJson(
                                Types.ROW(
                                        Types.LIST(rowType),
                                        Types.MAP(Types.INT, rowType),
                                        Types.OBJECT_ARRAY(rowType),
                                        Types.LIST(Types.TUPLE(Types.LONG, Types.STRING))),
                                List.of(
                                        List.of(Map.of("value", 1), Map.of("value", 2)),
                                        Map.of("7", Map.of("value", 3)),
                                        List.of(Map.of("value", 4), Map.of("value", 5)),
                                        List.of(List.of(6, "a"), List.of(7, "b"))));

        assertThat(result.getField(0)).isEqualTo(List.of(Row.of(1), Row.of(2)));
        assertThat(result.getField(1)).isEqualTo(Map.of(7, Row.of(3)));
        assertThat((Row[]) result.getField(2)).containsExactly(Row.of(4), Row.of(5));
        assertThat(result.getField(3)).isEqualTo(List.of(Tuple2.of(6L, "a"), Tuple2.of(7L, "b")));
    }

    @Test
    void restoresPythonRowJsonEncoding() throws Exception {
        TypeInformation<Row> type =
                Types.ROW_NAMED(new String[] {"label", "score"}, Types.STRING, Types.LONG);
        assertThat(
                        fromJson(
                                type,
                                Map.of(
                                        "type",
                                        "Row",
                                        "values",
                                        List.of(42, "ok"),
                                        "fields",
                                        List.of("score", "label"))))
                .isEqualTo(Row.of("ok", 42L));
        assertThat(fromJson(type, Map.of("type", "Row", "values", List.of("ok", 42))))
                .isEqualTo(Row.of("ok", 42L));
    }

    @Test
    void rejectsMissingNamedRowFields() {
        TypeInformation<Row> rowType = Types.ROW_NAMED(new String[] {"score"}, Types.INT);
        Map<String, Object> payload =
                Map.of("type", "Row", "fields", List.of("points"), "values", List.of(42));
        assertThatThrownBy(() -> fromJson(rowType, payload))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing declared field: score");
        assertThatThrownBy(() -> fromJson(Types.LIST(rowType), List.of(payload)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing declared field: score");
    }

    @Test
    void preservesExplicitNullNamedRowFields() throws Exception {
        TypeInformation<Row> rowType = Types.ROW_NAMED(new String[] {"score"}, Types.INT);
        Map<String, Object> payload =
                Map.of(
                        "type", "Row",
                        "fields", List.of("score"),
                        "values", Arrays.asList((Object) null));
        assertThat(fromJson(rowType, payload)).isEqualTo(Row.of((Object) null));
        assertThat(fromJson(Types.LIST(rowType), List.of(payload)))
                .isEqualTo(List.of(Row.of((Object) null)));
    }

    @Test
    void preservesMissingDictionaryFieldsAsNull() throws Exception {
        TypeInformation<Row> rowType = Types.ROW_NAMED(new String[] {"score"}, Types.INT);
        assertThat(fromJson(rowType, Map.of("points", 42))).isEqualTo(Row.of((Object) null));
    }

    @Test
    void wrapsNullScalarButPreservesNestedNullRow() throws Exception {
        assertThat(fromJson(Types.ROW(Types.INT), null)).isEqualTo(Row.of((Object) null));
        assertThat(
                        fromJson(
                                Types.ROW(Types.ROW(Types.INT), Types.STRING),
                                Arrays.asList(null, "ok")))
                .isEqualTo(Row.of(null, "ok"));
        assertThat(fromJson(Types.INT, null)).isNull();
    }

    @Test
    void restoresUtf8BytesAndAcceptsNativeJavaBytes() throws Exception {
        byte[] expected = "hello 世界".getBytes(StandardCharsets.UTF_8);
        assertThat((byte[]) fromJson(Types.PRIMITIVE_ARRAY(Types.BYTE), "hello 世界"))
                .containsExactly(expected);
        assertThat(
                        (byte[])
                                new PythonOutputConverter(Types.PRIMITIVE_ARRAY(Types.BYTE))
                                        .convert(expected))
                .containsExactly(expected);
    }

    @Test
    void repeatedConversionsDoNotMutateEarlierResults() {
        PythonOutputConverter converter =
                new PythonOutputConverter(Types.ROW(Types.ROW(Types.INT)));
        Row first = (Row) converter.convert(List.of(List.of(1)));
        Row second = (Row) converter.convert(List.of(List.of(2)));
        assertThat(first).isEqualTo(Row.of(Row.of(1)));
        assertThat(second).isEqualTo(Row.of(Row.of(2)));
    }

    @Test
    void rejectsOutOfRangeIntegersWithoutTruncation() {
        Map<TypeInformation<?>, Integer> widths =
                Map.of(Types.BYTE, 8, Types.SHORT, 16, Types.INT, 32, Types.LONG, 64);
        widths.forEach(
                (type, bits) -> {
                    PythonOutputConverter converter = new PythonOutputConverter(type);
                    BigInteger limit = BigInteger.ONE.shiftLeft(bits - 1);
                    assertThat(converter.convert(limit.subtract(BigInteger.ONE)).toString())
                            .isEqualTo(limit.subtract(BigInteger.ONE).toString());
                    assertThat(converter.convert(limit.negate()).toString())
                            .isEqualTo(limit.negate().toString());
                    assertThatThrownBy(() -> converter.convert(limit))
                            .isInstanceOf(IllegalArgumentException.class);
                    assertThatThrownBy(
                                    () ->
                                            converter.convert(
                                                    limit.negate().subtract(BigInteger.ONE)))
                            .isInstanceOf(IllegalArgumentException.class);
                });
    }

    @Test
    void rejectsWrongValuesAndArity() {
        assertThatThrownBy(() -> new PythonOutputConverter(Types.INT).convert(1.5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PythonOutputConverter(Types.INT).convert("42"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PythonOutputConverter(Types.STRING).convert(42))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new PythonOutputConverter(Types.ROW(Types.INT))
                                        .convert(List.of(1, 2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("field count");
    }

    @ParameterizedTest
    @ValueSource(ints = {-129, 128, 255, 256})
    void rejectsOutOfRangeBytesInValuesAndMapKeys(int value) {
        assertThatThrownBy(() -> new PythonOutputConverter(Types.BYTE).convert(value))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fromJson(Types.BYTE, value))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                fromJson(
                                        Types.MAP(Types.BYTE, Types.STRING),
                                        Map.of(Integer.toString(value), "value")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {-128, 0, 127})
    void preservesSignedBytesInValuesAndMapKeys(int value) throws Exception {
        assertThat(fromJson(Types.BYTE, value)).isEqualTo((byte) value);
        assertThat(
                        fromJson(
                                Types.MAP(Types.BYTE, Types.STRING),
                                Map.of(Integer.toString(value), "value")))
                .isEqualTo(Map.of((byte) value, "value"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1 2", "1 true", "1 {}"})
    void rejectsTrailingTokensInMapKeys(String key) {
        assertThatThrownBy(() -> fromJson(Types.MAP(Types.INT, Types.STRING), Map.of(key, "value")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot convert JSON map key");
    }

    @Test
    void acceptsWhitespaceAroundMapKeys() throws Exception {
        assertThat(fromJson(Types.MAP(Types.INT, Types.STRING), Map.of(" 1 ", "value")))
                .isEqualTo(Map.of(1, "value"));
    }

    private static Object fromJson(TypeInformation<?> type, Object payload) throws Exception {
        String json = new ObjectMapper().writeValueAsString(new OutputEvent(payload));
        OutputEvent event = OutputEvent.fromEvent(Event.fromJson(json));
        return new PythonOutputConverter(type).convert(event.getOutput());
    }
}
