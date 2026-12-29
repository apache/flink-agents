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

package org.apache.flink.agenticstreams.plan.tools.serializer;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameterInjection;
import org.apache.flink.agenticstreams.plan.Function;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.resource.python.PythonTool;
import org.apache.flink.agenticstreams.plan.serializer.FunctionJsonDeserializer;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;

import java.io.IOException;
import java.util.Map;

/** Reads function tools declared in Java and Python plans. */
public class FunctionToolJsonDeserializer extends StdDeserializer<FunctionTool> {

    public FunctionToolJsonDeserializer() {
        super(FunctionTool.class);
    }

    @Override
    public FunctionTool deserialize(JsonParser parser, DeserializationContext context)
            throws IOException {
        JsonNode node = parser.getCodec().readTree(parser);
        boolean pythonPlan = node.has("func");
        Function function =
                FunctionJsonDeserializer.read(node.required(pythonPlan ? "func" : "function"));
        Map<String, ToolParameterInjection> injectedArgs = Map.of();
        if (node.hasNonNull("injected_args")) {
            injectedArgs =
                    context.readTreeAsValue(
                            node.get("injected_args"),
                            context.getTypeFactory()
                                    .constructMapType(
                                            Map.class, String.class, ToolParameterInjection.class));
        }
        JsonNode metadata = node.get("metadata");
        if (pythonPlan && function instanceof JavaFunction) {
            // A Python plan knows the registration name but the JVM owns the method signature.
            String name =
                    metadata == null || metadata.isNull()
                            ? ((JavaFunction) function).getMethodName()
                            : metadata.required("name").textValue();
            return FunctionTool.forResource(name, function, injectedArgs);
        }
        return FunctionTool.fromSerialized(
                pythonPlan
                        ? PythonTool.readMetadata(metadata)
                        : context.readTreeAsValue(metadata, ToolMetadata.class),
                function,
                injectedArgs);
    }
}
