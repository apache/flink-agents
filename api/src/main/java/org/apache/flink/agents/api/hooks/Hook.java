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

package org.apache.flink.agents.api.hooks;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.apache.flink.agents.api.function.Function;
import org.apache.flink.agents.api.function.JavaFunction;
import org.apache.flink.agents.api.function.PythonFunction;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.SerializableResource;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Objects;

/** A named function that transforms a hook context. */
@JsonIgnoreProperties({"resourceContext", "resourceType"})
public final class Hook extends SerializableResource {
    private final Function func;

    @JsonCreator
    public Hook(@JsonProperty("func") Function func) {
        this.func = Objects.requireNonNull(func);
    }

    public static Hook fromMethod(Method method) {
        if (!Modifier.isPublic(method.getModifiers())
                || !Modifier.isStatic(method.getModifiers())
                || method.getParameterCount() != 1
                || !HookContext.class.isAssignableFrom(method.getParameterTypes()[0])
                || method.getReturnType() != method.getParameterTypes()[0]) {
            throw new IllegalArgumentException(
                    "Hook must be public static and accept and return the same HookContext type: "
                            + method);
        }
        return new Hook(JavaFunction.fromMethod(method));
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "func_type")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = JavaFunction.class, name = "JavaFunction"),
        @JsonSubTypes.Type(value = PythonFunction.class, name = "PythonFunction")
    })
    public Function getFunc() {
        return func;
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.HOOK;
    }
}
