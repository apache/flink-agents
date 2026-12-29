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

package org.apache.flink.agenticstreams.api.configuration;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Parser and precision coverage. Text cases shared with the Python duration tests are {@code
 * duration-cases.json}.
 */
class DurationUtilsTest {

    @ParameterizedTest
    @MethodSource("sharedCases")
    void sharedFixtureParsesOrRejects(SharedCase row) {
        if (row.rejection != null) {
            assertThatThrownBy(() -> DurationUtils.parse(row.input))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(row.rejection);
            return;
        }
        assertThat(row.microseconds).isNotNull();
        assertThat(row.canonical).isNotNull();
        Duration parsed = DurationUtils.parse(row.input);
        assertThat(parsed).isEqualTo(Duration.ofNanos(row.microseconds * 1_000L));
        assertThat(DurationUtils.format(parsed)).isEqualTo(row.canonical);
    }

    static List<SharedCase> sharedCases() throws IOException {
        try (InputStream input =
                DurationUtilsTest.class.getResourceAsStream("/duration-cases.json")) {
            assertThat(input).as("duration-cases.json").isNotNull();
            return new ObjectMapper().readValue(input, new TypeReference<List<SharedCase>>() {});
        }
    }

    /** One row of {@code duration-cases.json}. */
    static final class SharedCase {
        public String input;
        public Long microseconds;
        public String canonical;
        public String rejection;

        @Override
        public String toString() {
            return input == null ? "null" : "'" + input + "'";
        }
    }

    @Test
    void rejectsFloatingPointValuesAndSubMicrosecondDurations() {
        assertThatThrownBy(() -> DurationUtils.parse(30.0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("30")
                .hasMessageContaining("an integer");
        assertThatThrownBy(() -> DurationUtils.parse(Duration.ofNanos(500)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("finer than 1 us");
    }

    @Test
    void integerMillisecondsMatchUnitlessText() {
        for (Object value :
                List.of((byte) 1, (short) 1000, 1000, -1000L, 1L << 40, BigInteger.valueOf(1000))) {
            assertThat(DurationUtils.parse(value)).isEqualTo(DurationUtils.parse(value.toString()));
        }
        assertThatThrownBy(() -> DurationUtils.parse(true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void otherValuesUseTheirTextRepresentation() {
        assertThat(DurationUtils.parse(new BigDecimal("1000"))).isEqualTo(Duration.ofSeconds(1));
        assertThat(DurationUtils.parse(new StringBuilder("PT1S"))).isEqualTo(Duration.ofSeconds(1));
        assertThatThrownBy(() -> DurationUtils.parse(new BigDecimal("1000.0")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("an integer");
        assertThatThrownBy(() -> DurationUtils.parse(BigInteger.TEN.pow(100)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("overflows");
        assertThatThrownBy(() -> DurationUtils.parse(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid duration 'null'")
                .hasMessageContaining("expected a duration");
    }

    @Test
    void optionDefaultsMatchTheDisableSentinels() {
        assertThat(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL.getKey())
                .isEqualTo("model.retry-wait-interval");
        assertThat(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL.getDefaultValue())
                .isEqualTo(Duration.ofSeconds(1));
        assertThat(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT.getKey())
                .isEqualTo("async.batch.timeout");
        assertThat(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT.getDefaultValue())
                .isEqualTo(Duration.ofMillis(-1));
        assertThat(
                        DurationUtils.isPositive(
                                AgentExecutionOptions.ASYNC_BATCH_TIMEOUT.getDefaultValue()))
                .isFalse();
        assertThat(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL.getKey())
                .isEqualTo("short-term-memory.state-ttl");
        assertThat(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL.getDefaultValue())
                .isEqualTo(Duration.ZERO);
    }

    /** Deadline budget shared with Python {@code positive_seconds}. 1_500_000 ns is 0.0015 s. */
    @ParameterizedTest
    @CsvSource({
        "1500 us, 1500000",
        "1 ms, 1000000",
        "1500 ms, 1500000000",
        "1 s, 1000000000",
        "1 min, 60000000000"
    })
    void positiveDeadlineKeepsMicroseconds(String text, long nanos) {
        Duration parsed = DurationUtils.parse(text);
        assertThat(DurationUtils.positiveNanos(parsed)).isEqualTo(nanos);
    }

    @Test
    void nonPositiveDeadlineContributesNoNanos() {
        assertThat(DurationUtils.positiveNanos(null)).isZero();
        assertThat(DurationUtils.positiveNanos(DurationUtils.parse("0 ms"))).isZero();
        assertThat(DurationUtils.positiveNanos(DurationUtils.parse("-1 ms"))).isZero();
    }
}
