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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.agents.ReActLoopBudget;
import org.apache.flink.agents.api.agents.ReActLoopBudgetOptions;
import org.apache.flink.agents.api.configuration.ConfigOption;
import org.apache.flink.agents.api.configuration.DurationUtils;
import org.apache.flink.agents.api.memory.ShortTermMemoryOptions;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.contextmanagement.ContextManager;
import org.apache.flink.agents.runtime.operator.ActionExecutionOperatorFactory;
import org.apache.flink.agents.runtime.operator.planupdate.ExternalCoordinationSupport;
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.core.execution.CheckpointingMode;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.KeyedStream;
import org.apache.flink.streaming.api.datastream.SingleOutputStreamOperator;
import org.apache.flink.streaming.api.environment.CheckpointConfig;
import org.apache.flink.streaming.api.typeinfo.python.PickledByteArrayTypeInfo;
import org.apache.flink.types.Row;
import org.apache.flink.util.StringUtils;

import javax.annotation.Nullable;

import java.time.Duration;

import static org.apache.flink.util.Preconditions.checkArgument;

/** A utility class that bridges Flink DataStream/SQL with the Flink Agents agent. */
public class CompileUtils {

    private static final int PYTHON_KEY_FIELD_INDEX = 0;
    private static final int PYTHON_VALUE_FIELD_INDEX = 1;
    private static final String DEFAULT_OPERATOR_NAME = "action-execute-operator";

    // ============================ invoke by python ====================================
    /**
     * Connects a Python agent with an optional declared output type.
     *
     * @param outputType The declared output type, or {@code null} for the default pickle-byte
     *     output. When omitted, {@code OUT} must be {@code byte[]}. An explicitly declared {@code
     *     byte[]} type emits the payload's bytes rather than pickle bytes.
     * @param uid The operator UID, or {@code null} to leave it unset.
     */
    public static <OUT> DataStream<OUT> connectToAgent(
            KeyedStream<Row, Row> inputDataStream,
            String agentPlanJson,
            @Nullable TypeInformation<OUT> outputType,
            @Nullable String uid)
            throws JsonProcessingException {
        return connectToAgent(inputDataStream, agentPlanJson, outputType, uid, false);
    }

    /** PyFlink resolves this signature by reflection using boxed argument types. */
    @SuppressWarnings("unchecked")
    public static <OUT> DataStream<OUT> connectToAgent(
            KeyedStream<Row, Row> inputDataStream,
            String agentPlanJson,
            @Nullable TypeInformation<OUT> outputType,
            @Nullable String uid,
            Boolean planUpdatesEnabled)
            throws JsonProcessingException {
        TypeInformation<?> inputType = inputDataStream.getType();
        checkArgument(
                isPickledPythonFieldType(inputType, PYTHON_VALUE_FIELD_INDEX),
                "Flink Agents only supports PyFlink input values serialized with "
                        + "PickledByteArrayTypeInfo. Convert raw byte-array inputs with a Python "
                        + "operator using the default pickle output type before connecting them "
                        + "to Flink Agents, but got %s",
                inputType);

        TypeInformation<OUT> streamOutputType =
                outputType == null
                        ? (TypeInformation<OUT>) TypeInformation.of(byte[].class)
                        : outputType;

        // deserialize agent plan json.
        AgentPlan agentPlan = new ObjectMapper().readValue(agentPlanJson, AgentPlan.class);
        return connectToAgent(
                inputDataStream,
                agentPlan,
                streamOutputType,
                false,
                isPickledPythonFieldType(inputDataStream.getKeyType(), PYTHON_KEY_FIELD_INDEX),
                uid,
                outputType,
                planUpdatesEnabled);
    }

    // ============================ invoke by java ====================================
    public static <IN, K> DataStream<Object> connectToAgent(
            DataStream<IN> inputStream, KeySelector<IN, K> keySelector, AgentPlan agentPlan) {
        return connectToAgent(inputStream.keyBy(keySelector), agentPlan, null);
    }

