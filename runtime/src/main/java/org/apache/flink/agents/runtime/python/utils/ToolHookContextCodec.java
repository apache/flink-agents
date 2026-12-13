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

package org.apache.flink.agents.runtime.python.utils;

import org.apache.flink.agents.api.hooks.ToolCallRequest;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.plan.resource.python.PythonToolResultConverter;
import org.apache.flink.agents.plan.tools.HookedTool;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** Wire representation shared by both directions of a tool hook call. */
final class ToolHookContextCodec {
    private ToolHookContextCodec() {}

    static Map<String, Object> arguments(ToolCallRequest req) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (String k : req.getParameters().getParameterNames()) {
            params.put(k, req.getParameters().getParameter(k));
        }
        return params;
    }

    static Map<String, Object> encode(ToolHookContext ctx, Map<String, Object> parameters) {
        Map<String, Object> data = new HashMap<>();
        data.put("name", ctx.getRequest().getToolName());
        data.put("kwargs", parameters);
        if (ctx.getResult() != null) {
            data.put("result", encodeResult(ctx.getResult()));
        }
        if (ctx instanceof HookedTool.Context) {
            String rejection = ((HookedTool.Context) ctx).getRejection();
            if (rejection != null) {
                data.put("rejection", rejection);
            }
        }
        return data;
    }

    private static Map<String, Object> encodeResult(ToolResponse result) {
        Map<String, Object> fields = JavaResourceAdapter.encodeToolResponse(result);
        fields.put(PythonToolResultConverter.RESULT_MARKER, "response");
        return fields;
    }

    static ToolHookContext decode(Map<String, Object> data) {
        ToolCallRequest request =
                ToolCallRequest.of(
                        (String) data.get("name"),
                        new ToolParameters((Map<String, Object>) data.get("kwargs")));
        if (data.containsKey("result")) {
            return new HookedTool.Context(
                    request, PythonToolResultConverter.fromBridgeResult(data.get("result")), null);
        }
        return new HookedTool.Context(request, null, (String) data.get("rejection"));
    }
}
