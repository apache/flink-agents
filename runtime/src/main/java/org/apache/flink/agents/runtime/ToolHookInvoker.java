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

package org.apache.flink.agents.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.function.JavaFunction;
import org.apache.flink.agents.api.function.PythonFunction;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.hooks.ToolCallRequest;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agents.plan.resource.python.PythonToolResultConverter;
import org.apache.flink.agents.plan.tools.HookedTool;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/** Resolve a named hook once in its owning scope. */
public final class ToolHookInvoker {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolHookInvoker() {}

    public static UnaryOperator<ToolHookContext> resolve(
            Hook hook, ClassLoader loader, PythonResourceAdapter adapter) throws Exception {
        if (hook.getFunc() instanceof JavaFunction) {
            JavaFunction fn = (JavaFunction) hook.getFunc();
            if (fn.getParameterTypes().size() != 1) {
                throw new IllegalArgumentException("Tool hook requires one context argument");
            }
            Method method =
                    Class.forName(fn.getQualName(), false, loader)
                            .getMethod(
                                    fn.getMethodName(),
                                    Class.forName(fn.getParameterTypes().get(0), false, loader));
            return javaHook(method);
        }
        PythonFunction fn = (PythonFunction) hook.getFunc();
        Objects.requireNonNull(adapter, "Python tool hook needs a Python runtime");
        return ctx -> {
            Map<String, Object> data = encode(ctx, arguments(ctx.getRequest()));
            ToolHookContext next =
                    decode(adapter.invokePythonToolHook(fn.getModule(), fn.getQualName(), data));
            if (ctx.getResult() != null) {
                // Python validates the post-hook's request identity before crossing the bridge.
                // Preserve the Java request identity when restoring its result.
                return ctx.withResult(next.getResult());
            }
            return next;
        };
    }

    private static UnaryOperator<ToolHookContext> javaHook(Method method) {
        Hook.fromMethod(method);
        if (!method.getParameterTypes()[0].isAssignableFrom(ToolHookContext.class)) {
            throw new IllegalArgumentException("Incompatible tool hook: " + method);
        }
        return ctx -> {
            try {
                return (ToolHookContext) method.invoke(null, ctx);
            } catch (InvocationTargetException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                throw new IllegalStateException(cause);
            } catch (IllegalAccessException ex) {
                throw new IllegalStateException(ex);
            }
        };
    }

    private static Map<String, Object> arguments(ToolCallRequest req) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (String k : req.getParameters().getParameterNames()) {
            params.put(k, req.getParameters().getParameter(k));
        }
        return params;
    }

    private static Map<String, Object> encode(ToolHookContext ctx, Map<String, Object> parameters) {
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
        Map<String, Object> fields = MAPPER.convertValue(result.withMetadata(Map.of()), Map.class);
        fields.put("metadata", result.getMetadata());
        fields.put(PythonToolResultConverter.RESULT_MARKER, "response");
        return fields;
    }

    private static ToolHookContext decode(Map<String, Object> data) {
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

    public static Map<String, Object> applyJava(Method method, Map<String, Object> data) {
        ToolHookContext ctx = decode(data);
        boolean post = data.containsKey("result");
        if (post) {
            ctx =
                    new HookedTool.Context(
                            HookedTool.postHookRequest(ctx.getRequest()), ctx.getResult(), null);
        }
        ToolHookContext next = javaHook(method).apply(ctx);
        HookedTool.validateOutput(ctx, next);
        return encode(
                next,
                post ? (Map<String, Object>) data.get("kwargs") : arguments(next.getRequest()));
    }
}
