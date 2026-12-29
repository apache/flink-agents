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
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.node.NullNode;
import org.apache.flink.agenticstreams.api.utils.JacksonMapperFactory;
import org.apache.flink.agenticstreams.plan.Function;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.plan.actions.Action;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agenticstreams.plan.serializer.ActionJsonSerializer.CONFIG_TYPE;

/** Custom deserializer for {@link Action} that handles its function and raw trigger conditions. */
public class ActionJsonDeserializer extends StdDeserializer<Action> {

    private static final ObjectMapper MAPPER = JacksonMapperFactory.builder().build();

    public ActionJsonDeserializer() {
        super(Action.class);
    }

    @Override
    public Action deserialize(JsonParser jsonParser, DeserializationContext deserializationContext)
            throws IOException {
        JsonNode node = jsonParser.getCodec().readTree(jsonParser);
        String name = node.get("name").asText();

        // Deserialize the function based on its type
        JsonNode execNode = node.get("exec");
        String funcType = execNode.get("func_type").asText();
        Function func;
        if (JavaFunction.class.getSimpleName().equals(funcType)) {
            func = deserializeJavaFunction(execNode);
        } else if (PythonFunction.class.getSimpleName().equals(funcType)) {
            func = deserializePythonFunction(execNode);
        } else {
            throw new IOException("Unsupported function type: " + funcType);
        }

        JsonNode triggerConditionsNode = node.get("trigger_conditions");
        if (triggerConditionsNode == null
                || !triggerConditionsNode.isArray()
                || triggerConditionsNode.isEmpty()) {
            throw new IOException("Action field 'trigger_conditions' must be a non-empty array");
        }
        List<String> triggerConditions = new ArrayList<>();
        for (int index = 0; index < triggerConditionsNode.size(); index++) {
            JsonNode entryNode = triggerConditionsNode.get(index);
            if (!entryNode.isTextual() && !entryNode.isNull()) {
                throw new IOException(
                        "Invalid trigger condition #"
                                + (index + 1)
                                + " for action '"
                                + name
                                + "' from source "
                                + entryNode
                                + ": entry must be a string");
            }
            triggerConditions.add(entryNode.isNull() ? null : entryNode.textValue());
        }

        // Deserialize params
        Map<String, Object> config = null;
        JsonNode configNode = node.get("config");
        if (configNode != null && !(configNode instanceof NullNode)) {
            String configType = configNode.get(CONFIG_TYPE).asText();
            if (configType.equals("java")) {
                try {
                    config = deserializeJavaConfig(node);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            } else if (configType.equals("python")) {
                config = (Map<String, Object>) deserializePythonConfig(configNode);
            }
        }

        try {
            return new Action(name, func, triggerConditions, config);
        } catch (IllegalArgumentException e) {
            throw JsonMappingException.from(jsonParser, e.getMessage(), e);
        } catch (Exception e) {
            throw new IOException("Failed to create Action '" + name + "': " + e.getMessage(), e);
        }
    }

    private PythonFunction deserializePythonFunction(JsonNode execNode) {
        String module = execNode.get("module").asText();
        String qualName = execNode.get("qualname").asText();
        return new PythonFunction(module, qualName);
    }

    private JavaFunction deserializeJavaFunction(JsonNode execNode) throws IOException {
        String qualName = execNode.get("qualname").asText();
        String methodName = execNode.get("method_name").asText();
        Class<?>[] parameterTypes = new Class<?>[execNode.get("parameter_types").size()];
        for (int i = 0; i < parameterTypes.length; i++) {
            try {
                String parameterTypeName = execNode.get("parameter_types").get(i).asText();
                parameterTypes[i] =
                        Class.forName(
                                parameterTypeName,
                                true,
                                Thread.currentThread().getContextClassLoader());
            } catch (ClassNotFoundException e) {
                throw new IOException("Failed to deserialize parameter type", e);
            }
        }
        try {
            return new JavaFunction(qualName, methodName, parameterTypes);
        } catch (Exception e) {
            throw new RuntimeException(
                    String.format(
                            "Failed to create JavaFunction with qualName \"%s\" and method name \"%s\"",
                            qualName, methodName),
                    e);
        }
    }

    private Map<String, Object> deserializeJavaConfig(JsonNode node) throws Exception {

        JsonNode configNode = node.get("config");
        Map<String, Object> config = new HashMap<>();
        if (configNode != null && configNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> iterator = configNode.fields();
            while (iterator.hasNext()) {
                Map.Entry<String, JsonNode> entry = iterator.next();
                String key = entry.getKey();
                if (key.equals(CONFIG_TYPE)) {
                    config.put(key, entry.getValue().asText());
                    continue;
                }
                JsonNode clazzAndValue = entry.getValue();
                String clazz = clazzAndValue.get("@class").asText();
                JsonNode value = clazzAndValue.get("value");
                config.put(
                        key,
                        MAPPER.treeToValue(
                                value,
                                Class.forName(
                                        clazz,
                                        true,
                                        Thread.currentThread().getContextClassLoader())));
            }
        }
        return config;
    }

    static Object deserializePythonConfig(JsonNode node) {
        if (node.isObject()) {
            Map<String, Object> map = new HashMap<>();
            node.fields()
                    .forEachRemaining(
                            entry ->
                                    map.put(
                                            entry.getKey(),
                                            deserializePythonConfig(entry.getValue())));
            return map;
        } else if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            node.forEach(element -> list.add(deserializePythonConfig(element)));
            return list;
        } else if (node.isNull()) {
            return null;
        } else if (node.isBoolean()) {
            return node.booleanValue();
        } else if (node.isIntegralNumber()) {
            return node.canConvertToInt() ? (Object) node.intValue() : (Object) node.longValue();
        } else if (node.isFloatingPointNumber()) {
            return node.doubleValue();
        } else if (node.isTextual()) {
            return node.textValue();
        } else {
            throw new UnsupportedOperationException("Unsupported node type: " + node.getNodeType());
        }
    }
}
