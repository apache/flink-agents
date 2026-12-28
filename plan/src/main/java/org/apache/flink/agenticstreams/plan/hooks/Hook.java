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

package org.apache.flink.agenticstreams.plan.hooks;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.HookContext;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.SerializableResource;
import org.apache.flink.agenticstreams.plan.Function;
import org.apache.flink.agenticstreams.plan.JavaFunction;
import org.apache.flink.agenticstreams.plan.PythonFunction;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agenticstreams.plan.serializer.FunctionJsonDeserializer;
import org.apache.flink.agenticstreams.plan.serializer.FunctionJsonSerializer;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.function.UnaryOperator;

/** Executable function resource for a named hook. */
public final class Hook extends SerializableResource {
    @JsonSerialize(using = FunctionJsonSerializer.class)
    @JsonDeserialize(using = FunctionJsonDeserializer.class)
    private final Function function;

    private transient PythonResourceAdapter adapter;

    @JsonCreator
    public Hook(@JsonProperty("function") Function function) {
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

    public static Hook fromMethod(Method method) {
        try {
            return new Hook(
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

    public void validateForTool() {
        validateBinding(ToolHookContext.class, "tool");
        if (function instanceof PythonFunction) {
            PythonFunction fn = (PythonFunction) function;
            adapter.validatePythonToolHook(fn.getModule(), fn.getQualName());
        }
    }

    public void validateForChat() {
        validateBinding(ChatHookContext.class, "chat");
        if (function instanceof PythonFunction) {
            PythonFunction fn = (PythonFunction) function;
            adapter.validatePythonChatHook(fn.getModule(), fn.getQualName());
        }
    }

    public UnaryOperator<ToolHookContext> forTool() {
        validateBinding(ToolHookContext.class, "tool");
        return this::call;
    }

    public UnaryOperator<ChatHookContext> forChat() {
        validateBinding(ChatHookContext.class, "chat");
        return this::call;
    }

    private void validateBinding(Class<? extends HookContext> context, String kind) {
        if (function instanceof PythonFunction) {
            requirePythonResourceAdapter(kind);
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

    private PythonResourceAdapter requirePythonResourceAdapter(String kind) {
        if (adapter == null) {
            throw new IllegalStateException("Python " + kind + " hook needs a Python runtime");
        }
        return adapter;
    }

    public ToolHookContext call(ToolHookContext ctx) {
        if (function instanceof PythonFunction) {
            PythonFunction fn = (PythonFunction) function;
            return requirePythonResourceAdapter("tool")
                    .invokePythonToolHook(fn.getModule(), fn.getQualName(), ctx);
        }
        return (ToolHookContext) invokeJava(ctx);
    }

    private ChatHookContext call(ChatHookContext ctx) {
        if (function instanceof PythonFunction) {
            PythonFunction fn = (PythonFunction) function;
            return requirePythonResourceAdapter("chat")
                    .invokePythonChatHook(fn.getModule(), fn.getQualName(), ctx);
        }
        return (ChatHookContext) invokeJava(ctx);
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
