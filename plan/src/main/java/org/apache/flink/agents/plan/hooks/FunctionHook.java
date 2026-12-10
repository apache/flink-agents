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

package org.apache.flink.agents.plan.hooks;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.HookContext;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.SerializableResource;
import org.apache.flink.agents.plan.Function;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agents.plan.serializer.FunctionJsonDeserializer;
import org.apache.flink.agents.plan.serializer.FunctionJsonSerializer;
import org.apache.flink.agents.plan.tools.HookedTool;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Objects;
import java.util.function.UnaryOperator;

/** Executable function resource for a named hook. */
public final class FunctionHook extends SerializableResource {
    @JsonSerialize(using = FunctionJsonSerializer.class)
    @JsonDeserialize(using = FunctionJsonDeserializer.class)
    private final Function function;

    private transient PythonResourceAdapter adapter;

    @JsonCreator
    public FunctionHook(@JsonProperty("function") Function function) {
        this.function = function;
        if (function instanceof JavaFunction) {
            try {
                validateSignature(((JavaFunction) function).getMethod());
            } catch (ReflectiveOperationException ex) {
                throw new IllegalArgumentException("Cannot resolve Java hook", ex);
            }
        }
    }

    private static void validateSignature(Method method) {
        if (!Modifier.isPublic(method.getModifiers())
                || !Modifier.isStatic(method.getModifiers())
                || method.getParameterCount() != 1
                || !HookContext.class.isAssignableFrom(method.getParameterTypes()[0])
                || method.getReturnType() != method.getParameterTypes()[0]) {
            throw new IllegalArgumentException(
                    "Hook must be public static and accept and return the same HookContext type: "
                            + method);
        }
        if (!method.canAccess(null)) {
            throw new IllegalArgumentException("Hook method is not accessible: " + method);
        }
    }

    public static FunctionHook fromMethod(Method method) {
        try {
            return new FunctionHook(
                    new JavaFunction(
                            method.getDeclaringClass(),
                            method.getName(),
                            method.getParameterTypes()));
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Cannot resolve hook " + method, ex);
        }
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.HOOK;
    }

    public Function getFunction() {
        return function;
    }

    public void setPythonResourceAdapter(PythonResourceAdapter adapter) {
        this.adapter = adapter;
    }

    public UnaryOperator<ToolHookContext> forTool() {
        validateBinding(ToolHookContext.class, "tool");
        return this::call;
    }

    public UnaryOperator<ChatHookContext> forChat(ResourceContext resources) {
        validateBinding(ChatHookContext.class, "chat");
        return ctx -> call(ctx, resources);
    }

    private void validateBinding(Class<? extends HookContext> context, String kind) {
        if (function instanceof PythonFunction) {
            if (adapter == null) {
                throw new IllegalStateException("Python " + kind + " hook needs a Python runtime");
            }
            return;
        }
        JavaFunction fn = (JavaFunction) function;
        if (!fn.getParameterTypes()[0].isAssignableFrom(context)) {
            throw new IllegalArgumentException(
                    "Incompatible "
                            + kind
                            + " hook: "
                            + fn.getQualName()
                            + "."
                            + fn.getMethodName());
        }
    }

    private ToolHookContext call(ToolHookContext ctx) {
        ToolHookContext next;
        if (function instanceof PythonFunction) {
            PythonFunction fn = (PythonFunction) function;
            next = adapter.invokePythonToolHook(fn.getModule(), fn.getQualName(), ctx);
        } else {
            next = (ToolHookContext) invokeJava(ctx);
        }
        if (next == null
                || next.getRequest() == null
                || next.getRequest().getParameters() == null
                || !Objects.equals(ctx.getRequest().getToolName(), next.getRequest().getToolName())
                || (next instanceof HookedTool.Context
                        && ((HookedTool.Context) next).getRejection() != null
                        && next.getResult() != null)
                || (ctx.getResult() != null
                        && (next.getRequest() != ctx.getRequest() || next.getResult() == null))) {
            throw new IllegalArgumentException("Invalid hook result");
        }
        return next;
    }

    private ChatHookContext call(ChatHookContext ctx, ResourceContext resources) {
        ChatHookContext next;
        if (function instanceof PythonFunction) {
            PythonFunction fn = (PythonFunction) function;
            next = adapter.invokePythonChatHook(fn.getModule(), fn.getQualName(), ctx, resources);
        } else {
            next = (ChatHookContext) invokeJava(ctx);
        }
        if (next == null
                || next.getRequest() == null
                || next.getRequest().getArguments() == null
                || !Objects.equals(
                        ctx.getRequest().getModelName(), next.getRequest().getModelName())
                || (next instanceof HookedChatModelSetup.Context
                        && ((HookedChatModelSetup.Context) next).getRejection() != null
                        && next.getResult() != null)
                || (ctx.getResult() != null
                        && (next.getRequest() != ctx.getRequest() || next.getResult() == null))) {
            throw new IllegalArgumentException("Hook returned an invalid chat context");
        }
        return next;
    }

    private HookContext invokeJava(HookContext ctx) {
        try {
            return (HookContext) function.call(ctx);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
