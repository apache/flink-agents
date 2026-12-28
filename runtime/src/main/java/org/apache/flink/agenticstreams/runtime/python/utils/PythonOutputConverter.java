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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.runtime.OutputTypeUtils;
import org.apache.flink.api.common.typeinfo.BasicArrayTypeInfo;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.tuple.Tuple;
import org.apache.flink.api.java.typeutils.ListTypeInfo;
import org.apache.flink.api.java.typeutils.MapTypeInfo;
import org.apache.flink.api.java.typeutils.ObjectArrayTypeInfo;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.api.java.typeutils.TupleTypeInfo;
import org.apache.flink.table.types.DataTypeQueryable;
import org.apache.flink.table.types.utils.TypeConversions;
import org.apache.flink.types.Row;

import java.io.IOException;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Converts the already-decoded Python Event payload directly into the declared Java type. */
public final class PythonOutputConverter {
    private static final ObjectMapper MAPPER =
            new ObjectMapper()
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);

    private final Function<Object, Object> converter;
    private final boolean singleColumnRow;

    public PythonOutputConverter(TypeInformation<?> outputType) {
        TypeInformation<?> type = unwrap(outputType);
        singleColumnRow = type instanceof RowTypeInfo && type.getArity() == 1;
        converter = converterFor(type);
    }

    public Object convert(Object value) {
        // A null scalar supplies the sole column of a table; nested null Rows stay null.
        return value == null && singleColumnRow ? Row.of((Object) null) : converter.apply(value);
    }

    private static TypeInformation<?> unwrap(TypeInformation<?> type) {
        return type instanceof DataTypeQueryable
                ? TypeConversions.fromDataTypeToLegacyInfo(((DataTypeQueryable) type).getDataType())
                : type;
    }

    private static Function<Object, Object> converterFor(TypeInformation<?> declared) {
        TypeInformation<?> type = unwrap(declared);
        Function<Object, Object> conversion;
        if (type instanceof RowTypeInfo) {
            RowTypeInfo rowType = (RowTypeInfo) type;
            List<Function<Object, Object>> fields = fieldConverters(rowType.getFieldTypes());
            conversion =
                    value -> {
                        Row source = rowSource(value, rowType);
                        Row result = new Row(source.getKind(), fields.size());
                        for (int i = 0; i < fields.size(); i++) {
                            result.setField(i, fields.get(i).apply(source.getField(i)));
                        }
                        return result;
                    };
        } else if (type instanceof TupleTypeInfo) {
            List<Function<Object, Object>> fields =
                    fieldConverters(((TupleTypeInfo<?>) type).getFieldTypes());
            conversion =
                    value -> {
                        List<?> source = sequence(value);
                        requireArity(source.size(), fields.size());
                        Tuple result = Tuple.newInstance(fields.size());
                        for (int i = 0; i < fields.size(); i++) {
                            result.setField(fields.get(i).apply(source.get(i)), i);
                        }
                        return result;
                    };
        } else if (type instanceof ListTypeInfo) {
            Function<Object, Object> element =
                    converterFor(((ListTypeInfo<?>) type).getElementTypeInfo());
            conversion =
                    value -> {
                        List<Object> result = new ArrayList<>();
                        for (Object item : sequence(value)) {
                            result.add(element.apply(item));
                        }
                        return result;
                    };
        } else if (type instanceof MapTypeInfo) {
            MapTypeInfo<?, ?> mapType = (MapTypeInfo<?, ?>) type;
            Function<Object, Object> key = converterFor(mapType.getKeyTypeInfo());
            Function<Object, Object> item = converterFor(mapType.getValueTypeInfo());
            conversion =
                    value -> {
                        if (!(value instanceof Map)) {
                            throw mismatch(value, type);
                        }
                        Map<Object, Object> result = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                            Object convertedKey =
                                    key.apply(mapKey(entry.getKey(), mapType.getKeyTypeInfo()));
                            result.put(convertedKey, item.apply(entry.getValue()));
                        }
                        return result;
                    };
        } else if (type instanceof BasicArrayTypeInfo) {
            conversion = arrayConverter(((BasicArrayTypeInfo<?, ?>) type).getComponentInfo());
        } else if (type instanceof ObjectArrayTypeInfo) {
            conversion = arrayConverter(((ObjectArrayTypeInfo<?, ?>) type).getComponentInfo());
        } else if (type.equals(Types.PRIMITIVE_ARRAY(Types.BYTE))) {
            conversion =
                    value -> {
                        if (value instanceof byte[]) {
                            return value;
                        }
                        // Event.model_dump_json uses Pydantic's default UTF-8 encoding for Python
                        // bytes.
                        if (value instanceof String) {
                            return ((String) value).getBytes(StandardCharsets.UTF_8);
                        }
                        throw mismatch(value, type);
                    };
        } else if (type.equals(Types.CHAR)) {
            conversion = PythonOutputConverter::character;
        } else if (type.equals(Types.BIG_DEC)) {
            conversion = PythonOutputConverter::decimal;
        } else if (type.equals(Types.INSTANT)) {
            conversion = PythonOutputConverter::instant;
        } else if (type instanceof BasicTypeInfo) {
            conversion =
                    value -> {
                        if (!Number.class.isAssignableFrom(type.getTypeClass())) {
                            if (!type.getTypeClass().isInstance(value)) {
                                throw mismatch(value, type);
                            }
                            return value;
                        }
                        if (!(value instanceof Number)) {
                            throw mismatch(value, type);
                        }
                        if (type.equals(Types.FLOAT) || type.equals(Types.DOUBLE)) {
                            // Preserve Python's accepted integer-to-floating-point conversion.
                            if (type.equals(Types.FLOAT)) {
                                return ((Number) value).floatValue();
                            }
                            return ((Number) value).doubleValue();
                        }
                        if (type.equals(Types.BYTE)) {
                            // Jackson also accepts unsigned bytes (128..255); Flink BYTE is signed.
                            int number = MAPPER.convertValue(value, Integer.class);
                            if (number < Byte.MIN_VALUE || number > Byte.MAX_VALUE) {
                                throw mismatch(value, type);
                            }
                            return (byte) number;
                        }
                        // Jackson checks integer bounds, rejects fractions and preserves BIG_INT.
                        return MAPPER.convertValue(value, type.getTypeClass());
                    };
        } else {
            throw new IllegalArgumentException("Unsupported Python output type: " + type);
        }
        return value -> value == null ? null : conversion.apply(value);
    }

    private static Character character(Object value) {
        if (value instanceof String) {
            String text = (String) value;
            if (text.length() == 1 && !Character.isSurrogate(text.charAt(0))) {
                return text.charAt(0);
            }
        }
        throw mismatch(value, Types.CHAR);
    }

    private static BigDecimal decimal(Object value) {
        // Python Event JSON stores Decimal as text to retain precision and scale.
        if (value instanceof String || value instanceof Number) {
            try {
                return new BigDecimal(value.toString());
            } catch (NumberFormatException ignored) {
                // Report the type without including the supplied value.
            }
        }
        throw mismatch(value, Types.BIG_DEC);
    }

    private static Instant instant(Object value) {
        try {
            if (value instanceof String) {
                return Instant.parse((String) value);
            }
            // A Python Row encodes an Instant as [epoch seconds, nanoseconds].
            if (value instanceof List) {
                List<?> parts = (List<?>) value;
                if (parts.size() == 2
                        && parts.get(0) instanceof Number
                        && parts.get(1) instanceof Number) {
                    long seconds = MAPPER.convertValue(parts.get(0), Long.class);
                    int nanos = MAPPER.convertValue(parts.get(1), Integer.class);
                    // ofEpochSecond would silently normalize out-of-range nanos.
                    if (nanos >= 0 && nanos < 1_000_000_000) {
                        return Instant.ofEpochSecond(seconds, nanos);
                    }
                }
            }
        } catch (DateTimeException | IllegalArgumentException ignored) {
            // Report the type without including the supplied value.
        }
        throw mismatch(value, Types.INSTANT);
    }

    private static List<Function<Object, Object>> fieldConverters(TypeInformation<?>[] types) {
        List<Function<Object, Object>> result = new ArrayList<>();
        for (TypeInformation<?> type : types) {
            result.add(converterFor(type));
        }
        return result;
    }

    private static Function<Object, Object> arrayConverter(TypeInformation<?> component) {
        Function<Object, Object> element = converterFor(component);
        return value -> {
            List<?> source = sequence(value);
            Object result = Array.newInstance(component.getTypeClass(), source.size());
            for (int i = 0; i < source.size(); i++) {
                Array.set(result, i, element.apply(source.get(i)));
            }
            return result;
        };
    }

    private static Row rowSource(Object value, RowTypeInfo type) {
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            // Event's JSON encoding for a Python Row, including optional field names.
            if ("Row".equals(map.get("type")) && map.containsKey("values")) {
                List<?> values = sequence(map.get("values"));
                if (map.get("fields") instanceof List && !((List<?>) map.get("fields")).isEmpty()) {
                    List<?> names = (List<?>) map.get("fields");
                    requireArity(values.size(), names.size());
                    Map<Object, Object> named = new LinkedHashMap<>();
                    for (int i = 0; i < names.size(); i++) {
                        named.put(names.get(i), values.get(i));
                    }
                    for (String field : type.getFieldNames()) {
                        if (!named.containsKey(field)) {
                            throw new IllegalArgumentException(
                                    "Named Python Row is missing declared field: " + field);
                        }
                    }
                    return OutputTypeUtils.adaptToRow(named, type);
                }
                value = values;
            }
        }
        if (value instanceof List || value instanceof Object[]) {
            List<?> values = sequence(value);
            requireArity(values.size(), type.getArity());
            return Row.of(values.toArray());
        }
        return OutputTypeUtils.adaptToRow(value, type);
    }

    private static Object mapKey(Object value, TypeInformation<?> type) {
        if (!(value instanceof String)
                || type.equals(Types.STRING)
                || type.equals(Types.CHAR)
                || type.equals(Types.BIG_DEC)
                || type.equals(Types.INSTANT)) {
            return value;
        }
        // JSON object keys are strings even when the Python dictionary uses numeric keys.
        try {
            // Preserve the value until the signed-byte range check in converterFor.
            Class<?> keyClass = type.equals(Types.BYTE) ? Integer.class : type.getTypeClass();
            return MAPPER.readValue((String) value, keyClass);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot convert JSON map key to " + type, e);
        }
    }

    private static List<?> sequence(Object value) {
        if (value instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) value;
            if ("Row".equals(map.get("type")) && map.containsKey("values")) {
                return sequence(map.get("values"));
            }
        }
        if (value instanceof List) {
            return (List<?>) value;
        }
        if (value instanceof Object[]) {
            return Arrays.asList((Object[]) value);
        }
        if (value instanceof Tuple) {
            Tuple tuple = (Tuple) value;
            List<Object> fields = new ArrayList<>();
            for (int i = 0; i < tuple.getArity(); i++) {
                fields.add(tuple.getField(i));
            }
            return fields;
        }
        if (value instanceof Row) {
            Row row = (Row) value;
            List<Object> fields = new ArrayList<>();
            for (int i = 0; i < row.getArity(); i++) {
                fields.add(row.getField(i));
            }
            return fields;
        }
        throw new IllegalArgumentException(
                "Expected a sequence for Python output, got "
                        + (value == null ? "null" : value.getClass()));
    }

    private static void requireArity(int actual, int expected) {
        if (actual != expected) {
            throw new IllegalArgumentException(
                    "Agent output field count "
                            + actual
                            + " does not match declared arity "
                            + expected);
        }
    }

    private static IllegalArgumentException mismatch(Object value, TypeInformation<?> type) {
        return new IllegalArgumentException(
                "Agent output " + value.getClass() + " does not match " + type);
    }
}
