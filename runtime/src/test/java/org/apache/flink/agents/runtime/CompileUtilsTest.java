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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementOptions;
import org.apache.flink.agents.api.configuration.AgentConfigOptions;
import org.apache.flink.agents.api.configuration.DurationUtils;
import org.apache.flink.agents.api.memory.ShortTermMemoryOptions;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.runtime.async.ContinuationActionExecutor;
import org.apache.flink.agents.runtime.operator.ActionExecutionOperatorTest;
import org.apache.flink.api.common.RuntimeExecutionMode;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.connector.source.Boundedness;
import org.apache.flink.api.connector.source.lib.NumberSequenceSource;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.ExecutionOptions;
import org.apache.flink.configuration.RestartStrategyOptions;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.DataStreamSource;
import org.apache.flink.streaming.api.datastream.KeyedStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.typeinfo.python.PickledByteArrayTypeInfo;
import org.apache.flink.types.Row;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** Tests for {@link CompileUtils}. */
public class CompileUtilsTest {

    private static final Long TEST_SEQUENCE_START = 0L;
    private static final Long TEST_SEQUENCE_END = 100L;
    private static final Long TEST_SEQUENCE_REPEAT = 3L;
    // Agent logic: x -> (x + 1) * 2
    private static final AgentPlan TEST_AGENT_PLAN =
            ActionExecutionOperatorTest.TestAgent.getAgentPlan(false);
    private static List<Long> testSequence;

    @BeforeAll
    static void setup() {
        TEST_AGENT_PLAN
                .getConfig()
                .set(AgentConfigOptions.TRACE_LOG_TARGETS, Collections.emptyList());
        testSequence = getTestSequence();
        testSequence.sort(Long::compareTo);
    }

    @Test
    void testJavaNoKeyedStreamConnectToAgent() throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();

        DataStreamSource<Long> inputStream = env.fromData(testSequence);
        DataStream<Object> agentOutputStream =
                CompileUtils.connectToAgent(
                        inputStream,
                        new KeySelector<Long, Long>() {

                            @Override
                            public Long getKey(Long value) throws Exception {
                                return value;
                            }
                        },
                        TEST_AGENT_PLAN);
        DataStream<Long> resultStream = agentOutputStream.map(x -> (long) x + 1);

        List<Long> resultList = new ArrayList<>();
        try (CloseableIterator<Long> iterator = resultStream.executeAndCollect()) {
            iterator.forEachRemaining(resultList::add);
        }
        resultList.sort(Long::compareTo);

