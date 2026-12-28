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

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import org.apache.flink.agenticstreams.api.utils.JacksonMapperFactory;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.types.Row;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** JSON objects for the flat, basic fields of a structured chat output. */
final class RowJsonCodec {
    private static final ObjectMapper MAPPER =
            JacksonMapperFactory.builder()
                    .defaultLeniency(false)
                    .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .build();

    private final Map<String, Class<?>> fields = new LinkedHashMap<>();

    RowJsonCodec(RowTypeInfo schema) {
        String[] names = schema.getFieldNames();
        for (int i = 0; i < names.length; i++) {
            fields.put(names[i], schema.getTypeAt(i).getTypeClass());
        }
    }

    Row deserialize(String json) throws JsonProcessingException {
        Map<String, Object> values = new HashMap<>();
        try (JsonParser parser = MAPPER.createParser(json)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw mismatch("Expected a JSON object for the row output schema.");
            }
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                Class<?> type = fields.get(name);
                parser.nextToken();
                if (type == null) {
                    parser.skipChildren();
                } else {
                    values.put(name, readField(parser, name, type));
                }
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) {
                throw mismatch("Expected exactly one JSON object for the row output schema.");
            }
        } catch (JsonProcessingException e) {
            throw e;
        } catch (IOException e) {
            throw JsonMappingException.fromUnexpectedIOE(e);
        }
        Row row = Row.withNames();
        for (String name : fields.keySet()) {
            if (!values.containsKey(name)) {
                throw mismatch(
                        String.format(
                                "Model output is missing field '%s' required by the output schema.",
                                name));
            }
            row.setField(name, values.get(name));
        }
        return row;
    }

    private static Object readField(JsonParser parser, String name, Class<?> type)
            throws IOException {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (type == Instant.class) {
            // Jackson also accepts numeric timestamps, even inside JSON strings.
            if (token != JsonToken.VALUE_STRING) {
                throw invalidField(name, type);
            }
            try {
                return Instant.parse(parser.getText());
            } catch (DateTimeParseException e) {
                MismatchedInputException failure = invalidField(name, type);
                failure.initCause(e);
                throw failure;
            }
        }
        // Direct numeric parsing preserves decimal precision and signed zero.
        if (Number.class.isAssignableFrom(type)) {
            if (!token.isNumeric()) {
                throw invalidField(name, type);
            }
            // Jackson also accepts unsigned bytes, which would wrap values above 127.
            if (type == Byte.class
                    && token == JsonToken.VALUE_NUMBER_INT
                    && parser.getIntValue() > Byte.MAX_VALUE) {
                throw invalidField(name, type);
            }
        } else if ((type == Boolean.class && !token.isBoolean())
                || (type == String.class && token != JsonToken.VALUE_STRING)
                || (type == Character.class
                        && (token != JsonToken.VALUE_STRING || parser.getTextLength() != 1))
                || type == Void.class) {
            throw invalidField(name, type);
        }
        Object value = parser.readValueAs(type);
        if (value == null || !isFinite(value)) {
            throw invalidField(name, type);
        }
        return value;
    }

    private static boolean isFinite(Object value) {
        return (!(value instanceof Float) || Float.isFinite((Float) value))
                && (!(value instanceof Double) || Double.isFinite((Double) value));
    }

    String serialize(Row row) throws JsonProcessingException {
        if (row.getArity() != fields.size()) {
            throw new IllegalArgumentException("Row arity does not match the output schema.");
        }
        Map<String, Object> values = new LinkedHashMap<>();
        Set<String> names = row.getFieldNames(true);
        int index = 0;
        for (Map.Entry<String, Class<?>> field : fields.entrySet()) {
            String name = field.getKey();
            if (names != null && !names.contains(name)) {
                throw new IllegalArgumentException("Missing row field '" + name + "'.");
            }
            Object value = names == null ? row.getField(index) : row.getField(name);
            if (value != null && (!field.getValue().isInstance(value) || !isFinite(value))) {
                throw new IllegalArgumentException("Invalid value for row field '" + name + "'.");
            }
            values.put(name, value);
            index++;
        }
        return MAPPER.writeValueAsString(values);
    }

    private static MismatchedInputException invalidField(String name, Class<?> type) {
        return mismatch("Invalid value for field '" + name + "' of type " + type.getSimpleName());
    }

    private static MismatchedInputException mismatch(String message) {
        return MismatchedInputException.from((JsonParser) null, Row.class, message);
    }
}
