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
package org.apache.flink.agents.api.configuration;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class ResourceConfigurationTest {
    private enum Mode {
        FAST;

        @Override
        public String toString() {
            return "fast-mode";
        }
    }

    private static class Options extends ResourceConfiguration {
        public static final ResourceOption<String> HOST =
                ResourceOption.builder("host", String.class).required().build();
        public static final ResourceOption<Long> COUNT =
                ResourceOption.builder("count", long.class)
                        .defaultValue(2L)
                        .constraint(NumericRange.atLeast(1L))
                        .build();
        public static final ResourceOption<String> LABEL =
                ResourceOption.builder("label", String.class).build();

        public static final ResourceOption<Boolean> ENABLED =
                ResourceOption.builder("enabled", boolean.class).build();
        public static final ResourceOption<Float> RATIO =
                ResourceOption.builder("ratio", float.class).build();
        public static final ResourceOption<Double> WEIGHT =
                ResourceOption.builder("weight", double.class).build();
        public static final ResourceOption<Duration> TIMEOUT =
                ResourceOption.builder("timeout", Duration.class).build();
        public static final ResourceOption<Map> SETTINGS =
                ResourceOption.builder("settings", Map.class).build();

        public static final ResourceOption<Mode> MODE =
                ResourceOption.builder("mode", Mode.class).build();

        Options(Map<String, Object> arguments) {
            super(arguments);
        }
    }

    private static class ExtendedOptions extends Options {
        public static final ResourceOption<String> EXTRA =
                ResourceOption.builder("extra", String.class).build();

        ExtendedOptions(Map<String, Object> arguments) {
            super(arguments);
        }
    }

    private static class Duplicate extends Options {
        public static final ResourceOption<String> OTHER =
                ResourceOption.builder("host", String.class).build();

        Duplicate() {
            super(Map.of());
        }
    }

    @Test
    void subclassResolvesInheritedAndOwnOptions() {
        ExtendedOptions configuration = new ExtendedOptions(Map.of("host", "demo", "extra", "new"));
        assertThat(configuration.get(Options.HOST)).isEqualTo("demo");
        assertThat(configuration.get(Options.COUNT)).isEqualTo(2L);
        assertThat(configuration.get(ExtendedOptions.EXTRA)).isEqualTo("new");
    }

    @Test
    void resolvesDeclaredValuesAndDefaults() {
        Options defaults = new Options(Map.of("host", "demo"));
        assertThat(defaults.get(Options.HOST)).isEqualTo("demo");
        assertThat(defaults.get(Options.COUNT)).isEqualTo(2L);
        assertThat(defaults.get(Options.LABEL)).isNull();
        for (Object value : Arrays.asList(3, "3", "+3", BigInteger.valueOf(3))) {
            Options explicit = new Options(Map.of("host", "demo", "count", value));
            assertThat(explicit.get(Options.COUNT)).isEqualTo(3L);
        }
        assertThat(
                        new Options(Map.of("host", "demo", "count", "1152921504606847232"))
                                .get(Options.COUNT))
                .isEqualTo(1152921504606847232L);
    }

    @Test
    void rejectsInvalidArgumentsBeforeReading() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Options(Map.of()))
                .withMessageContaining("host");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Options(Map.of("host", "demo", "typo", 3)))
                .withMessageContaining("typo");
        Map<String, Object> args = new HashMap<>(Map.of("host", "demo"));
        for (Object value :
                Arrays.asList(
                        null,
                        false,
                        3.0,
                        1.5,
                        0x1.0000000000001p60,
                        new BigDecimal("3.0"),
                        "3.0",
                        "9223372036854775808",
                        0)) {
            args.put("count", value);
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> new Options(args))
                    .withMessageContaining("count");
        }
    }

    @Test
    void convertsDurationMapsAndFloatingPointArguments() {
        Map<String, Integer> settings = Map.of("a", 1);
        Options options =
                new Options(
                        Map.of(
                                "host",
                                settings,
                                "settings",
                                settings,
                                "timeout",
                                "-1 s",
                                "ratio",
                                1e100,
                                "weight",
                                0.1f));
        assertThat(options.get(Options.HOST)).isEqualTo("{a=1}");
        assertThat(options.get(Options.SETTINGS)).isEqualTo(settings);
        assertThat(options.get(Options.TIMEOUT)).isEqualTo(Duration.ofSeconds(-1));
        assertThat(options.get(Options.RATIO)).isEqualTo(Float.POSITIVE_INFINITY);
        assertThat(options.get(Options.WEIGHT)).isEqualTo(0.1d);
        Options decimals = new Options(Map.of("host", "demo", "ratio", "2.5", "weight", 3));
        assertThat(decimals.get(Options.RATIO)).isEqualTo(2.5f);
        assertThat(decimals.get(Options.WEIGHT)).isEqualTo(3d);
        for (Object timeout : Arrays.asList("1 ns", Duration.ofNanos(1))) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> new Options(Map.of("host", "demo", "timeout", timeout)))
                    .withMessageContaining("timeout");
        }
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Options(Map.of("host", "demo", "settings", "{a=1}")))
                .withMessageContaining("settings");
    }

    @Test
    void parsesEnumArguments() {
        for (Object value : Arrays.asList(Mode.FAST, "FaSt")) {
            assertThat(new Options(Map.of("host", "demo", "mode", value)).get(Options.MODE))
                    .isEqualTo(Mode.FAST);
        }
        for (String value : Arrays.asList("fast-mode", " FAST ", "unknown")) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> new Options(Map.of("host", "demo", "mode", value)))
                    .withMessageContaining("mode")
                    .withMessageContaining("FAST");
        }
    }

    @Test
    void parsesBooleansUsingFlinkRules() {
        for (Object value : Arrays.asList(true, "TrUe")) {
            assertThat(new Options(Map.of("host", "demo", "enabled", value)).get(Options.ENABLED))
                    .isTrue();
        }
        assertThat(new Options(Map.of("host", "demo", "enabled", "FALSE")).get(Options.ENABLED))
                .isFalse();
        for (Object value : Arrays.asList("flase", " true ", 1)) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> new Options(Map.of("host", "demo", "enabled", value)))
                    .withMessageContaining("enabled");
        }
    }

    @Test
    void rejectsDuplicateKeysAndForeignOptions() {
        assertThatIllegalStateException().isThrownBy(Duplicate::new).withMessageContaining("host");
        Options options = new Options(Map.of("host", "demo"));
        ResourceOption<Integer> foreign = ResourceOption.builder("count", Integer.class).build();
        assertThatIllegalArgumentException()
                .isThrownBy(() -> options.get(foreign))
                .withMessageContaining("count");
    }
}
