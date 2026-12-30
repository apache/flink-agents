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

package org.apache.flink.agenticstreams.plan.resourceprovider;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.SerializableResource;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.agenticstreams.plan.resource.python.CallablePythonTool;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agenticstreams.plan.resource.python.PythonTool;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;

import javax.annotation.Nullable;

import java.util.Map;
import java.util.Objects;

/** Restores the Java representation of a serialized Python resource. */
public class PythonSerializableResourceProvider extends SerializableResourceProvider {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PYTHON_LOCAL_PROMPT_CLASS =
            "flink_agentic_streams.api.prompts.prompt.LocalPrompt";
    private static final String PYTHON_FUNCTION_TOOL_CLASS =
            "flink_agentic_streams.plan.tools.function_tool.FunctionTool";
    private static final String PYTHON_SKILLS_CLASS = "flink_agentic_streams.api.skills.Skills";

    private final Map<String, Object> serialized;

    public PythonSerializableResourceProvider(
            String name,
            ResourceType type,
            String module,
            String clazz,
            Map<String, Object> serialized) {
        super(name, type, module, clazz);
        this.serialized = serialized;
    }

    public Map<String, Object> getSerialized() {
        return serialized;
    }

    /** Custom tools need the live Python instance. Other resources can be restored locally. */
    @Override
    public SerializableResource provide(
            ResourceContext context, @Nullable PythonResourceAdapter adapter) throws Exception {
        if (adapter == null
                || getType() != ResourceType.TOOL
                || PYTHON_FUNCTION_TOOL_CLASS.equals(getModule() + "." + getClazz())) {
            return provide(context);
        }
        return CallablePythonTool.fromCache(getName(), adapter, context);
    }

    @Override
    protected SerializableResource deserializeResource() throws Exception {
        String pythonClass = getModule() + "." + getClazz();
        if (getType() == ResourceType.PROMPT && PYTHON_LOCAL_PROMPT_CLASS.equals(pythonClass)) {
            return MAPPER.convertValue(serialized, Prompt.LocalPrompt.class);
        }
        if (getType() == ResourceType.TOOL) {
            return PYTHON_FUNCTION_TOOL_CLASS.equals(pythonClass)
                    ? MAPPER.convertValue(serialized, FunctionTool.class)
                    : new PythonTool(MAPPER.valueToTree(serialized.get("metadata")));
        }
        if (getType() == ResourceType.HOOK) {
            return MAPPER.convertValue(serialized, Hook.class);
        }
        if (getType() == ResourceType.SKILLS && PYTHON_SKILLS_CLASS.equals(pythonClass)) {
            return MAPPER.convertValue(serialized, Skills.class);
        }
        throw new UnsupportedOperationException(
                "Unsupported Python serializable resource: " + pythonClass);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }

        if (o == null || getClass() != o.getClass()) {
            return false;
        }

        PythonSerializableResourceProvider that = (PythonSerializableResourceProvider) o;
        return Objects.equals(this.getName(), that.getName())
                && Objects.equals(this.getType(), that.getType())
                && Objects.equals(this.getModule(), that.getModule())
                && Objects.equals(this.getClazz(), that.getClazz())
                && Objects.equals(this.serialized, that.serialized);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                this.getName(), this.getType(), this.getModule(), this.getClazz(), serialized);
    }
}
