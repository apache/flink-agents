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

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigOptionContractTest {
    @Test
    void nonBlankChecksStringsWithoutTrimming() {
        ResourceOption<String> option =
                ResourceOption.builder("name", String.class).constraint(new NonBlank()).build();
        assertThat(ResourceConfiguration.parse(option, null)).isNull();
        assertThat(ResourceConfiguration.parse(option, "42")).isEqualTo("42");
        assertThat(ResourceConfiguration.parse(option, "  value  ")).isEqualTo("  value  ");
        for (String blank : List.of("", " ", "\t\n", "\u3000")) {
            assertThatThrownBy(() -> ResourceConfiguration.parse(option, blank))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("name: value must not be blank");
        }
    }

    @Test
    void nonBlankRejectsInvalidDeclarations() {
        assertThatThrownBy(() -> new NonBlank().checkType("count", Integer.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("count: NonBlank requires a string option");
        assertThatThrownBy(
                        () ->
                                ConfigOption.builder("name", String.class)
                                        .constraint(new NonBlank())
                                        .defaultValue(" ")
                                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name: value must not be blank");
    }

    @Test
    void choicesRequireOneSupportedTypeMatchingTheOption() {
        for (Object value : List.of(true, 1.0, List.of(1))) {
            assertThatThrownBy(() -> new AllowedValues<>(Set.of(value)))
                    .hasMessageContaining("enum member");
        }
        assertThatThrownBy(() -> new AllowedValues<>(Set.of(1, 1L)))
                .hasMessageContaining("same type");
        assertThatThrownBy(
                        () ->
                                new AllowedValues<>(
                                        Set.of(Thread.State.NEW, Thread.State.NEW.name())))
                .hasMessageContaining("same type");
        assertThatThrownBy(
                        () ->
                                ConfigOption.builder("choice", Number.class)
                                        .constraint(new AllowedValues<>(Set.of(1)))
                                        .build())
                .hasMessageContaining("expected allowed values");
        assertThat(
                        ConfigOption.builder("long", Long.class)
                                .constraint(new AllowedValues<>(Set.of(Long.MAX_VALUE)))
                                .build()
                                .validate(Long.MAX_VALUE))
                .isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void inclusiveRangePreservesPrecisionAndChecksDefaults() {
        NumericRange<Long> range = NumericRange.closed(Long.MAX_VALUE, Long.MAX_VALUE);
        ConfigOption<Long> option =
                ConfigOption.builder("limit", Long.class)
                        .description("Maximum requests.")
                        .defaultValue(Long.MAX_VALUE)
                        .constraint(range)
                        .build();
        assertThat(option.getConstraint()).isSameAs(range);
        assertThat(option.getDescription()).isEqualTo("Maximum requests.");
        assertThat(range.getMinimum()).isEqualTo(Long.MAX_VALUE);
        assertThat(range.getMaximum()).isEqualTo(Long.MAX_VALUE);
        assertThat(option.validate(Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE);
        assertThatThrownBy(() -> option.validate(Long.MAX_VALUE - 1))
                .hasMessageContaining("below minimum");
        assertThatThrownBy(
                        () ->
                                ConfigOption.builder("limit", Integer.class)
                                        .defaultValue(2)
                                        .constraint(NumericRange.atMost(1))
                                        .build())
                .hasMessageContaining("above maximum");
        assertThatThrownBy(() -> NumericRange.closed(10, 1))
                .hasMessageContaining("minimum exceeds");
        assertThatThrownBy(() -> NumericRange.atMost(Double.NaN)).hasMessageContaining("finite");
        ConfigOption<Double> ratio =
                ConfigOption.builder("ratio", Double.class)
                        .constraint(NumericRange.atLeast(0.0))
                        .build();
        assertThatThrownBy(() -> ratio.validate(Double.POSITIVE_INFINITY))
                .hasMessageContaining("finite");
    }

    @Test
    void rangesRequireOneSupportedTypeMatchingTheOption() {
        assertThatThrownBy(() -> NumericRange.atLeast(new AtomicInteger(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NumericRange.atMost(BigDecimal.ONE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NumericRange.closed(1, 2.5)).hasMessageContaining("same type");
        assertThatThrownBy(
                        () ->
                                ConfigOption.builder("limit", Number.class)
                                        .constraint(NumericRange.atLeast(1))
                                        .build())
                .hasMessageContaining("limit");
        assertThat(
                        ConfigOption.builder("ratio", Float.class)
                                .constraint(NumericRange.atMost(0.5f))
                                .build()
                                .validate(0.5f))
                .isEqualTo(0.5f);
    }

    @Test
    void requiredOptionsExcludeDefaults() {
        ConfigOption.Builder<String> builder =
                ConfigOption.builder("endpoint", String.class).required();
        assertThat(builder.build().isRequired()).isTrue();
        assertThatThrownBy(() -> builder.build().validate(null)).hasMessageContaining("required");
        assertThatThrownBy(() -> builder.defaultValue("url").build())
                .hasMessageContaining("defaults");
        assertThat(ConfigOption.builder("optional", String.class).build().validate(null)).isNull();
    }

    @Test
    void allowedValuesAreCopiedAndExcludeOtherRules() {
        Set<Integer> choices = new HashSet<>(Set.of(1, 3));
        AllowedValues<Integer> allowed = new AllowedValues<>(choices);
        choices.clear();
        ConfigOption.Builder<Integer> builder =
                ConfigOption.builder("mode", Integer.class).constraint(allowed);
        assertThat(allowed.getValues()).containsExactlyInAnyOrder(1, 3);
        assertThatThrownBy(() -> allowed.getValues().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> builder.constraint(NumericRange.atMost(5)))
                .hasMessageContaining("already has a constraint");
        assertThatThrownBy(() -> builder.defaultValue(2).build())
                .hasMessageContaining("expected one of")
                .hasMessageContaining("1")
                .hasMessageContaining("3");
        assertThatThrownBy(() -> new AllowedValues<>(Set.of())).hasMessageContaining("nonempty");
    }

    @Test
    void excludesFloatEndpointsIncludingSignedZero() {
        ConfigOption<Double> option =
                ConfigOption.builder("ratio", Double.class)
                        .constraint(NumericRange.open(0.0, 1.0))
                        .build();
        assertThat(option.validate(0.5)).isEqualTo(0.5);
        for (double endpoint : new double[] {-0.0, 0.0, 1.0}) {
            assertThatThrownBy(() -> option.validate(endpoint)).hasMessageContaining("excluded");
        }
    }

    @Test
    void rejectsInvalidExclusiveBounds() {
        assertThatThrownBy(() -> NumericRange.closedOpen(Long.MAX_VALUE, Long.MAX_VALUE))
                .hasMessageContaining("Equal bounds");
    }
}
