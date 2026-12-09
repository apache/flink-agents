/*
 *
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.flink.agents.plan.tools;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import org.apache.flink.agents.api.annotation.ToolParam;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameterInjection;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.tools.ToolType;
import org.apache.flink.agents.plan.Function;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.exceptions.UncapturableException;
import org.apache.flink.agents.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agents.plan.resource.python.PythonToolResultConverter;
import org.apache.flink.agents.plan.tools.serializer.FunctionToolJsonDeserializer;
import org.apache.flink.agents.plan.tools.serializer.FunctionToolJsonSerializer;
import org.apache.flink.agents.plan.utils.CancellationUtils;
import org.apache.flink.agents.plan.utils.ToolResultUtils;

import javax.annotation.Nullable;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Executable tool backed by a Java method or a Python callable. */
@JsonSerialize(using = FunctionToolJsonSerializer.class)
@JsonDeserialize(using = FunctionToolJsonDeserializer.class)
public class FunctionTool extends Tool {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private final Function function;
    @JsonIgnore @Nullable private final transient FunctionSchema schema;
    private Map<String, ToolParameterInjection> injectedArgs;

    @JsonIgnore private transient PythonResourceAdapter pythonResourceAdapter;

    private FunctionTool(
            ToolMetadata metadata,
            Function function,
            Map<String, ToolParameterInjection> injectedArgs,
            @Nullable FunctionSchema schema) {
        super(metadata);
        this.function = function;
        this.injectedArgs = injectedArgs;
        this.schema = schema;
    }

    /** Register a callable under the name exposed to the model. */
    public static FunctionTool forResource(
            String name, Function function, Map<String, ToolParameterInjection> injectedArgs) {
        if (function instanceof JavaFunction) {
            return createJavaTool(name, null, (JavaFunction) function, injectedArgs);
        }
        if (function instanceof PythonFunction) {
            // The Python bridge supplies the signature when the resource is first resolved.
            return new FunctionTool(
                    new ToolMetadata(name, "", "{}"),
                    function,
                    normalizeInjectedArgs(injectedArgs),
                    null);
        }
        throw new IllegalArgumentException("Unsupported tool function: " + function.getClass());
    }

    /** Bind a prebuilt tool without modifying the original registration. */
    public static FunctionTool forResource(String name, FunctionTool source) {
        ToolMetadata metadata = source.getMetadata();
        return new FunctionTool(
                new ToolMetadata(name, metadata.getDescription(), metadata.getInputSchema()),
                source.function,
                source.injectedArgs,
                source.schema);
    }

    /** Restore the registered metadata and rebuild the argument binding for Java methods. */
    public static FunctionTool fromSerialized(
            ToolMetadata metadata,
            Function function,
            Map<String, ToolParameterInjection> injectedArgs) {
        if (function instanceof JavaFunction) {
            return createJavaTool(
                    metadata.getName(),
                    metadata.getDescription(),
                    (JavaFunction) function,
                    injectedArgs);
        }
        return new FunctionTool(metadata, function, normalizeInjectedArgs(injectedArgs), null);
    }

    private static FunctionTool createJavaTool(
            String name,
            @Nullable String description,
            JavaFunction function,
            Map<String, ToolParameterInjection> injectedArgs) {
        Method method;
        try {
            method = function.getMethod();
        } catch (ReflectiveOperationException error) {
            throw new IllegalArgumentException("Cannot resolve function tool", error);
        }
        Map<String, ToolParameterInjection> merged =
                mergeInjectedArgs(
                        getInjectedArgs(method), normalizeInjectedArgs(injectedArgs), name);
        FunctionSchema schema = new FunctionSchema(method, merged.keySet(), name, description);
        return new FunctionTool(schema.getMetadata(), function, merged, schema);
    }

    @Override
    public ToolType getToolType() {
        return ToolType.FUNCTION;
    }

    @Override
    public ToolResponse call(ToolParameters parameters) {
        return call(parameters, null);
    }

