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

package org.apache.flink.agents.runtime.env;

import org.apache.flink.agents.api.AgentBuilder;
import org.apache.flink.agents.api.AgentsExecutionEnvironment;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.runtime.CompileUtils;
import org.apache.flink.agents.runtime.OutputTypeUtils;
import org.apache.flink.api.common.functions.MapFunction;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.configuration.ConfigConstants;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.KeyedStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.table.api.Schema;
import org.apache.flink.table.api.Table;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;
import org.apache.flink.types.Row;

import javax.annotation.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Implementation of AgentsExecutionEnvironment for remote execution with Flink.
 *
 * <p>This environment integrates agents with Flink's streaming runtime, enabling agents to process
 * DataStreams and Tables within a Flink cluster.
 */
public class RemoteExecutionEnvironment extends AgentsExecutionEnvironment {

    private final StreamExecutionEnvironment env;
    private @Nullable StreamTableEnvironment tEnv;

    private final AgentConfiguration config;

    public RemoteExecutionEnvironment(
            StreamExecutionEnvironment env, @Nullable StreamTableEnvironment tEnv) {
        this.env = env;
        this.tEnv = tEnv;
        final String configDir = System.getenv(ConfigConstants.ENV_FLINK_CONF_DIR);
        this.config = AgentConfigLoader.loadAgentConfiguration(configDir);
    }

    private StreamTableEnvironment getTableEnvironment() {
        if (tEnv == null) {
            tEnv = StreamTableEnvironment.create(env);
        }
        return tEnv;
    }

    @Override
    public AgentConfiguration getConfig() {
        return config;
    }

    @Override
    public AgentBuilder fromList(List<Object> input) {
        throw new UnsupportedOperationException(
                "RemoteExecutionEnvironment does not support fromList. Use fromDataStream or fromTable instead.");
    }

    @Override
    public <T, K> AgentBuilder fromDataStream(DataStream<T> input, KeySelector<T, K> keySelector) {
        return new RemoteAgentBuilder<>(input, tEnv, keySelector, env, config, resources, agents);
    }

    @Override
    public <K> AgentBuilder fromTable(Table input, KeySelector<Object, K> keySelector) {
        if (keySelector == null) {
            throw new IllegalArgumentException(
                    "A key selector must be provided for Table input; pass a key selector to fromTable.");
        }
        return new RemoteAgentBuilder<>(
                input, getTableEnvironment(), keySelector, env, config, resources, agents);
    }

    @Override
    public void execute() throws Exception {
        env.execute();
    }

    @Override
    public void execute(String jobName) throws Exception {
        env.execute(jobName);
    }

    /** Implementation of AgentBuilder for remote execution environment. */
    private static class RemoteAgentBuilder<T, K> implements AgentBuilder {

        private final DataStream<T> inputDataStream;
        private final KeySelector<T, K> keySelector;
        private final StreamExecutionEnvironment env;
        private @Nullable StreamTableEnvironment tableEnv;
        private final AgentConfiguration config;
        private final Map<ResourceType, Map<String, Object>> resources;
        private final Map<String, Agent> agents;

        private AgentPlan agentPlan;
        private @Nullable String agentUid;
        private DataStream<?> outputDataStream;

        // Constructor for DataStream input
        public RemoteAgentBuilder(
                DataStream<T> inputDataStream,
                @Nullable StreamTableEnvironment tableEnv,
                KeySelector<T, K> keySelector,
                StreamExecutionEnvironment env,
                AgentConfiguration config,
                Map<ResourceType, Map<String, Object>> resources,
                Map<String, Agent> agents) {
            this.inputDataStream = inputDataStream;
            this.keySelector = keySelector;
            this.env = env;
            this.tableEnv = tableEnv;
            this.config = config;
            this.resources = resources;
            this.agents = agents;
        }

        // Constructor for Table input
        @SuppressWarnings("unchecked")
        public RemoteAgentBuilder(
                Table inputTable,
                StreamTableEnvironment tableEnv,
                KeySelector<Object, K> keySelector,
                StreamExecutionEnvironment env,
                AgentConfiguration config,
                Map<ResourceType, Map<String, Object>> resources,
                Map<String, Agent> agents) {
            this.inputDataStream = (DataStream<T>) tableEnv.toDataStream(inputTable);
            this.keySelector = (KeySelector<T, K>) keySelector;
            this.env = env;
            this.tableEnv = tableEnv;
            this.config = config;
            this.resources = resources;
            this.agents = agents;
        }

        private StreamTableEnvironment getTableEnvironment() {
            if (tableEnv == null) {
                tableEnv = StreamTableEnvironment.create(env);
            }
            return tableEnv;
        }

        @Override
        public AgentBuilder apply(Agent agent) {
            return applyAgent(agent, null, null);
        }

        @Override
        public AgentBuilder apply(Agent agent, @Nullable String uid) {
            return applyAgent(agent, null, uid);
        }

