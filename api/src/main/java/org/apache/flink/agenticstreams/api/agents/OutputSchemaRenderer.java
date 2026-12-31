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

package org.apache.flink.agenticstreams.api.agents;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.typeutils.RowTypeInfo;

import javax.annotation.Nullable;

/** Renders the schema carried by a chat request for use in model instructions. */
@Internal
public final class OutputSchemaRenderer {
    private OutputSchemaRenderer() {}

    /** Writes lowercase hex digits in escapes, as Python's {@code json.dumps} does. */
    private static final ObjectMapper MAPPER =
            new ObjectMapper(
                    JsonFactory.builder().disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE).build());

    /** Render the schema, retaining the row description for types without a JSON mapping. */
    public static String render(Object outputSchema) {
        if (outputSchema instanceof OutputSchema) {
            RowTypeInfo row = ((OutputSchema) outputSchema).getSchema();
            String json = renderRowTypeJsonSchema(row);
            return json != null ? json : row.toString();
        }
        if (!(outputSchema instanceof Class)) {
            throw new IllegalArgumentException("Unsupported output schema " + outputSchema + ".");
        }
        Class<?> schemaClass = (Class<?>) outputSchema;
        try {
            return MAPPER.generateJsonSchema(schemaClass).getSchemaNode().toString();
        } catch (JsonMappingException | IllegalArgumentException e) {
            // Both are reachable: a class whose getters disagree on a property name fails
            // the mapping, and one that would not serialize as a JSON object at all is
            // refused by the generator with an IllegalArgumentException naming no remedy.
            throw new IllegalArgumentException(
                    String.format(
                            "Output schema %s cannot be rendered as a JSON Schema, so it"
                                    + " cannot constrain the response. Use a schema whose"
                                    + " fields are all JSON-Schema-renderable, or pass no"
                                    + " output schema. Rendering it reported: %s",
                            schemaClass.getName(), e.getMessage()),
                    e);
        } catch (StackOverflowError e) {
            // The generator carries no cycle guard, so a class that reaches itself
            // through its own members recurses until the stack is gone. A separate clause
            // rather than another type on the union above because the error carries no
            // message to quote, so this case has to name the cause itself.
            throw new IllegalArgumentException(
                    String.format(
                            "Output schema %s is self-referential, so rendering it as a"
                                    + " JSON Schema does not terminate and it cannot"
                                    + " constrain the response. Use a schema that does not"
                                    + " refer back to itself, or pass no output schema.",
                            schemaClass.getName()),
                    e);
        }
    }

    /**
     * Returns the JSON Schema of {@code rowType}: every field required, with no additional
     * properties.
     *
     * @return the schema as compact JSON, or {@code null} when a field has no supported mapping in
     *     this renderer, such as a char, date or instant field, which the caller then describes
     *     another way.
     */
    @Nullable
    private static String renderRowTypeJsonSchema(RowTypeInfo rowType) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = MAPPER.createArrayNode();
        String[] names = rowType.getFieldNames();
        for (int i = 0; i < names.length; i++) {
            String jsonType = jsonType(rowType.getTypeAt(i));
            if (jsonType == null) {
                return null;
            }
            properties.putObject(names[i]).put("type", jsonType);
            required.add(names[i]);
        }
        schema.set("required", required);
        schema.put("additionalProperties", false);
        try {
            return MAPPER.writeValueAsString(schema);
        } catch (JsonProcessingException e) {
            throw new RuntimeException(e);
        }
    }

    @Nullable
    private static String jsonType(TypeInformation<?> type) {
        if (BasicTypeInfo.STRING_TYPE_INFO.equals(type)) {
            return "string";
        } else if (BasicTypeInfo.BOOLEAN_TYPE_INFO.equals(type)) {
            return "boolean";
        } else if (BasicTypeInfo.BYTE_TYPE_INFO.equals(type)
                || BasicTypeInfo.SHORT_TYPE_INFO.equals(type)
                || BasicTypeInfo.INT_TYPE_INFO.equals(type)
                || BasicTypeInfo.LONG_TYPE_INFO.equals(type)
                || BasicTypeInfo.BIG_INT_TYPE_INFO.equals(type)) {
            return "integer";
        } else if (BasicTypeInfo.FLOAT_TYPE_INFO.equals(type)
                || BasicTypeInfo.DOUBLE_TYPE_INFO.equals(type)
                || BasicTypeInfo.BIG_DEC_TYPE_INFO.equals(type)) {
            return "number";
        }
        return null;
    }
}