    /** Validate a Python result before its usual bridge normalization when a Java hook is bound. */
    public ToolResponse call(ToolParameters parameters, String strictTarget) {
        Map<String, Object> arguments = new LinkedHashMap<>();
        for (String name : parameters.getParameterNames()) {
            arguments.put(name, parameters.getParameter(name));
        }
        Object pythonResult;
        try {
            if (function instanceof PythonFunction) {
                PythonFunction pf = (PythonFunction) function;
                if (pythonResourceAdapter == null) {
                    throw new IllegalStateException("Python tool has no PythonResourceAdapter");
                }
                pythonResult =
                        pythonResourceAdapter.invokePythonTool(
                                pf.getModule(), pf.getQualName(), arguments, strictTarget);
                if (strictTarget == null) {
                    return PythonToolResultConverter.fromBridgeResult(pythonResult);
                }
            } else {
                Object result = function.call(schema.bind(arguments));
                return ToolResultUtils.toToolResponse(result);
            }
        } catch (Exception error) {
            if (CancellationUtils.isCancellation(error)) {
                if (CancellationUtils.isInterruption(error)) {
                    Thread.currentThread().interrupt();
                }
                if (error instanceof RuntimeException) {
                    throw (RuntimeException) error;
                }
                java.util.concurrent.CancellationException cancelled =
                        new java.util.concurrent.CancellationException("Function tool interrupted");
                cancelled.initCause(error);
                throw cancelled;
            }
            UncapturableException.rethrowIfPresent(error);
            return ToolResponse.error(error);
        }
        return PythonToolResultConverter.fromBridgeResult(pythonResult);
    }

    public Function getFunction() {
        return function;
    }

    public Map<String, ToolParameterInjection> getInjectedArgs() {
        return injectedArgs;
    }

    public List<String> getInjectedArgNames() {
        return List.copyOf(injectedArgs.keySet());
    }

    /**
     * Bind the Python bridge and resolve the signature once per tool instance.
     *
     * <p>Keep the registered tool name when deriving the description, input schema and injected
     * arguments from the Python callable.
     */
    public void setPythonResourceAdapter(PythonResourceAdapter adapter) {
        if (!(function instanceof PythonFunction)) {
            return;
        }
        if (pythonResourceAdapter == null) {
            resolvePythonMetadata(adapter, (PythonFunction) function);
        }
        pythonResourceAdapter = adapter;
    }

    private void resolvePythonMetadata(PythonResourceAdapter adapter, PythonFunction pf) {
        Map<String, String> flat =
                adapter.getPythonToolMetadata(
                        pf.getModule(), pf.getQualName(), getInjectedArgNames());
        this.injectedArgs =
                mergeInjectedArgs(
                        parseInjectedArgs(flat.get("injectedArgs")), this.injectedArgs, getName());
        setMetadata(
                new ToolMetadata(
                        getName(),
                        flat.getOrDefault("description", ""),
                        flat.getOrDefault("inputSchema", "{}")));
    }

    public static Map<String, ToolParameterInjection> getInjectedArgs(Method method) {
        Map<String, ToolParameterInjection> result = new LinkedHashMap<>();
        for (Parameter parameter : method.getParameters()) {
            if (!parameter.isAnnotationPresent(ToolParam.class)) {
                continue;
            }
            ToolParam toolParam = parameter.getAnnotation(ToolParam.class);
            if (!toolParam.injected()) {
                continue;
            }
            String name = toolParam.name().isEmpty() ? parameter.getName() : toolParam.name();
            ToolParameterInjection injection =
                    new ToolParameterInjection(toolParam.source(), toolParam.key())
                            .withDefaultKey(name);
            result.put(name, injection);
        }
        return result;
    }

    private static Map<String, ToolParameterInjection> parseInjectedArgs(String payload) {
        if (payload == null || payload.isEmpty()) {
            return Map.of();
        }
        try {
            return normalizeInjectedArgs(
                    OBJECT_MAPPER.readValue(
                            payload, new TypeReference<Map<String, ToolParameterInjection>>() {}));
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse Python tool injectedArgs.", e);
        }
    }

    private static Map<String, ToolParameterInjection> mergeInjectedArgs(
            Map<String, ToolParameterInjection> annotatedArgs,
            Map<String, ToolParameterInjection> declaredArgs,
            String toolName) {
        Map<String, ToolParameterInjection> merged = new LinkedHashMap<>();
        if (annotatedArgs != null) {
            merged.putAll(annotatedArgs);
        }
        if (declaredArgs != null) {
            declaredArgs.forEach(
                    (name, injection) -> {
                        ToolParameterInjection existing = merged.get(name);
                        if (existing != null && !existing.equals(injection)) {
                            throw new IllegalArgumentException(
                                    "Tool '"
                                            + toolName
                                            + "': injected_args conflict for parameter '"
                                            + name
                                            + "' between callable annotation and descriptor.");
                        }
                        merged.put(name, injection);
                    });
        }
        return Map.copyOf(merged);
    }

    private static Map<String, ToolParameterInjection> normalizeInjectedArgs(
            Map<String, ToolParameterInjection> injectedArgs) {
        Map<String, ToolParameterInjection> result = new LinkedHashMap<>();
        if (injectedArgs != null) {
            injectedArgs.forEach((name, spec) -> result.put(name, spec.withDefaultKey(name)));
        }
        return Map.copyOf(result);
    }
}