        private AgentBuilder applyAgent(
                Agent agent, @Nullable String agentName, @Nullable String uid) {
            if (outputDataStream != null) {
                throw new IllegalStateException(
                        "Cannot apply an agent after the output stream has been built; create a new builder.");
            }
            CompileUtils.validateOperatorUid(uid);
            try {
                // Inspect resources registered in environment to agent.
                agent.addResourcesIfAbsent(resources);
                this.agentPlan = new AgentPlan(agent, config, agentName);
                this.agentUid = uid;
                return this;
            } catch (Exception e) {
                throw new RuntimeException("Failed to create agent plan from agent", e);
            }
        }

        @Override
        public AgentBuilder apply(String agentName) {
            return apply(agentName, null);
        }

        @Override
        public AgentBuilder apply(String agentName, @Nullable String uid) {
            Agent agent = agents.get(agentName);
            if (agent == null) {
                throw new IllegalArgumentException(
                        "Unknown agent '"
                                + agentName
                                + "'; no agent with that name is registered on the environment. "
                                + "Did you forget to call env.loadYaml(...) or env.getAgents().put(...) first?");
            }
            return applyAgent(agent, agentName, uid);
        }

        @Override
        public List<Map<String, Object>> toList() {
            throw new UnsupportedOperationException(
                    "RemoteAgentBuilder does not support toList. Use toDataStream or toTable instead.");
        }

        @Override
        @SuppressWarnings("unchecked")
        public DataStream<Object> toDataStream() {
            if (agentPlan == null) {
                throw new IllegalStateException("Must apply agent before calling toDataStream");
            }

            if (env.getConfig().getSerializerConfig().hasGenericTypesDisabled()) {
                throw new IllegalStateException(
                        "Untyped agent output requires Flink generic types. "
                                + "Use toDataStream(TypeInformation) to declare the output type.");
            }

            if (outputDataStream == null) {
                outputDataStream = CompileUtils.connectToAgent(keyedInput(), agentPlan, agentUid);
            }
            return (DataStream<Object>) outputDataStream;
        }

        @SuppressWarnings("unchecked")
        private KeyedStream<T, ?> keyedInput() {
            if (keySelector != null) {
                return inputDataStream.keyBy(keySelector);
            }
            if (inputDataStream instanceof KeyedStream) {
                return (KeyedStream<T, ?>) inputDataStream;
            }
            throw new IllegalArgumentException(
                    "A key selector must be provided when the input DataStream is not keyed; "
                            + "pass a KeyedStream or a key selector to fromDataStream.");
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> DataStream<V> toDataStream(TypeInformation<V> typeInformation) {
            if (!env.getConfig().getSerializerConfig().hasGenericTypesDisabled()) {
                return toDataStream().map(new OutputCaster<V>()).returns(typeInformation);
            }
            if (agentPlan == null) {
                throw new IllegalStateException("Must apply agent before calling toDataStream");
            }

            // Generic types are disabled, so the agent operator itself needs the declared type.
            if (outputDataStream == null) {
                typeInformation.createSerializer(env.getConfig().getSerializerConfig());
                outputDataStream =
                        CompileUtils.connectToAgent(
                                keyedInput(), agentPlan, typeInformation, agentUid);
            } else if (!outputDataStream.getType().equals(typeInformation)) {
                throw new IllegalStateException(
                        "The agent output type was already declared as "
                                + outputDataStream.getType()
                                + "; requested "
                                + typeInformation
                                + ".");
            }
            return (DataStream<V>) outputDataStream;
        }

        @Override
        public Table toTable(Schema schema) {
            // Convert each agent output into a Row matching the schema's physical columns before
            // handing the stream to the planner, so named columns declared in the schema resolve
            // against the emitted values. The conversion is a downstream operator on the shared
            // raw stream, so the unrestricted toDataStream() view stays unaffected.
            RowTypeInfo rowType = OutputTypeUtils.schemaToRowTypeInfo(schema);
            DataStream<Row> rowStream =
                    toDataStream()
                            .map(value -> OutputTypeUtils.adaptToRow(value, rowType))
                            .returns(rowType);
            return getTableEnvironment().fromDataStream(rowStream, schema);
        }

        @Override
        public <V> Table toTable(TypeInformation<V> typeInformation) {
            // Derive the physical schema from the declared type: fromDataStream reads the
            // table structure off the typed stream's TypeInformation (a POJO's fields become
            // columns). The type is applied by a downstream operator on the shared raw stream,
            // so the unrestricted toDataStream() view is unaffected.
            return getTableEnvironment().fromDataStream(toDataStream(typeInformation));
        }
    }

    /**
     * Casts the unrestricted agent output objects to the type declared by a typed terminal. The
     * elements are already instances of the declared type; the operator exists so the declared type
     * is attached downstream of the shared raw stream rather than welded onto it.
     */
    private static final class OutputCaster<T> implements MapFunction<Object, T> {

        private static final long serialVersionUID = 1L;

        @Override
        @SuppressWarnings("unchecked")
        public T map(Object value) {
            return (T) value;
        }
    }
}
