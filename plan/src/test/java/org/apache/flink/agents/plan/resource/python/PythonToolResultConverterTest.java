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

package org.apache.flink.agents.plan.resource.python;

import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PythonToolResultConverterTest {

    @Test
    void keepsMediaBlocksFromPythonToolResponse() {
        // Shaped like python_java_utils._encode_python_tool_result for a ToolResponse with a
        // text block and an image block.
        Map<String, Object> image = new HashMap<>();
        image.put("media_type", "image/png; name=chart");
        image.put("source", Map.of("type", "base64", "data", "iVBORw0KGgo="));
        image.put("name", null);
        image.put("size_bytes", null);
        image.put("sha256", null);
        image.put("type", "image");
        Map<String, Object> bridgeResult = new HashMap<>();
        bridgeResult.put("__flink_agents_tool_result__", "response");
        bridgeResult.put("success", true);
        bridgeResult.put("error", null);
        bridgeResult.put("execution_time_ms", 0);
        bridgeResult.put("tool_name", "lookup");
        bridgeResult.put("blocks", List.of(Map.of("type", "text", "text", "see"), image));
        bridgeResult.put("metadata", Map.of());

        ToolResponse response = PythonToolResultConverter.fromBridgeResult(bridgeResult);

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getToolName()).isEqualTo("lookup");
        assertThat(response.getBlocks())
                .containsExactly(
                        new TextBlock("see"),
                        ImageBlock.fromBase64("image/png; name=chart", "iVBORw0KGgo="));
    }
}
