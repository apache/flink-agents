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

package org.apache.flink.agenticstreams.api.agents;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.function.Function;
import org.apache.flink.agenticstreams.api.function.JavaFunction;
import org.apache.flink.agenticstreams.api.hooks.Hook;
import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.SerializableResource;
import org.apache.flink.agenticstreams.api.subagent.InternalSubagentResourceDescriptorBuilder;
import org.apache.flink.api.java.tuple.Tuple3;

import javax.annotation.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Base class for defining agent logic. */
@Stable(since = ApiVersions.V1_0_0)
public class Agent {
    private final Map<String, Tuple3<String[], Function, Map<String, Object>>> actions;

    private final Map<ResourceType, Map<String, Object>> resources;

    private final List<HookBinding> hookBindings = new ArrayList<>();

    public Agent() {
        this.resources = new LinkedHashMap<>();
        for (ResourceType type : ResourceType.values()) {
            this.resources.put(type, new LinkedHashMap<>());
        }
        this.actions = new LinkedHashMap<>();
    }

    @Internal
    public Map<String, Tuple3<String[], Function, Map<String, Object>>> getActions() {
        return actions;
    }

    @Internal
    public Map<ResourceType, Map<String, Object>> getResources() {
        return resources;
    }

    @Internal
    public List<HookBinding> getHookBindings() {
        return List.copyOf(hookBindings);
    }

    /**
     * Add action to agent.
     *
     * @param triggerConditions Raw event-type names or Boolean conditions combined with OR
     *     semantics. Shape and expression validation occur during {@code AgentPlan} construction.
     * @param method The method of this action, should be static method.
     * @param config The optional config can be used by this action.
     */
    public Agent addAction(
            String[] triggerConditions, Method method, @Nullable Map<String, Object> config) {
        return addAction(
                method.getName(), triggerConditions, JavaFunction.fromMethod(method), config);
    }

    /**
     * Add action to agent.
     *
     * @param triggerConditions Raw event-type names or Boolean conditions combined with OR
     *     semantics. Shape and expression validation occur during {@code AgentPlan} construction.
     * @param method The method of this action, should be static method.
     */
    public Agent addAction(String[] triggerConditions, Method method) {
        return addAction(triggerConditions, method, null);
    }

    /**
     * Add action to agent.
     *
     * @param name The action name. Must be unique within this agent.
     * @param triggerConditions Raw event-type names or Boolean conditions combined with OR
     *     semantics. Shape and expression validation occur during {@code AgentPlan} construction.
     * @param function The api-layer function descriptor; will be promoted to a plan-layer
     *     executable at {@code AgentPlan} construction.
     * @param config Optional config for this action.
     */
    public Agent addAction(
            String name,
            String[] triggerConditions,
            Function function,
            @Nullable Map<String, Object> config) {
        if (actions.containsKey(name)) {
            throw new IllegalArgumentException(String.format("Action %s already defined.", name));
        }
        actions.put(name, new Tuple3<>(triggerConditions, function, config));
        return this;
    }

