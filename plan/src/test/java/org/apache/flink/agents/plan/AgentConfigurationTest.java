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

package org.apache.flink.agents.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.agents.AgentExecutionOptions.ConditionEvaluationFailureStrategy;
import org.apache.flink.agents.api.configuration.AllowedValues;
import org.apache.flink.agents.api.configuration.ConfigOption;
import org.apache.flink.agents.api.configuration.DurationUtils;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.logger.LoggerType;
import org.apache.flink.agents.api.logger.TraceLogLevel;
import org.apache.flink.agents.api.logger.TraceLogOptions;
import org.apache.flink.agents.api.logger.TraceLogTarget;
import org.apache.flink.agents.api.memory.ShortTermMemoryOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class AgentConfigurationTest {
    @Test
    void genericEnumSurvivesJsonRoundTrip() throws Exception {
        var modeOption =
                ConfigOption.builder("custom.mode", ConditionEvaluationFailureStrategy.class)
                        .build();
        var mapper = new ObjectMapper();
        var config = new AgentConfiguration();
        config.set(modeOption, ConditionEvaluationFailureStrategy.FAIL);
        var restored =
                new AgentConfiguration(
                        mapper.readValue(
                                mapper.writeValueAsString(config.getConfData()), Map.class));
        assertThat(restored.get(modeOption)).isEqualTo(ConditionEvaluationFailureStrategy.FAIL);
    }

    @Test
    void getReadsDefaultAndExplicitValuesForPrimitiveDeclarations() {
        ConfigOption<Integer> count =
                ConfigOption.builder("count", int.class).defaultValue(3).build();
        ConfigOption<Boolean> enabled = ConfigOption.builder("enabled", boolean.class).build();
        AgentConfiguration config = new AgentConfiguration();

        assertEquals(int.class, count.getType());
        assertEquals(3, config.get(count));

        config.set(count, 4);
        assertEquals(4, config.get(count));

        config.set(enabled, false);
        assertFalse(config.get(enabled));
        config.setString("enabled", "true");
        assertTrue(config.get(enabled));
    }

    @Test
    void getConvertsStringsBeforeCheckingPrimitiveConstraints() {
        ConfigOption<Long> limit =
                ConfigOption.builder("limit", long.class)
                        .constraint(NumericRange.atLeast(1L))
                        .build();
        AgentConfiguration config = new AgentConfiguration();
        config.setString("limit", "42");
        assertEquals(42L, config.get(limit));

        config.setString("limit", "0");
        assertThatThrownBy(() -> config.get(limit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit")
                .hasMessageContaining("below minimum");
    }

    @Test
    void primitiveDeclarationValidatesDefaultAgainstConstraint() {
        ConfigOption.Builder<Long> builder =
                ConfigOption.builder("count", long.class).constraint(NumericRange.atLeast(1L));
        assertEquals(1L, new AgentConfiguration().get(builder.defaultValue(1L).build()));
        assertThrows(IllegalArgumentException.class, () -> builder.defaultValue(0L).build());
    }

    @Test
    void getChecksEnumSubsetAfterParsing() {
        ConfigOption<LoggerType> option =
                ConfigOption.builder("logger", LoggerType.class)
                        .constraint(new AllowedValues<>(Set.of(LoggerType.FILE)))
                        .build();
        AgentConfiguration config = new AgentConfiguration();
        config.setString("logger", "file");
        assertEquals(LoggerType.FILE, config.get(option));
        config.setString("logger", "slf4j");
        assertTrue(
                assertThrows(IllegalArgumentException.class, () -> config.get(option))
                        .getMessage()
                        .contains("expected one of [FILE]"));
    }

    @Test
    void getValidatesConvertedAndAbsentValues() {
        ConfigOption<Integer> count =
                ConfigOption.builder("count", Integer.class)
                        .constraint(NumericRange.closed(1, 3))
                        .defaultValue(1)
                        .build();
        ConfigOption<Integer> choice =
                ConfigOption.builder("choice", Integer.class)
                        .constraint(new AllowedValues<>(Set.of(1, 3)))
                        .required()
                        .build();
        AgentConfiguration config = new AgentConfiguration();
        assertEquals(1, config.get(count));
        assertEquals("fallback", config.getString("count", "fallback"));
        assertThrows(IllegalArgumentException.class, () -> config.get(choice));

        config.set(count, 0);
        assertEquals("0", config.getString("count", null));
        assertThrows(IllegalArgumentException.class, () -> config.get(count));

        config.setString("count", "3");
        assertEquals(3, config.get(count));
        config.setString("count", "0");
        assertThrows(IllegalArgumentException.class, () -> config.get(count));

        config.setString("choice", "2");
        assertThrows(IllegalArgumentException.class, () -> config.get(choice));
        config.setString("choice", "1");
        assertEquals(1, config.get(choice));
    }

    @Test
    void mapValuesRemainIntactThroughPlanJson() throws Exception {
        Map<String, Object> value = Map.of("nested", Map.of("value", 1));
        Map<String, Object> data = new HashMap<>(Map.of("custom.option", value));
        AgentConfiguration config = new AgentConfiguration(data);
        data.put("custom.option", "changed");

        assertEquals(Map.of("custom.option", value), config.getConfData());
        ObjectMapper mapper = new ObjectMapper();
        AgentPlan restored =
                mapper.readValue(
                        mapper.writeValueAsString(new AgentPlan(Map.of(), Map.of(), config)),
                        AgentPlan.class);
        assertEquals(config.getConfData(), restored.getConfig().getConfData());
    }

    @Test
    @SuppressWarnings("unchecked")
    void mapValuedOptionsReadExplicitAndFlattenedEntries() throws Exception {
        ConfigOption<Map<String, String>> option =
                ConfigOption.builder(
                                "custom.properties",
                                (Class<Map<String, String>>) (Class<?>) Map.class)
                        .defaultValue(Map.of())
                        .build();

        assertEquals(Map.of(), new AgentConfiguration().get(option));

        AgentConfiguration flattened =
                new AgentConfiguration(
                        Map.of(
                                "custom.properties.security.protocol",
                                "SASL_SSL",
                                "custom.properties.max.request.size",
                                1048576,
                                "custom.properties.enabled",
                                true));
        assertEquals(
                Map.of(
                        "security.protocol", "SASL_SSL",
                        "max.request.size", "1048576",
                        "enabled", "true"),
                flattened.get(option));

        AgentConfiguration explicit = new AgentConfiguration();
        explicit.set(option, Map.of("security.protocol", "SASL_SSL"));
        assertEquals(Map.of("security.protocol", "SASL_SSL"), explicit.get(option));
        assertEquals(
                Map.of("security.protocol", "SASL_SSL"),
                explicit.getConfData().get("custom.properties"));

        explicit.setString("custom.properties.old", "value");
        explicit.set(option, Map.of("security.protocol", "PLAINTEXT"));
        assertEquals(Map.of("security.protocol", "PLAINTEXT"), explicit.get(option));
        assertFalse(explicit.getConfData().containsKey("custom.properties.old"));

        ObjectMapper mapper = new ObjectMapper();
        AgentConfiguration restored =
                new AgentConfiguration(
                        mapper.readValue(
                                mapper.writeValueAsString(explicit.getConfData()), Map.class));
        assertEquals(Map.of("security.protocol", "PLAINTEXT"), restored.get(option));
    }

    @Test
    @SuppressWarnings("unchecked")
    void explicitEmptyMapOverridesMapOptionDefault() {
        ConfigOption<Map<String, String>> option =
                ConfigOption.builder(
                                "custom.properties",
                                (Class<Map<String, String>>) (Class<?>) Map.class)
                        .defaultValue(Map.of("security.protocol", "PLAINTEXT"))
                        .build();
        AgentConfiguration config = new AgentConfiguration(Map.of("custom.properties", Map.of()));
        assertThat(config.get(option)).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void mapOptionRejectsNonMapValue() {
        ConfigOption<Map<String, String>> option =
                ConfigOption.builder(
                                "custom.properties",
                                (Class<Map<String, String>>) (Class<?>) Map.class)
                        .build();
        AgentConfiguration config =
                new AgentConfiguration(Map.of("custom.properties", "not-a-map"));
        assertThatThrownBy(() -> config.get(option))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected java.util.Map");
    }

    @ParameterizedTest
    @ValueSource(classes = {Integer.class, Long.class, Float.class, Double.class})
    void rejectsInvalidNumericStrings(Class<? extends Number> type) {
        AgentConfiguration config = new AgentConfiguration();
        config.setString("number", "invalid");
        ConfigOption<? extends Number> option = ConfigOption.builder("number", type).build();
        assertThrows(NumberFormatException.class, () -> config.get(option));
    }

    @Test
    void testGetString() {
        AgentConfiguration config =
                new AgentConfiguration(
                        Map.of("str_key", "hello", "int_key", 42, "float_key", 3.14));

        assertEquals("hello", config.getString("str_key", null));
        assertEquals("42", config.getString("int_key", null));
        assertEquals("3.14", config.getString("float_key", null));
        assertNull(config.getString("missing_key", null));
        assertEquals("default", config.getString("missing_key", "default"));
    }

    @Test
    void testGetWithConfigOption() {
        Map<String, Object> data = new HashMap<>();
        data.put("config.str", "config.value");
        data.put("config.int", 6789);
        data.put("config.float", "45.5");
        data.put("config.boolean", true);

        AgentConfiguration config = new AgentConfiguration(data);

        ConfigOption<String> strOption =
                ConfigOption.builder("config.str", String.class)
                        .defaultValue("default_str")
                        .build();
        ConfigOption<Integer> intOption =
                ConfigOption.builder("config.int", Integer.class).defaultValue(123).build();
        ConfigOption<Long> longOption =
                ConfigOption.builder("config.int", Long.class).defaultValue(123L).build();
        ConfigOption<Float> floatOption =
                ConfigOption.builder("config.float", Float.class).defaultValue(0.0f).build();
        ConfigOption<Double> doubleOption =
                ConfigOption.builder("config.float", Double.class).defaultValue(0.0).build();
        ConfigOption<Boolean> boolOption =
                ConfigOption.builder("config.boolean", Boolean.class).defaultValue(false).build();

        assertEquals("config.value", config.get(strOption));
        assertEquals(Integer.valueOf(6789), config.get(intOption));
        assertEquals(Long.valueOf(6789L), config.get(longOption));
        assertEquals(Float.valueOf(45.5f), config.get(floatOption));
        assertEquals(Double.valueOf(45.5), config.get(doubleOption));
        assertEquals(Boolean.TRUE, config.get(boolOption));

        ConfigOption<Integer> missingOption =
                ConfigOption.builder("missing.key1", Integer.class).defaultValue(22).build();
        assertEquals(Integer.valueOf(22), config.get(missingOption));

        ConfigOption<Integer> missingKey =
                ConfigOption.builder("missing.key2", Integer.class).build();
        assertNull(config.get(missingKey));
    }

    @Test
    void conditionFailureStrategyContract() {
        ConfigOption<ConditionEvaluationFailureStrategy> option =
                AgentExecutionOptions.CONDITION_EVALUATION_FAILURE_STRATEGY;

        assertEquals("action.trigger-condition.evaluate-failure-strategy", option.getKey());
        assertEquals(ConditionEvaluationFailureStrategy.class, option.getType());
        assertEquals(ConditionEvaluationFailureStrategy.WARN_AND_SKIP, option.getDefaultValue());

        AgentConfiguration config = new AgentConfiguration(Map.of(option.getKey(), "FAIL"));
        assertEquals(ConditionEvaluationFailureStrategy.FAIL, config.get(option));
    }

    @Test
    void testGetWithDefaultValue() {
        ConfigOption<String> defaultStr =
                ConfigOption.builder("default.str", String.class)
                        .defaultValue("default_value")
                        .build();
        ConfigOption<Integer> defaultInt =
                ConfigOption.builder("default.int", Integer.class).defaultValue(100).build();
        ConfigOption<Double> defaultDouble =
                ConfigOption.builder("default.double", Double.class).defaultValue(2.5).build();

        AgentConfiguration config = new AgentConfiguration();

        assertEquals("default_value", config.get(defaultStr));
        assertEquals(Integer.valueOf(100), config.get(defaultInt));
        assertEquals(Double.valueOf(2.5), config.get(defaultDouble));
    }

    @Test
    void testGetWithNullAndDefault() {
        ConfigOption<String> nullableStr =
                ConfigOption.builder("nullable.str", String.class).defaultValue("default").build();

        Map<String, Object> data = new HashMap<>();
        data.put("nullable.str", null);
        AgentConfiguration config = new AgentConfiguration(data);

        assertEquals("default", config.get(nullableStr));
        assertEquals("fallback", config.getString("nullable.str", "fallback"));
    }

    @Test
    void traceLogDefaultsAndEmptyTargetsSurvivePlanJson() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        assertEquals(
                List.of(
                        TraceLogTarget.events(TraceLogLevel.STANDARD),
                        TraceLogTarget.agentRuns(TraceLogLevel.STANDARD)),
                config.get(TraceLogOptions.TARGETS));
        assertEquals(LoggerType.SLF4J, config.get(TraceLogOptions.OUTPUT_TYPE));

        config.set(TraceLogOptions.TARGETS, List.of());
        config.set(TraceLogOptions.OUTPUT_TYPE, LoggerType.FILE);
        ObjectMapper mapper = new ObjectMapper();
        AgentPlan restored =
                mapper.readValue(
                        mapper.writeValueAsString(new AgentPlan(Map.of(), Map.of(), config)),
                        AgentPlan.class);
        assertTrue(restored.getConfig().get(TraceLogOptions.TARGETS).isEmpty());
        assertEquals(LoggerType.FILE, restored.getConfig().get(TraceLogOptions.OUTPUT_TYPE));
    }

    @Test
    void traceLogTargetsSurviveConfigurationAndPlanJson() throws Exception {
        List<Map<String, Object>> targets =
                List.of(
                        Map.of("scope", "ALL", "level", "OFF"),
                        Map.of("scope", "EVENT_ONLY", "level", "STANDARD"),
                        Map.of(
                                "scope",
                                Map.of("entityType", "event", "entityName", "com.foo.*"),
                                "level",
                                "VERBOSE"),
                        Map.of("scope", Map.of("entityType", "action", "entityName", "process")),
                        Map.of("scope", Map.of("entityType", "tool")));
        AgentConfiguration config = new AgentConfiguration(Map.of("trace-log.targets", targets));
        List<TraceLogTarget> expected =
                List.of(
                        TraceLogTarget.all(TraceLogLevel.OFF),
                        TraceLogTarget.events(TraceLogLevel.STANDARD),
                        TraceLogTarget.event("com.foo.*", TraceLogLevel.VERBOSE),
                        TraceLogTarget.action("process"),
                        TraceLogTarget.tools());
        assertEquals(expected, config.get(TraceLogOptions.TARGETS));
        ObjectMapper mapper = new ObjectMapper();
        AgentPlan restored =
                mapper.readValue(
                        mapper.writeValueAsString(new AgentPlan(Map.of(), Map.of(), config)),
                        AgentPlan.class);
        assertEquals(expected, restored.getConfig().get(TraceLogOptions.TARGETS));
    }

    @Test
    void typedTraceLogTargetsKeepWireValuesAndOmittedLevelsAcrossPlanJson() throws Exception {
        List<TraceLogTarget> targets =
                List.of(
                        TraceLogTarget.tools(TraceLogLevel.VERBOSE),
                        TraceLogTarget.tool("search"),
                        TraceLogTarget.entity("custom", "step", TraceLogLevel.OFF));
        AgentConfiguration config = new AgentConfiguration();
        config.set(TraceLogOptions.TARGETS, targets);
        assertEquals(targets, config.get(TraceLogOptions.TARGETS));
        assertEquals(
                List.of(
                        Map.of("scope", Map.of("entityType", "tool"), "level", "VERBOSE"),
                        Map.of("scope", Map.of("entityType", "tool", "entityName", "search")),
                        Map.of(
                                "scope",
                                Map.of("entityType", "custom", "entityName", "step"),
                                "level",
                                "OFF")),
                config.getConfData().get("trace-log.targets"));
        ObjectMapper mapper = new ObjectMapper();
        AgentPlan restored =
                mapper.readValue(
                        mapper.writeValueAsString(new AgentPlan(Map.of(), Map.of(), config)),
                        AgentPlan.class);
        assertEquals(targets, restored.getConfig().get(TraceLogOptions.TARGETS));
        assertEquals(config.getConfData(), restored.getConfigData());
        assertEquals(
                config.getConfData(),
                new AgentConfiguration(Map.of("trace-log.targets", targets)).getConfData());
    }

    @Test
    void explicitNullTraceLogTargetsAreRejectedAtTheConfigurationBoundary() {
        AgentConfiguration config = new AgentConfiguration();
        assertThrows(
                IllegalArgumentException.class, () -> config.set(TraceLogOptions.TARGETS, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentConfiguration(Collections.singletonMap("trace-log.targets", null)));
    }

    @Test
    void durationOptionsUseDefaultsAndCanonicalStrings() throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        assertEquals(
                Duration.ofSeconds(1), config.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL));
        assertEquals(Duration.ofMillis(-1), config.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT));
        assertEquals(Duration.ZERO, config.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL));
        assertFalse(
                DurationUtils.isPositive(config.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT)));
        assertFalse(
                DurationUtils.isPositive(
                        config.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL)));

        config.set(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL, Duration.ofSeconds(30));
        config.set(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT, Duration.ofMinutes(5));
        config.set(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL, Duration.ZERO);
        assertEquals("30 s", config.getConfData().get("model.retry-wait-interval"));
        assertEquals("5 min", config.getConfData().get("async.batch.timeout"));
        assertEquals("0 ms", config.getConfData().get("short-term-memory.state-ttl"));
        assertEquals(
                Duration.ofSeconds(30),
                config.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL));
        assertEquals(Duration.ofMinutes(5), config.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT));
        assertFalse(
                DurationUtils.isPositive(
                        config.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL)));

        ObjectMapper mapper = new ObjectMapper();
        AgentPlan restored =
                mapper.readValue(
                        mapper.writeValueAsString(new AgentPlan(Map.of(), Map.of(), config)),
                        AgentPlan.class);
        assertEquals(
                Duration.ofMinutes(5),
                restored.getConfig().get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT));
        assertEquals(config.getConfData(), restored.getConfig().getConfData());
    }

    @Test
    void durationStringsKeepDisableSentinelsAndRejectFloatingPointValues() {
        AgentConfiguration disabled =
                new AgentConfiguration(
                        Map.of(
                                "async.batch.timeout",
                                "-1 ms",
                                "short-term-memory.state-ttl",
                                "0 s",
                                "model.retry-wait-interval",
                                "0 s"));
        assertFalse(
                DurationUtils.isPositive(disabled.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT)));
        assertFalse(
                DurationUtils.isPositive(
                        disabled.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL)));
        assertEquals(Duration.ZERO, disabled.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL));

        AgentConfiguration enabled =
                new AgentConfiguration(Map.of("async.batch.timeout", "100 ms"));
        assertEquals(
                Duration.ofMillis(100), enabled.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT));
        assertTrue(
                DurationUtils.isPositive(enabled.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT)));

        IllegalArgumentException floatingPoint =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                new AgentConfiguration(Map.of("model.retry-wait-interval", 1.5))
                                        .get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL));
        assertTrue(floatingPoint.getMessage().contains("model.retry-wait-interval"));
        assertTrue(floatingPoint.getMessage().contains("an integer"));
    }

    @Test
    void durationOptionsKeepMicrosecondsOnReadAndWrite() {
        AgentConfiguration timeout =
                new AgentConfiguration(Map.of("async.batch.timeout", "1500 us"));
        assertEquals(
                Duration.ofNanos(1_500_000),
                timeout.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT));

        AgentConfiguration retry =
                new AgentConfiguration(Map.of("model.retry-wait-interval", "1500 us"));
        assertEquals(
                Duration.ofNanos(1_500_000),
                retry.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL));
        assertEquals(
                Duration.ofMillis(1500),
                new AgentConfiguration(Map.of("model.retry-wait-interval", "1500 ms"))
                        .get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL));

        AgentConfiguration ttl =
                new AgentConfiguration(Map.of("short-term-memory.state-ttl", "1500 us"));
        assertEquals(
                Duration.ofNanos(1_500_000),
                ttl.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL));
        assertEquals(
                Duration.ofNanos(500_000),
                new AgentConfiguration(Map.of("short-term-memory.state-ttl", "500 us"))
                        .get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL));
        assertEquals(
                Duration.ofMillis(1),
                new AgentConfiguration(Map.of("short-term-memory.state-ttl", "1000 us"))
                        .get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL));

        AgentConfiguration stored = new AgentConfiguration();
        stored.set(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL, Duration.ofNanos(1_500_000));
        assertEquals("1500 us", stored.getConfData().get("model.retry-wait-interval"));
        assertEquals(
                Duration.ofNanos(1_500_000),
                stored.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL));
    }

    @Test
    void storedDurationAndTextShareAlignmentChecks() {
        AgentConfiguration fromDuration = new AgentConfiguration();
        fromDuration.getConfData().put("async.batch.timeout", Duration.ofNanos(500));
        IllegalArgumentException durationError =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> fromDuration.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT));
        assertTrue(durationError.getMessage().contains("async.batch.timeout"));
        assertTrue(durationError.getMessage().contains("finer than 1 us"));

        IllegalArgumentException textError =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                new AgentConfiguration(Map.of("async.batch.timeout", "500 ns"))
                                        .get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT));
        assertTrue(textError.getMessage().contains("async.batch.timeout"));
        assertTrue(textError.getMessage().contains("finer than 1 us"));

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new AgentConfiguration()
                                .set(
                                        AgentExecutionOptions.ASYNC_BATCH_TIMEOUT,
                                        Duration.ofNanos(500)));

        AgentConfiguration accepted = new AgentConfiguration();
        accepted.getConfData().put("async.batch.timeout", Duration.ofNanos(1_500_000));
        assertEquals(
                Duration.ofNanos(1_500_000),
                accepted.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT));
    }
}
