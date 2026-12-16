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

package org.apache.flink.agents.api;

import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.Configuration;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.SerializableResource;
import org.apache.flink.agents.api.yaml.spec.AgentSpec.OperatorSpec;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.table.api.Table;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;
import org.apache.flink.util.Preconditions;

import javax.annotation.Nullable;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Base class for agent execution environment.
 *
 * <p>This class provides the main entry point for integrating Flink Agents with different types of
 * Flink data sources (DataStream or Table).
 *
 * <p>Applications obtain an instance through {@link
 * #getExecutionEnvironment(StreamExecutionEnvironment)}. Implementations are provided by the
 * framework; this class is not a user extension point.
 */
@Stable(since = ApiVersions.V1_0_0)
public abstract class AgentsExecutionEnvironment {
    @Internal protected final Map<ResourceType, Map<String, Object>> resources;
    @Internal protected final Map<String, Agent> agents = new HashMap<>();

    // Replacing a registered Agent under the same name must not transfer update permissions.
    @Internal protected final Map<Agent, OperatorSpec> operatorSpecs = new IdentityHashMap<>();

    @Internal
    protected AgentsExecutionEnvironment() {
        this.resources = new HashMap<>();
        for (ResourceType type : ResourceType.values()) {
            this.resources.put(type, new HashMap<>());
        }
    }

    /**
     * Returns the agents registered on this environment, keyed by name.
     *
     * <p>Populated by {@link #loadYaml(java.nio.file.Path...)} and friends. This mutable registry
     * is used internally by YAML loading and named-agent lookup.
     */
    @Internal
    public Map<String, Agent> getAgents() {
        return agents;
    }

    /** Registers an Agent and its optional operator defaults in this environment. */
    @Internal
    public void registerAgent(String name, Agent agent, @Nullable OperatorSpec operator) {
        agents.put(name, agent);
        if (operator != null) {
            operatorSpecs.put(agent, operator);
        }
    }

    /**
     * Returns the resources registered on this environment, grouped by {@link ResourceType}.
     *
     * <p>Exposed primarily so YAML loading code (in a sibling package) and tests can inspect
     * registered shared resources without subclassing.
     */
    @Internal
    public Map<ResourceType, Map<String, Object>> getResources() {
        return resources;
    }

    /**
     * Get agents execution environment for the given Flink {@link StreamExecutionEnvironment}.
     *
     * <p>Agents execute on a Flink environment, so {@code env} is required.
     *
     * @param env StreamExecutionEnvironment that agents execute on. Must not be null.
     * @param tEnv Optional StreamTableEnvironment for table-to-stream conversion.
     * @return AgentsExecutionEnvironment backed by the given Flink environment.
     */
    public static AgentsExecutionEnvironment getExecutionEnvironment(
            StreamExecutionEnvironment env, @Nullable StreamTableEnvironment tEnv) {
        Preconditions.checkNotNull(env, "StreamExecutionEnvironment must not be null.");
        // Return remote execution environment for Flink integration
        try {
            Class<?> remoteEnvClass =
                    Class.forName("org.apache.flink.agents.runtime.env.RemoteExecutionEnvironment");
            return (AgentsExecutionEnvironment)
                    remoteEnvClass
                            .getDeclaredConstructor(
                                    StreamExecutionEnvironment.class, StreamTableEnvironment.class)
                            .newInstance(env, tEnv);
        } catch (Exception e) {
            throw new RuntimeException("Failed to create RemoteExecutionEnvironment", e);
        }
    }

    /**
     * Convenience method to get execution environment without a Flink StreamTableEnvironment. If a
     * StreamTableEnvironment is needed during execution, it is created automatically from the
     * StreamExecutionEnvironment.
     *
     * @param env StreamExecutionEnvironment that agents execute on. Must not be null.
     * @return AgentsExecutionEnvironment backed by the given Flink environment.
     */
    public static AgentsExecutionEnvironment getExecutionEnvironment(
            StreamExecutionEnvironment env) {
        return getExecutionEnvironment(env, null);
    }

    /**
     * Returns a writable configuration object for setting configuration values.
     *
     * @return the WritableConfiguration instance used to modify configuration settings
     */
    public abstract Configuration getConfig();

    /**
     * Set input for agents from a DataStream. Used for remote execution.
     *
     * <p>This method integrates agents with Flink DataStream API, allowing agents to process
     * streaming data keyed for stateful operations.
     *
     * @param input DataStream to be processed by agents.
     * @param keySelector Optional KeySelector for extracting keys from input records. An explicit
     *     selector is always used, even when the input is already keyed; if null, the input must be
     *     a KeyedStream, whose key is kept, otherwise building the pipeline fails with a clear
     *     error rather than silently keying by the whole record.
     * @param <T> Type of elements in the input DataStream.
     * @param <K> Type of the key extracted by the KeySelector.
     * @return AgentBuilder for configuring the agent pipeline.
     */
    public abstract <T, K> AgentBuilder fromDataStream(
            DataStream<T> input, KeySelector<T, K> keySelector);

    /**
     * Set input for agents from a DataStream, keeping the stream's own key.
     *
     * <p>The input must be a KeyedStream; its existing key is preserved. A non-keyed input is
     * rejected with a clear error asking for a keyed stream or a key selector.
     *
     * @param input DataStream to be processed by agents.
     * @param <T> Type of elements in the input DataStream.
     * @return AgentBuilder for configuring the agent pipeline.
     */
    public <T> AgentBuilder fromDataStream(DataStream<T> input) {
        return fromDataStream(input, null);
    }

    /**
     * Set input for agents from a Table. Used for remote execution.
     *
     * <p>This method integrates agents with Flink Table API, converting the table to a DataStream
     * and processing it through agents.
     *
     * @param input Table to be processed by agents.
     * @param keySelector Required KeySelector for extracting the business key from table rows. Rows
     *     with the same key share the agent's short-term memory.
     * @param <K> Type of the key extracted by the KeySelector.
     * @return AgentBuilder for configuring the agent pipeline.
     * @throws IllegalArgumentException in remote execution if keySelector is null.
     */
    public abstract <K> AgentBuilder fromTable(Table input, KeySelector<Object, K> keySelector);

    /**
     * Execute agent pipeline.
     *
     * <p>This method triggers the execution of the configured agent pipeline through the underlying
     * Flink execution environment.
     */
    public abstract void execute() throws Exception;

    /**
     * Execute agent pipeline with a given job name.
     *
     * <p>This method triggers the execution of the configured agent pipeline with the specified job
     * name.
     *
     * @param jobName The name for the Flink job.
     */
    public abstract void execute(String jobName) throws Exception;

    /**
     * Register resource to agents execution environment.
     *
     * @param name The name indicate the resource.
     * @param type The type of the resource.
     * @param instance The serializable resource object, or the resource descriptor.
     */
    public AgentsExecutionEnvironment addResource(String name, ResourceType type, Object instance) {
        if (resources.get(type).containsKey(name)) {
            throw new IllegalArgumentException(String.format("%s %s already defined.", type, name));
        }
        Agent.checkNoChatModelRouterNameClash(name, type, resources);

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

    /**
     * Load one or more YAML files and register their agents and shared resources on this
     * environment. Duplicate names — both within a single file and across the current environment —
     * raise {@link IllegalArgumentException}.
     *
     * <p>Files are loaded in order. If a file fails, earlier successful registrations remain.
     */
    public void loadYaml(java.nio.file.Path... paths) {
        org.apache.flink.agents.api.yaml.YamlLoader.loadYaml(this, java.util.Arrays.asList(paths));
    }

    /**
     * Loads YAML files in order, with the same behavior as {@link
     * #loadYaml(java.nio.file.Path...)}.
     */
    public void loadYaml(java.util.List<java.nio.file.Path> paths) {
        org.apache.flink.agents.api.yaml.YamlLoader.loadYaml(this, paths);
    }
}
