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

package org.apache.flink.agenticstreams.api.chat.messages;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import org.apache.flink.agenticstreams.api.annotation.Internal;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Field-local wire validation; does not change unrelated ObjectMapper coercion rules. */
@Internal
final class MediaFieldDeserializers {
    private MediaFieldDeserializers() {}

    /** Rejects scalar coercion while allowing null for optional metadata. */
    public static final class StringValue extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(String.class, "Expected a JSON string.");
            }
            return parser.getText();
        }
    }

    /**
     * A block's metadata, used by every block type: a JSON object, or an empty map when the field
     * is absent. An explicit null reaches the block's constructor, which rejects it, as Python
     * does.
     */
    public static final class BlockMetadata extends JsonDeserializer<Map<String, Object>> {
        @Override
        public Map<String, Object> deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            if (!parser.hasToken(JsonToken.START_OBJECT)) {
                return context.reportInputMismatch(Map.class, "metadata must be a JSON object.");
            }
            return context.readValue(
                    parser,
                    context.getTypeFactory()
                            .constructMapType(LinkedHashMap.class, String.class, Object.class));
        }

        @Override
        public Map<String, Object> getAbsentValue(DeserializationContext context) {
            return Map.of();
        }
    }

    /** A non-negative signed 64-bit JSON integer; booleans, strings and floats are rejected. */
    public static final class SizeBytes extends JsonDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(
                        Long.class, "size_bytes must be a JSON integer.");
            }
            long value = parser.getLongValue();
            if (value < 0) {
                return context.reportInputMismatch(Long.class, "size_bytes must not be negative.");
            }
            return value;
        }
    }
}