    public static <IN, K> DataStream<Object> connectToAgent(
            KeyedStream<IN, K> keyedInputStream, AgentPlan agentPlan) {
        return connectToAgent(keyedInputStream, agentPlan, null);
    }

    /**
     * Same as {@link #connectToAgent(DataStream, KeySelector, AgentPlan)}, with a stable UID on the
     * agent operator.
     *
     * @param uid The operator UID, or {@code null} to leave it unset.
     */
    public static <IN, K> DataStream<Object> connectToAgent(
            DataStream<IN> inputStream,
            KeySelector<IN, K> keySelector,
            AgentPlan agentPlan,
            @Nullable String uid) {
        return connectToAgent(inputStream.keyBy(keySelector), agentPlan, uid);
    }

    /**
     * Same as {@link #connectToAgent(KeyedStream, AgentPlan)}, with a stable UID on the agent
     * operator.
     *
     * @param uid The operator UID, or {@code null} to leave it unset.
     */
    public static <IN, K> DataStream<Object> connectToAgent(
            KeyedStream<IN, K> keyedInputStream, AgentPlan agentPlan, @Nullable String uid) {
        return connectToAgent(keyedInputStream, agentPlan, TypeInformation.of(Object.class), uid);
    }

    /** Connects a keyed Java stream with an explicit agent output type. */
    public static <IN, K, OUT> DataStream<OUT> connectToAgent(
            KeyedStream<IN, K> keyedInputStream,
            AgentPlan agentPlan,
            TypeInformation<OUT> outputType,
            @Nullable String uid) {
        return connectToAgent(keyedInputStream, agentPlan, outputType, uid, false);
    }

    /** Connects a Java stream with the plan update policy of this operator. */
    public static <IN, K, OUT> DataStream<OUT> connectToAgent(
            KeyedStream<IN, K> keyedInputStream,
            AgentPlan agentPlan,
            TypeInformation<OUT> outputType,
            @Nullable String uid,
            boolean planUpdatesEnabled) {
        return connectToAgent(
                keyedInputStream,
                agentPlan,
                outputType,
                true,
                false,
                uid,
                null,
                planUpdatesEnabled);
    }

    /**
     * Rejects an empty or whitespace-only operator UID. A {@code null} UID means "not set" and is
     * accepted.
     *
     * @throws IllegalArgumentException if the UID is non-null and blank.
     */
    public static void validateOperatorUid(@Nullable String uid) {
        if (uid != null && StringUtils.isNullOrWhitespaceOnly(uid)) {
            throw new IllegalArgumentException(
                    "The agent operator UID must not be empty or blank.");
        }
    }