    /**
     * Merge environment-level resources into this agent. Entries already present at the agent level
     * are kept (agent wins on duplicates). Environment entries are placed before agent entries in
     * iteration order, so downstream merging sees env-then-agent precedence.
     *
     * <p>Order is load-bearing, not cosmetic: downstream consumers derive precedence from it.
     * {@code AgentPlan} flattens these entries into an ordered source list, and later entries win
     * on duplicate names. Overwriting an environment entry in place would leave the agent's
     * replacement in the environment's slot, so an unrelated environment entry could end up last
     * and win instead — the opposite of the contract above. Environment entries the agent overrides
     * are therefore dropped, and the agent's own entries are appended as a block.
     */
    @Internal
    public void addResourcesIfAbsent(Map<ResourceType, Map<String, Object>> resources) {
        for (ResourceType type : resources.keySet()) {
            Map<String, Object> envTyped = resources.get(type);
            if (envTyped == null || envTyped.isEmpty()) {
                continue;
            }
            Map<String, Object> existing = this.resources.get(type);
            Map<String, Object> merged = new LinkedHashMap<>();
            for (Map.Entry<String, Object> envEntry : envTyped.entrySet()) {
                if (!existing.containsKey(envEntry.getKey())) {
                    merged.put(envEntry.getKey(), envEntry.getValue());
                }
            }
            if (type == ResourceType.HOOK) {
                // Annotated hooks are local too, but enter the plan only after this merge.
                for (Method method : getClass().getDeclaredMethods()) {
                    if (method.isAnnotationPresent(
                            org.apache.flink.agenticstreams.api.annotation.Hook.class)) {
                        merged.remove(method.getName());
                    }
                }
            }
            // Appended as a block so agent entries stay last and keep winning on duplicates.
            merged.putAll(existing);
            this.resources.put(type, merged);
        }
    }

    /**
     * Add resource to agent.
     *
     * @param name The name indicate the resource.
     * @param type The type of the resource.
     * @param instance The serializable resource object, the resource descriptor, or — for an {@code
     *     AGENT} resource — an {@link Agent} wrapped in a descriptor and compiled into an internal
     *     sub-agent during plan construction.
     */
    public Agent addResource(String name, ResourceType type, Object instance) {
        if (resources.get(type).containsKey(name)) {
            throw new IllegalArgumentException(String.format("%s %s already defined.", type, name));
        }
        checkNoChatModelRouterNameClash(name, type, resources);

        if (type == ResourceType.AGENT && instance instanceof Agent) {
            instance =
                    new InternalSubagentResourceDescriptorBuilder().agent((Agent) instance).build();
        }
        if (type == ResourceType.HOOK && !(instance instanceof Hook)) {
            throw new IllegalArgumentException("Expected a Hook resource for " + name);
        }
        if (instance instanceof SerializableResource) {
            resources.get(type).put(name, instance);
        } else if (instance instanceof ResourceDescriptor) {
            resources.get(type).put(name, instance);
        } else {
            throw new IllegalArgumentException(
                    String.format("Unsupported resource %s", instance.getClass().getName()));
        }
        return this;
    }

    /** Append named hooks to a resource's hook point in this scope. Empty lists are ignored. */
    @Experimental(since = ApiVersions.V1_0_0)
    public Agent addHooks(HookTarget target, String hookPoint, List<String> hooks) {
        addHookBinding(new HookBinding(target, hookPoint, hooks));
        return this;
    }

    /** Register an already validated binding, preserving declaration order. */
    @Internal
    public void addHookBinding(HookBinding binding) {
        if (!binding.getHooks().isEmpty()) {
            hookBindings.add(binding);
        }
    }

    /**
     * Chat models and model routers share the chat request namespace ({@code ChatRequestEvent}
     * names either), so one name must not be registered as both. Checked here, at the registration
     * call site, so the failure points at the user's own {@code addResource} line; {@code
     * AgentPlan} re-validates as a backstop.
     */
    @Internal
    public static void checkNoChatModelRouterNameClash(
            String name, ResourceType type, Map<ResourceType, Map<String, Object>> resources) {
        ResourceType clashing =
                type == ResourceType.CHAT_MODEL
                        ? ResourceType.MODEL_ROUTER
                        : type == ResourceType.MODEL_ROUTER ? ResourceType.CHAT_MODEL : null;
        if (clashing != null
                && resources.containsKey(clashing)
                && resources.get(clashing).containsKey(name)) {
            throw new IllegalArgumentException(
                    String.format(
                            "'%s' is already registered as %s; chat models and model routers share the"
                                    + " chat request namespace and must use distinct names.",
                            name, clashing));
        }
    }

    @Internal public static String STRUCTURED_OUTPUT = "structured_output";
}
