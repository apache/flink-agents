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

package org.apache.flink.agents.plan.tools.serializer;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameterInjection;
import org.apache.flink.agents.plan.Function;
import org.apache.flink.agents.plan.serializer.FunctionJsonDeserializer;
import org.apache.flink.agents.plan.tools.FunctionTool;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Custom deserializer for {@link FunctionTool} that handles the deserialization of the metadata and
 * function.
 */
public class FunctionToolJsonDeserializer extends StdDeserializer<FunctionTool> {

    public FunctionToolJsonDeserializer() {
        super(FunctionTool.class);
    }

    @Override
    public FunctionTool deserialize(
            JsonParser jsonParser, DeserializationContext deserializationContext)
            throws IOException {
        JsonNode node = jsonParser.getCodec().readTree(jsonParser);
        ToolMetadata metadata =
                new ObjectMapper().treeToValue(node.get("metadata"), ToolMetadata.class);

        Function func = FunctionJsonDeserializer.read(node.get("function"));

        Map<String, ToolParameterInjection> injectedArgs = new LinkedHashMap<>();
        JsonNode injectedArgsNode = node.get("injected_args");
        if (injectedArgsNode != null && injectedArgsNode.isObject()) {
            ObjectMapper mapper = new ObjectMapper();
            injectedArgsNode
                    .fields()
                    .forEachRemaining(
                            entry -> {
                                try {
                                    injectedArgs.put(
                                            entry.getKey(),
                                            mapper.treeToValue(
                                                            entry.getValue(),
                                                            ToolParameterInjection.class)
                                                    .withDefaultKey(entry.getKey()));
                                } catch (IOException e) {
                                    throw new RuntimeException(e);
                                }
                            });
        } else if (injectedArgsNode != null && !injectedArgsNode.isNull()) {
            throw new IOException("'injected_args' must be an object.");
        }

        return new FunctionTool(metadata, func, injectedArgs);
    }
}