        checkResult(resultList);
    }

    @Test
    void testJavaKeyedStreamConnectToAgent() throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();

        KeyedStream<Long, Long> keyedInputStream = env.fromData(testSequence).keyBy(x -> x);
        DataStream<Object> workflowOutputStream =
                CompileUtils.connectToAgent(keyedInputStream, TEST_AGENT_PLAN);
        DataStream<Long> resultStream = workflowOutputStream.map(x -> (long) x + 1);

        List<Long> resultList = new ArrayList<>();
        try (CloseableIterator<Long> iterator = resultStream.executeAndCollect()) {
            iterator.forEachRemaining(resultList::add);
        }
        resultList.sort(Long::compareTo);

        checkResult(resultList);
    }

    @Test
    void connectToAgentWithUidSetsUidOnAgentTransformation() {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        KeyedStream<Long, Long> keyedInputStream = env.fromData(testSequence).keyBy(x -> x);

        DataStream<Object> withUid =
                CompileUtils.connectToAgent(keyedInputStream, TEST_AGENT_PLAN, "agent-uid");
        DataStream<Object> withoutUid =
                CompileUtils.connectToAgent(keyedInputStream, TEST_AGENT_PLAN);
        DataStream<Object> nullUid =
                CompileUtils.connectToAgent(keyedInputStream, TEST_AGENT_PLAN, null);

        assertThat(withUid.getTransformation().getUid()).isEqualTo("agent-uid");
        assertThat(withoutUid.getTransformation().getUid()).isNull();
        assertThat(nullUid.getTransformation().getUid()).isNull();
    }

    @Test
    void onlyEnabledOperatorsRequireExternalCoordination() throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        KeyedStream<Long, Long> javaInput = env.fromData(1L).keyBy(value -> value);
        KeyedStream<Row, Row> pythonInput = pickledPythonInput(env);
        String json = new ObjectMapper().writeValueAsString(TEST_AGENT_PLAN);

        assertThat(CompileUtils.connectToAgent(javaInput, TEST_AGENT_PLAN, "disabled")).isNotNull();
        assertThat(CompileUtils.connectToAgent(pythonInput, json, null, null)).isNotNull();
        assertThatThrownBy(() -> CompileUtils.connectToAgent(pythonInput, json, null, null, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stable operator UID");

        assertThatThrownBy(
                        () ->
                                CompileUtils.connectToAgent(
                                        javaInput,
                                        TEST_AGENT_PLAN,
                                        TypeInformation.of(Object.class),
                                        "enable/plan+updates",
                                        true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("matching Flink Agents distribution");
        assertThatThrownBy(
                        () ->
                                CompileUtils.connectToAgent(
                                        pythonInput, json, null, "enable/plan+updates", true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("matching Flink Agents distribution");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "   "})
    void connectToAgentRejectsBlankUid(String uid) {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        KeyedStream<Long, Long> keyedInputStream = env.fromData(testSequence).keyBy(x -> x);

        assertThatThrownBy(
                        () -> CompileUtils.connectToAgent(keyedInputStream, TEST_AGENT_PLAN, uid))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be empty or blank");
    }

    @ParameterizedTest
    @ValueSource(strings = {"model.retry-wait-interval", "short-term-memory.state-ttl"})
    void connectToAgentRejectsMillisecondOverflow(String key) throws Exception {
        AgentPlan plan = planWithExecutionDurations("1 s", "1 ms");
        plan.getConfig().getConfData().put(key, "9223372036854775807 s");
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        KeyedStream<Long, Long> keyed = env.fromData(1L).keyBy(value -> value);
        assertThatThrownBy(() -> CompileUtils.connectToAgent(keyed, plan))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key)
                .hasMessageContaining("overflows when converted to milliseconds")
                .hasCauseInstanceOf(ArithmeticException.class);
        String json = new ObjectMapper().writeValueAsString(plan);
        KeyedStream<Row, Row> pythonInput = pickledPythonInput();
        assertThatThrownBy(() -> CompileUtils.connectToAgent(pythonInput, json, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key)
                .hasMessageContaining("overflows when converted to milliseconds");
    }

    @Test
    void connectToAgentRejectsTtlThatTruncatesToZero() {
        AgentPlan plan = planWithExecutionDurations("1 s", "500 us");
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        KeyedStream<Long, Long> keyed = env.fromData(1L).keyBy(value -> value);

        assertThatThrownBy(() -> CompileUtils.connectToAgent(keyed, plan))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("short-term-memory.state-ttl")
                .hasMessageContaining("500 us");
    }

    @Test
    void connectToAgentAcceptsTruncatedRetryAndTtl() {
        AgentPlan plan = planWithExecutionDurations("1500 us", "1500 us");
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        KeyedStream<Long, Long> keyed = env.fromData(1L).keyBy(value -> value);

        assertThat(CompileUtils.connectToAgent(keyed, plan).getTransformation()).isNotNull();
    }

    @Test
    void connectToAgentPythonJsonRejectsTtlThatTruncatesToZero() throws Exception {
        String json =
                new ObjectMapper().writeValueAsString(planWithExecutionDurations("500 us", "1 us"));
        KeyedStream<Row, Row> input = pickledPythonInput();

        assertThatThrownBy(() -> CompileUtils.connectToAgent(input, json, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("short-term-memory.state-ttl")
                .hasMessageContaining("greater than 0 ms");
    }

    @Test
    void connectToAgentPythonJsonAcceptsTruncatedTtl() throws Exception {
        String json =
                new ObjectMapper()
                        .writeValueAsString(planWithExecutionDurations("500 us", "1500 us"));
        KeyedStream<Row, Row> input = pickledPythonInput();

        assertThat(CompileUtils.connectToAgent(input, json, null, null)).isNotNull();
    }

    @ParameterizedTest
    @CsvSource({
        "max-turns,0", "max-turns,-1", "max-tokens,0", "max-tokens,-1",
        "max-time,0 ms", "max-time,-1 ms", "max-time,1 us", "mode,unknown"
    })
    void rejectsInvalidBudgetDefaultsBeforeConnectingJavaOrPython(String option, String value)
            throws Exception {
        AgentConfiguration config =
                new AgentConfiguration(Map.of("react-loop.budget." + option, value));
        AgentPlan plan =
                new AgentPlan(
                        TEST_AGENT_PLAN.getActions(),
                        TEST_AGENT_PLAN.getResourceProviders(),
                        config);
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        assertThatThrownBy(() -> CompileUtils.connectToAgent(env.fromData(1L).keyBy(v -> v), plan))
                .isInstanceOf(IllegalArgumentException.class);
        String json = new ObjectMapper().writeValueAsString(plan);
        KeyedStream<Row, Row> input = pickledPythonInput();
        assertThatThrownBy(() -> CompileUtils.connectToAgent(input, json, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsBudgetDefaultsBeforeConnectingJavaOrPython() throws Exception {
        AgentConfiguration config =
                new AgentConfiguration(
                        Map.of(
                                "react-loop.budget.max-turns",
                                "2",
                                "react-loop.budget.max-tokens",
                                "20",
                                "react-loop.budget.max-time",
                                "60 s",
                                "react-loop.budget.mode",
                                "hard"));
        AgentPlan plan =
                new AgentPlan(
                        TEST_AGENT_PLAN.getActions(),
                        TEST_AGENT_PLAN.getResourceProviders(),
                        config);
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        assertThat(CompileUtils.connectToAgent(env.fromData(1L).keyBy(v -> v), plan)).isNotNull();
        assertThat(
                        CompileUtils.connectToAgent(
                                pickledPythonInput(),
                                new ObjectMapper().writeValueAsString(plan),
                                null,
                                null))
                .isNotNull();
    }

    @Test
    void connectToAgentRejectsAContextManagementOptionOutOfRange() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(ContextManagementOptions.TOOL_RESULTS_MAX_CHARS, 10);
        String json =
                new ObjectMapper()
                        .writeValueAsString(
                                new AgentPlan(new HashMap<>(), new HashMap<>(), config));
        KeyedStream<Row, Row> input = pickledPythonInput();

        // The agent's default policy is checked when the job is submitted.
        assertThatThrownBy(() -> CompileUtils.connectToAgent(input, json, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("context-management.tool-results.max-chars")
                .hasMessageContaining("at least 100");
    }

    /**
     * A pickled key and value, with the key type declared. The shared helper leaves the key type
     * generic, which the JSON overload rejects only after the plan parses.
     */
    private static KeyedStream<Row, Row> pickledPythonInput() {
        return pickledPythonInput(StreamExecutionEnvironment.getExecutionEnvironment());
    }

    private static KeyedStream<Row, Row> pickledPythonInput(StreamExecutionEnvironment env) {
        TypeInformation<Row> inputType =
                Types.ROW(
                        PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO,
                        PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO);
        TypeInformation<Row> keyType =
                Types.ROW(PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO);
        Row input = Row.of(new byte[0], new byte[0]);
        return env.fromData(Collections.singletonList(input), inputType)
                .keyBy(value -> Row.of(value.getField(0)), keyType);
    }

    private static AgentPlan planWithExecutionDurations(String retry, String ttl) {
        AgentConfiguration config = new AgentConfiguration();
        config.set(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL, DurationUtils.parse(retry));
        config.set(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL, DurationUtils.parse(ttl));
        return new AgentPlan(new HashMap<>(), new HashMap<>(), config);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(60)
    void processesEveryKeyWithDefaultBatchStateBackend(boolean parallel) throws Exception {
        assertThat(
                        executeBatch(
                                configureExecution(
                                        ActionExecutionOperatorTest.TestAgent.getAgentPlan(false),
                                        parallel),
                                List.of(0L, 1L, 2L, 3L, 4L)))
                .containsExactly(2L, 4L, 6L, 8L, 10L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(60)
    void processesEveryKeyWhenAutomaticModeSelectsBatchExecution(boolean parallel)
            throws Exception {
        assertThat(
                        executeBounded(
                                configureExecution(
                                        ActionExecutionOperatorTest.TestAgent.getAgentPlan(false),
                                        parallel),
                                List.of(0L, 1L, 2L, 3L, 4L),
                                RuntimeExecutionMode.AUTOMATIC))
                .containsExactly(2L, 4L, 6L, 8L, 10L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(60)
    void processesAsyncActionsWithDefaultBatchStateBackend(boolean parallel) throws Exception {
        assertThat(
                        executeBatch(
                                configureExecution(
                                        ActionExecutionOperatorTest.TestAgent.getAsyncAgentPlan(
                                                false),
                                        parallel),
                                List.of(1L, 2L, 3L)))
                .containsExactly(20L, 40L, 60L);
    }

    private static AgentPlan configureExecution(AgentPlan plan, boolean parallel) {
        // These variants specifically exercise the serial and lock-based parallel engines.
        assumeFalse(ContinuationActionExecutor.isContinuationSupported());
        plan.getConfig().set(AgentExecutionOptions.PARALLEL_EXECUTION_ENABLED, parallel);
        plan.getConfig().set(AgentConfigOptions.TRACE_LOG_TARGETS, Collections.emptyList());
        return plan;
    }

    private static List<Long> executeBatch(AgentPlan agentPlan, List<Long> input) throws Exception {
        return executeBounded(agentPlan, input, RuntimeExecutionMode.BATCH);
    }

    private static List<Long> executeBounded(
            AgentPlan agentPlan, List<Long> input, RuntimeExecutionMode runtimeMode)
            throws Exception {
        Configuration conf = new Configuration();
        conf.set(ExecutionOptions.RUNTIME_MODE, runtimeMode);
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment(conf);
        env.setParallelism(1);
        KeyedStream<Long, Long> keyedInputStream = env.fromData(input).keyBy(value -> value);
        DataStream<Object> output = CompileUtils.connectToAgent(keyedInputStream, agentPlan);

        List<Long> results = new ArrayList<>();
        try (CloseableIterator<Object> iterator = output.executeAndCollect()) {
            iterator.forEachRemaining(value -> results.add((Long) value));
        }
        results.sort(Long::compareTo);
        return results;
    }

    @ParameterizedTest
    @CsvSource({"AUTOMATIC, false", "AUTOMATIC, true", "BATCH, true"})
    @Timeout(60)
    void processesAllKeysWhenBatchModeIsResolvedAtRuntime(
            RuntimeExecutionMode mode, boolean configureAfterConnecting) throws Exception {
        Configuration conf = new Configuration();
        conf.set(RestartStrategyOptions.RESTART_STRATEGY, "none");
        conf.set(
                ExecutionOptions.RUNTIME_MODE,
                configureAfterConnecting ? RuntimeExecutionMode.STREAMING : mode);
        try (StreamExecutionEnvironment env =
                StreamExecutionEnvironment.getExecutionEnvironment(conf)) {
            env.setParallelism(1);
            DataStream<Object> output =
                    CompileUtils.connectToAgent(
                            env.fromData(0L, 1L, 2L, 3L, 4L).keyBy(value -> value),
                            TEST_AGENT_PLAN);
            if (configureAfterConnecting) {
                env.setRuntimeMode(mode);
            }

            // Resolve the backend at execution time, including configuration changes after
            // connectToAgent has built the pipeline.
            List<Object> results = new ArrayList<>();
            try (CloseableIterator<Object> iterator = output.executeAndCollect()) {
                iterator.forEachRemaining(results::add);
            }
            assertThat(results).containsExactlyInAnyOrder(2L, 4L, 6L, 8L, 10L);
        }
    }

    @ParameterizedTest
    @EnumSource(RuntimeExecutionMode.class)
    @Timeout(60)
    void processesAllKeysWithCompatibleStateBackend(RuntimeExecutionMode mode) throws Exception {
        Configuration conf = new Configuration();
        conf.set(ExecutionOptions.RUNTIME_MODE, mode);
        conf.set(RestartStrategyOptions.RESTART_STRATEGY, "none");
        // In STREAMING mode the default option must remain harmless. In batch execution,
        // disabling the batch-specific backend must preserve pending work across key switches.
        conf.set(ExecutionOptions.USE_BATCH_STATE_BACKEND, mode == RuntimeExecutionMode.STREAMING);
        try (StreamExecutionEnvironment env =
                StreamExecutionEnvironment.getExecutionEnvironment(conf)) {
            env.setParallelism(1);
            DataStream<Object> output =
                    CompileUtils.connectToAgent(
                            env.fromData(0L, 1L, 2L, 3L, 4L).keyBy(value -> value),
                            TEST_AGENT_PLAN);
            List<Object> results = new ArrayList<>();
            try (CloseableIterator<Object> iterator = output.executeAndCollect()) {
                iterator.forEachRemaining(results::add);
            }
            assertThat(results).containsExactlyInAnyOrder(2L, 4L, 6L, 8L, 10L);
        }
    }

    @Test
    @Timeout(60)
    void allowsAutomaticModeWithUnboundedSource() throws Exception {
        Configuration conf = new Configuration();
        conf.set(ExecutionOptions.RUNTIME_MODE, RuntimeExecutionMode.AUTOMATIC);
        conf.set(RestartStrategyOptions.RESTART_STRATEGY, "none");
        try (StreamExecutionEnvironment env =
                StreamExecutionEnvironment.getExecutionEnvironment(conf)) {
            env.setParallelism(1);
            DataStream<Object> output =
                    CompileUtils.connectToAgent(
                            env.fromSource(
                                            new UnboundedSequenceSource(),
                                            WatermarkStrategy.noWatermarks(),
                                            "unbounded-input")
                                    .keyBy(value -> value),
                            TEST_AGENT_PLAN);
            List<Object> results = new ArrayList<>();
            try (CloseableIterator<Object> iterator = output.executeAndCollect()) {
                iterator.forEachRemaining(results::add);
            }
            assertThat(results).containsExactlyInAnyOrder(2L, 4L, 6L, 8L, 10L);
        }
    }

    private static class UnboundedSequenceSource extends NumberSequenceSource {
        UnboundedSequenceSource() {
            super(0, 4);
        }

        @Override
        public Boundedness getBoundedness() {
            // Report unbounded input to exercise AUTOMATIC's streaming selection, but finish
            // after five records so the test can verify every result without cancelling the job.
            return Boundedness.CONTINUOUS_UNBOUNDED;
        }
    }

    @Test
    void detectsPickledAndExplicitByteArrayPythonKeyTypes() {
        assertThat(
                        CompileUtils.isPickledPythonFieldType(
                                Types.ROW(PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO),
                                0))
                .isTrue();
        assertThat(
                        CompileUtils.isPickledPythonFieldType(
                                Types.ROW(Types.PRIMITIVE_ARRAY(Types.BYTE)), 0))
                .isFalse();
    }

    @Test
    void detectsPickledAndNonPickledPythonValueTypes() {
        assertThat(
                        CompileUtils.isPickledPythonFieldType(
                                Types.ROW(
                                        PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO,
                                        PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO),
                                1))
                .isTrue();
        assertThat(
                        CompileUtils.isPickledPythonFieldType(
                                Types.ROW(
                                        PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO,
                                        Types.PRIMITIVE_ARRAY(Types.BYTE)),
                                1))
                .isFalse();
        assertThat(
                        CompileUtils.isPickledPythonFieldType(
                                Types.ROW(
                                        PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO,
                                        Types.STRING),
                                1))
                .isFalse();
    }

    @Test
    void rejectsRawByteArrayPythonInput() throws Exception {
        KeyedStream<Row, Row> inputDataStream =
                createPythonInputStream(Types.PRIMITIVE_ARRAY(Types.BYTE));

        String planJson = new ObjectMapper().writeValueAsString(TEST_AGENT_PLAN);
        assertThatThrownBy(() -> CompileUtils.connectToAgent(inputDataStream, planJson, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("only supports PyFlink input values")
                .hasMessageContaining("raw byte-array");
    }

    @Test
    void acceptsPickledPythonInput() throws Exception {
        KeyedStream<Row, Row> inputDataStream =
                createPythonInputStream(PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO);

        String planJson = new ObjectMapper().writeValueAsString(TEST_AGENT_PLAN);
        DataStream<byte[]> output =
                CompileUtils.connectToAgent(inputDataStream, planJson, null, null);

        assertThat(output.getType()).isEqualTo(Types.PRIMITIVE_ARRAY(Types.BYTE));
        assertThat(output.getTransformation().getInputs())
                .containsExactly(inputDataStream.getTransformation());
    }

    @Test
    void pythonOutputDeclarationSetsOperatorTypeAndUid() throws Exception {
        KeyedStream<Row, Row> input = pickledPythonInput();
        String planJson = new ObjectMapper().writeValueAsString(TEST_AGENT_PLAN);
        DataStream<Integer> output =
                CompileUtils.connectToAgent(input, planJson, Types.INT, "typed-agent");

        assertThat(output.getType()).isEqualTo(Types.INT);
        assertThat(output.getTransformation().getUid()).isEqualTo("typed-agent");
        assertThat(output.getTransformation().getInputs())
                .containsExactly(input.getTransformation());
    }

    @Test
    void rejectsMalformedPythonInputType() {
        assertThatThrownBy(
                        () ->
                                CompileUtils.isPickledPythonFieldType(
                                        Types.ROW(
                                                PickledByteArrayTypeInfo
                                                        .PICKLED_BYTE_ARRAY_TYPE_INFO),
                                        1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("contain 2 fields");
    }

    @Test
    void testAgentNameUsedAsOperatorName() {
        AgentPlan namedAgentPlan =
                new AgentPlan(
                        TEST_AGENT_PLAN.getActions(),
                        TEST_AGENT_PLAN.getResourceProviders(),
                        TEST_AGENT_PLAN.getConfig(),
                        "test-agent");

        assertThat(compileOperatorName(namedAgentPlan)).isEqualTo("test-agent");
    }

    @Test
    void testMissingAgentNameUsesDefaultOperatorName() {
        assertThat(compileOperatorName(TEST_AGENT_PLAN)).isEqualTo("action-execute-operator");
    }

    private static KeyedStream<Row, Row> createPythonInputStream(TypeInformation<?> valueType) {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        TypeInformation<Row> inputType =
                Types.ROW(PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO, valueType);
        Row input = Row.of(new byte[0], new byte[0]);
        return env.fromData(Collections.singletonList(input), inputType)
                .keyBy(
                        value -> Row.of(value.getField(0)),
                        Types.ROW(PickledByteArrayTypeInfo.PICKLED_BYTE_ARRAY_TYPE_INFO));
    }

    private static List<Long> getTestSequence() {
        List<Long> testSequence = new ArrayList<>();
        for (int i = 0; i < TEST_SEQUENCE_REPEAT; i++) {
            for (long j = TEST_SEQUENCE_START; j <= TEST_SEQUENCE_END; j++) {
                testSequence.add(j);
            }
        }
        return testSequence;
    }

    private static String compileOperatorName(AgentPlan agentPlan) {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        KeyedStream<Long, Long> keyedInputStream = env.fromData(1L).keyBy(value -> value);
        return CompileUtils.connectToAgent(keyedInputStream, agentPlan)
                .getTransformation()
                .getName();
    }

    private static void checkResult(List<Long> resultList) {
        List<Long> expectedResultList =
                testSequence.stream().map(x -> (x + 1) * 2 + 1).collect(Collectors.toList());

        assertThat(resultList).isEqualTo(expectedResultList);
    }
}
