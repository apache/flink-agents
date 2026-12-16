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
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.table.api.Schema;
import org.apache.flink.table.api.Table;

/**
 * Builder interface for integrating agents with input and output.
 *
 * <p>This interface provides a fluent API for configuring agents and producing different types of
 * outputs from agent execution.
 *
 * <p>Applications obtain builders from {@link AgentsExecutionEnvironment}. Implementations are
 * provided by the framework; this interface is not a user extension point.
 */
@Stable(since = ApiVersions.V1_0_0)
public interface AgentBuilder {

    /**
     * Set agent of AgentBuilder.
     *
     * @param agent The agent user defined to run in execution environment.
     * @return A configured AgentBuilder for method chaining.
     * @throws IllegalStateException if a remote builder has already built its output stream.
     */
    AgentBuilder apply(Agent agent);

    /**
     * Apply an agent previously registered on the environment (typically via {@code
     * env.loadYaml(...)}) by name.
     *
     * <p>Default implementation throws — concrete builders that have access to the environment
     * override this to look up the named agent and delegate to {@link #apply(Agent)}.
     *
     * @param agentName the name under which the agent was registered on the environment.
     * @return a configured AgentBuilder for method chaining.
     */
    default AgentBuilder apply(String agentName) {
        throw new UnsupportedOperationException(
                "apply(String) is not supported by this AgentBuilder; only Agent instances accepted.");
    }

    /**
     * Set agent of AgentBuilder and pin a stable operator UID on the agent operator.
     *
     * <p>The UID identifies the agent operator in the job, so it must be unique there. Setting it
     * keeps the operator's saved state mapped to the operator when upstream topology changes would
     * otherwise change the generated operator ID. A non-null UID overrides the YAML UID. A blank
     * UID is rejected. Set the UID before obtaining the output stream or table. A remote builder
     * cannot be reconfigured after its output stream has been built.
     *
     * <p>Default implementation throws — concrete builders that support operator UIDs override
     * this.
     *
     * @param agent The agent user defined to run in execution environment.
     * @param uid The UID of the agent operator, or {@code null} to use the UID registered in this
     *     environment, if any.
     * @return A configured AgentBuilder for method chaining.
     */
    default AgentBuilder apply(Agent agent, String uid) {
        throw new UnsupportedOperationException(
                "apply(Agent, String) is not supported by this AgentBuilder; operator UIDs are not available.");
    }

    /**
     * Apply an agent previously registered on the environment by name, and pin a stable operator
     * UID on the agent operator.
     *
     * <p>See {@link #apply(Agent, String)} for the UID semantics and {@link #apply(String)} for the
     * name lookup.
     *
     * <p>Default implementation throws — concrete builders that support operator UIDs override
     * this.
     *
     * @param agentName the name under which the agent was registered on the environment.
     * @param uid The UID of the agent operator, or {@code null} to use the UID registered in this
     *     environment, if any.
     * @return a configured AgentBuilder for method chaining.
     */
    default AgentBuilder apply(String agentName, String uid) {
        throw new UnsupportedOperationException(
                "apply(String, String) is not supported by this AgentBuilder; operator UIDs are not available.");
    }

    /**
     * Enables external plan updates for the applied operator. Requires a stable UID. Call after
     * {@code apply} and before building the output stream or table. Updates are disabled by default
     * unless enabled in YAML.
     *
     * @return this builder
     */
    @Experimental(inProgress = true)
    default AgentBuilder enablePlanUpdates() {
        throw new UnsupportedOperationException("Plan updates require a remote Agent operator.");
    }

    /**
     * Get output DataStream of agent execution.
     *
     * <p>This method converts the agent's output events into a Flink DataStream that can be further
     * processed in the Flink pipeline. This overload uses {@code Object} as the operator's output
     * type, which requires Flink generic types. To declare a concrete type, use {@link
     * #toDataStream(TypeInformation)} or {@link #toDataStream(Class)}.
     *
     * @throws IllegalStateException if the operator already has a different output type.
     * @return DataStream containing outputs from agent execution.
     */
    DataStream<Object> toDataStream();

    /**
     * Get output DataStream of agent execution, typed as {@code T}.
     *
     * <p>The declared type is applied directly to the agent operator. Each builder creates one
     * operator with one output type. Repeated calls with the same type reuse that stream.
     *
     * @param typeInformation the declared type of the agent's output elements.
     * @param <T> the declared output element type.
     * @return DataStream whose elements are typed as {@code T}.
     * @throws IllegalStateException if the operator already has a different output type.
     */
    <T> DataStream<T> toDataStream(TypeInformation<T> typeInformation);

    /**
     * Get output DataStream of agent execution, typed as {@code T}, deriving the {@link
     * TypeInformation} from the given output class.
     *
     * <p>Convenience overload for the common case. Prefer {@link #toDataStream(TypeInformation)}
     * for generic or custom types that a {@link Class} cannot express.
     *
     * @param outputType the declared class of the agent's output elements.
     * @param <T> the declared output element type.
     * @return DataStream whose elements are typed as {@code T}.
     * @throws IllegalStateException if the operator already has a different output type.
     */
    default <T> DataStream<T> toDataStream(Class<T> outputType) {
        return toDataStream(TypeInformation.of(outputType));
    }

    /**
     * Returns agent output as a Table with an explicit physical schema.
     *
     * <p>The schema must contain at least one physical column. Outputs may be Rows, maps, POJOs, or
     * scalars for a single-column schema. Maps and POJOs are read by column name; missing map keys
     * produce null. Positional Rows must match the physical column count. Incompatible output
     * values fail during job execution. Computed columns and supported metadata columns are handled
     * by the Table API rather than read from the output values.
     *
     * <p>This method uses the {@code Object} output of {@link #toDataStream()}. To declare a
     * concrete output type, use {@link #toTable(TypeInformation)} or {@link #toTable(Class)}.
     *
     * @param schema Schema indicating the structure of the output table.
     * @return Table containing outputs from agent execution.
     * @throws IllegalArgumentException if the schema has no physical columns.
     * @throws IllegalStateException if the operator already has a different output type.
     */
    Table toTable(Schema schema);

    /**
     * Get output Table of agent execution, typed as {@code T}, deriving the physical schema from
     * the declared type (for example, a POJO's fields become columns).
     *
     * <p>The declared type configures the agent operator as in {@link
     * #toDataStream(TypeInformation)}.
     *
     * @param typeInformation the declared type of the agent's output elements.
     * @param <T> the declared output element type.
     * @return Table containing the agent's output, typed as {@code T}.
     */
    <T> Table toTable(TypeInformation<T> typeInformation);

    /**
     * Get output Table of agent execution, typed as {@code T}, deriving the {@link TypeInformation}
     * from the given output class.
     *
     * <p>Convenience overload for the common case. Prefer {@link #toTable(TypeInformation)} for
     * generic or custom types that a {@link Class} cannot express.
     *
     * @param outputType the declared class of the agent's output elements.
     * @param <T> the declared output element type.
     * @return Table containing the agent's output, typed as {@code T}.
     */
    default <T> Table toTable(Class<T> outputType) {
        return toTable(TypeInformation.of(outputType));
    }
}