    // ============================ basic ====================================
    /**
     * Connects the given KeyedStream to the Flink Agents agent.
     *
     * <p>This method accepts a keyed DataStream and applies the specified agent plan to it. The
     * source of the input stream determines the data format: Java streams provide Objects, while
     * Python streams use serialized byte arrays.
     *
     * @param keyedInputStream The input keyed DataStream.
     * @param agentPlan The agent plan to be executed.
     * @param inputIsJava A flag indicating whether the input stream originates from Java. - If
     *     true, input and output types are Java Objects. - If false, input and output types are
     *     byte[].
     * @param uid The UID to set on the agent operator, or {@code null} to leave it unset so Flink
     *     generates the operator ID from the topology.
     * @param <K> The type of the key used in the keyed DataStream.
     * @param <IN> The type of the input data (Object or byte[]).
     * @param <OUT> The type of the output data (Object or byte[]).
     * @return The processed DataStream as the result of the agent.
     */
    private static <K, IN, OUT> DataStream<OUT> connectToAgent(
            KeyedStream<IN, K> keyedInputStream,
            AgentPlan agentPlan,
            TypeInformation<OUT> outTypeInformation,
            boolean inputIsJava,
            boolean pythonKeyIsPickled,
            @Nullable String uid,
            @Nullable TypeInformation<?> pythonOutputType,
            boolean planUpdatesEnabled) {
        validateOperatorUid(uid);
        // Java plans and Python plan JSON both reach this method before the operator exists.
        validateExecutionOptions(agentPlan.getConfig());
        String agentName = agentPlan.getAgentName();
        String operatorName =
                StringUtils.isNullOrWhitespaceOnly(agentName) ? DEFAULT_OPERATOR_NAME : agentName;
        if (planUpdatesEnabled) {
            checkArgument(uid != null, "Plan updates require a stable operator UID.");
            final CheckpointConfig checkpoints =
                    keyedInputStream.getExecutionEnvironment().getCheckpointConfig();
            checkArgument(
                    ExternalCoordinationSupport.isAvailable(),
                    "AgentPlan updates require Flink with external operator coordination and a matching Flink Agents distribution.");
            checkArgument(
                    checkpoints.isCheckpointingEnabled()
                            && checkpoints.getCheckpointingConsistencyMode()
                                    == CheckpointingMode.EXACTLY_ONCE
                            && !checkpoints.isUnalignedCheckpointsEnabled()
                            && checkpoints.getMaxConcurrentCheckpoints() == 1,
                    "Plan updates require aligned exactly-once checkpointing with one concurrent checkpoint.");
        }
        SingleOutputStreamOperator<OUT> agentStream =
                keyedInputStream
                        .transform(
                                operatorName,
                                outTypeInformation,
                                new ActionExecutionOperatorFactory<>(
                                        agentPlan,
                                        inputIsJava,
                                        pythonKeyIsPickled,
                                        pythonOutputType,
                                        planUpdatesEnabled))
                        .setParallelism(keyedInputStream.getParallelism());
        if (uid != null) {
            agentStream.uid(uid);
        }
        return agentStream;
    }

    /** Returns whether a PyFlink Row field uses its default pickle representation. */
    @VisibleForTesting
    static boolean isPickledPythonFieldType(TypeInformation<?> typeInformation, int fieldIndex) {
        checkArgument(fieldIndex >= 0, "Field index must not be negative, but got %s", fieldIndex);
        checkArgument(
                typeInformation instanceof RowTypeInfo,
                "Expected PyFlink type to be a RowTypeInfo, but got %s",
                typeInformation);
        RowTypeInfo rowType = (RowTypeInfo) typeInformation;
        int expectedArity = fieldIndex + 1;
        checkArgument(
                rowType.getArity() == expectedArity,
                "Expected PyFlink type to contain %s fields, but got arity %s",
                expectedArity,
                rowType.getArity());
        TypeInformation<?> fieldType = rowType.getTypeAt(fieldIndex);
        return fieldType instanceof PickledByteArrayTypeInfo;
    }

    private static void validateExecutionOptions(AgentConfiguration config) {
        ReActLoopBudget.builder()
                .maxTurns(config.get(ReActLoopBudgetOptions.LOOP_MAX_TURNS))
                .maxTime(config.get(ReActLoopBudgetOptions.LOOP_MAX_TIME))
                .maxTokens(config.get(ReActLoopBudgetOptions.LOOP_MAX_TOKENS))
                .mode(config.get(ReActLoopBudgetOptions.LOOP_BUDGET_MODE))
                .build();

        Duration retry = config.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL);
        if (DurationUtils.isPositive(retry)) {
            checkedMillis(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL, retry);
        }

        Duration ttl = config.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL);
        if (DurationUtils.isPositive(ttl)
                && checkedMillis(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL, ttl) == 0) {
            throw new IllegalArgumentException(
                    ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL.getKey()
                            + " must be greater than 0 ms after conversion to milliseconds,"
                            + " or zero or negative to disable TTL, got "
                            + DurationUtils.format(ttl));
        }

        // Reading the agent's default context management policy applies its rules, so a value
        // that is out of range fails the submission, not the first chat request.
        ContextManager.defaultPolicy(config);
    }

    private static long checkedMillis(ConfigOption<Duration> option, Duration duration) {
        try {
            return duration.toMillis();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(
                    option.getKey()
                            + " overflows when converted to milliseconds, got "
                            + DurationUtils.format(duration),
                    e);
        }
    }
}
