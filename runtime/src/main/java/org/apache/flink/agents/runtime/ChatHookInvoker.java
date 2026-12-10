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
import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.function.JavaFunction;
import org.apache.flink.agents.api.function.PythonFunction;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.resource.python.PythonResourceAdapter;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.UnaryOperator;

/** Resolves chat hook functions and transports typed call contexts. */
public final class ChatHookInvoker {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ChatHookInvoker() {}

    public static UnaryOperator<ChatHookContext> resolve(
            Hook hook, ClassLoader loader, PythonResourceAdapter adapter, ResourceContext resources)
            throws Exception {
        if (hook.getFunc() instanceof JavaFunction) {
            JavaFunction fn = (JavaFunction) hook.getFunc();
            if (fn.getParameterTypes().size() != 1) {
                throw new IllegalArgumentException("Chat hook requires one context argument");
            }
            Method method =
                    Class.forName(fn.getQualName(), false, loader)
                            .getMethod(
                                    fn.getMethodName(),
                                    Class.forName(fn.getParameterTypes().get(0), false, loader));
            Hook.fromMethod(method);
            if (!method.getParameterTypes()[0].isAssignableFrom(ChatHookContext.class)) {
                throw new IllegalArgumentException("Incompatible chat hook: " + method);
            }
            return context -> {
                try {
                    return (ChatHookContext) method.invoke(null, context);
                } catch (InvocationTargetException error) {
                    Throwable cause = error.getCause();
                    if (cause instanceof Error) {
                        throw (Error) cause;
                    }
                    if (cause instanceof RuntimeException) {
                        throw (RuntimeException) cause;
                    }
                    throw new IllegalStateException(cause);
                } catch (IllegalAccessException error) {
                    throw new IllegalStateException(error);
                }
            };
        }
        PythonFunction fn = (PythonFunction) hook.getFunc();
        Objects.requireNonNull(adapter, "Python chat hooks require a Python runtime");
        return context -> {
            Map<String, Object> data =
                    adapter.invokePythonChatHook(
                            fn.getModule(), fn.getQualName(), encode(context), resources);
            if (data.containsKey("cancelled")) {
                throw new CancellationException((String) data.get("cancelled"));
            }
            ChatHookContext updated = decode(data, resources);
            return context.getResult() == null
                    ? updated
                    : new HookedChatModelSetup.Context(
                            context.getRequest(), updated.getResult(), null);
        };
    }

    public static Map<String, Object> encode(ChatHookContext context) {
        ChatCallRequest req = context.getRequest();
        Map<String, Object> data = new HashMap<>();
        data.put("name", req.getModelName());
        List<Map<String, Object>> messages = new ArrayList<>();
        for (ChatMessage message : req.getMessages()) {
            messages.add(message.toMap());
        }
        data.put("messages", messages);
        data.put("prompt_args", req.getPromptArgs());
        data.put("model_params", req.getModelParams());
        List<String> tools = null;
        if (req.getTools() != null) {
            tools = new ArrayList<>();
            for (Tool tool : req.getTools()) {
                tools.add(tool.getName());
            }
        }
        data.put("tools", tools);
        if (req.getOutputSchema() != null && !(req.getOutputSchema() instanceof OutputSchema)) {
            throw new IllegalArgumentException(
                    "Cross-language chat hooks require a RowTypeInfo output schema");
        }
        data.put(
                "output_schema",
                req.getOutputSchema() == null
                        ? null
                        : MAPPER.convertValue(req.getOutputSchema(), Map.class));
        data.put("result", context.getResult() == null ? null : context.getResult().toMap());
        data.put(
                "rejection",
                context instanceof HookedChatModelSetup.Context
                        ? ((HookedChatModelSetup.Context) context).getRejection()
                        : null);
        return data;
    }

    public static ChatHookContext decode(Map<String, Object> data, ResourceContext resources) {
        try {
            List<ChatMessage> messages = new ArrayList<>();
            for (Map<String, Object> message : (List<Map<String, Object>>) data.get("messages")) {
                messages.add(ChatMessage.fromMap(message));
            }
            List<Tool> tools = null;
            if (data.get("tools") != null) {
                tools = new ArrayList<>();
                for (String name : (List<String>) data.get("tools")) {
                    tools.add((Tool) resources.getResource(name, ResourceType.TOOL));
                }
            }
            ChatCallRequest request =
                    new ChatCallRequest(
                            (String) data.get("name"),
                            messages,
                            (Map<String, Object>) data.get("prompt_args"),
                            (Map<String, Object>) data.get("model_params"),
                            tools,
                            data.get("output_schema") == null
                                    ? null
                                    : MAPPER.convertValue(
                                            data.get("output_schema"), OutputSchema.class));
            return new HookedChatModelSetup.Context(
                    request,
                    data.get("result") == null
                            ? null
                            : ChatResult.fromMap((Map<String, Object>) data.get("result")),
                    (String) data.get("rejection"));
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("Cannot decode chat hook context", error);
        }
    }
}
