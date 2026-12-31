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

package org.apache.flink.agenticstreams.api.yaml.spec;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A single YAML selector for a hook binding. */
@Internal
public final class HookTargetSpec {
    private static final String FIELD_SERVER = "server";
    private static final String FIELD_PATTERN = "pattern";

    private final HookTarget target;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public HookTargetSpec(JsonNode node) {
        if (!node.isObject() || node.size() != 1) {
            throw new IllegalArgumentException("Expected exactly one hook target selector");
        }
        Map.Entry<String, JsonNode> selector = node.fields().next();
        JsonNode value = selector.getValue();
        switch (selector.getKey()) {
            case "tools":
                target = parseTools(value);
                break;
            case "tools_matching":
                target = HookTarget.toolsMatching(value.textValue());
                break;
            case "mcp_tools":
                target = parseMcpTools(value);
                break;
            default:
                throw new IllegalArgumentException("Expected tools, tools_matching or mcp_tools");
        }
    }

    private static HookTarget parseTools(JsonNode tools) {
        if ("*".equals(tools.textValue())) {
            return HookTarget.allTools();
        }
        if (!tools.isArray()) {
            throw new IllegalArgumentException("Expected tools to be '*' or a list of names");
        }
        List<String> names = new ArrayList<>();
        tools.forEach(name -> names.add(name.textValue()));
        return HookTarget.tools(names);
    }

    private static HookTarget parseMcpTools(JsonNode mcp) {
        JsonNode server = mcp.get(FIELD_SERVER);
        JsonNode pattern = mcp.get(FIELD_PATTERN);
        if (server == null || !server.isTextual() || (pattern != null && !pattern.isTextual())) {
            throw new IllegalArgumentException(
                    "Expected mcp_tools to specify server and an optional string pattern");
        }
        mcp.fieldNames()
                .forEachRemaining(
                        field -> {
                            if (!FIELD_SERVER.equals(field) && !FIELD_PATTERN.equals(field)) {
                                throw new IllegalArgumentException(
                                        "Unknown mcp_tools field: " + field);
                            }
                        });
        return pattern == null
                ? HookTarget.mcpTools(server.textValue())
                : HookTarget.mcpTools(server.textValue(), pattern.textValue());
    }

    public HookTarget toHookTarget() {
        return target;
    }
}
