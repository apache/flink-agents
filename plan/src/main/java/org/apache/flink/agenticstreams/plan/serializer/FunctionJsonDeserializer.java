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

package org.apache.flink.agenticstreams.plan.serializer;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.agenticstreams.api.function.JavaFunctionUtils;
import org.apache.flink.agenticstreams.plan.Function;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.PythonFunction;

import java.io.IOException;

/** Reads the function descriptor used by both Java and Python plan resources. */
public final class FunctionJsonDeserializer extends JsonDeserializer<Function> {
    @Override
    public Function deserialize(JsonParser parser, DeserializationContext context)
            throws IOException {
        return read(parser.getCodec().readTree(parser));
    }

    public static Function read(JsonNode node) throws IOException {
        String type = node.path("func_type").asText();
        String name = node.required("qualname").asText();
        if (PythonFunction.class.getSimpleName().equals(type)) {
            return new PythonFunction(node.required("module").asText(), name);
        }
        if (JavaFunction.class.getSimpleName().equals(type)) {
            JsonNode parameters = node.required("parameter_types");
            Class<?>[] types = new Class<?>[parameters.size()];
            try {
                for (int i = 0; i < types.length; i++) {
                    types[i] = JavaFunctionUtils.resolveParameterType(parameters.get(i).asText());
                }
                return new JavaFunction(name, node.required("method_name").asText(), types);
            } catch (Exception e) {
                throw new IOException("Cannot restore Java function " + name, e);
            }
        }
        throw new IOException("Unsupported function type: " + type);
    }
}
