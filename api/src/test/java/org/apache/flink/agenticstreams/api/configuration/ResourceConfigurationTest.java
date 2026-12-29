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
import java.math.BigInteger;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.catchThrowable;

class ResourceConfigurationTest {
    private static final String SECRET = "secret-sentinel-9f3a";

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
        public static final ResourceOption<Integer> PORT =
                ResourceOption.builder("port", Integer.class)
                        .constraint(NumericRange.closed(1, 65535))
                        .build();
        public static final ResourceOption<String> LABEL =
                ResourceOption.builder("label", String.class).build();
        public static final ResourceOption<String> FORMAT =
                ResourceOption.builder("format", String.class)
                        .constraint(
                                new AllowedValues<>(new LinkedHashSet<>(List.of("json", "text"))))
                        .build();
        public static final ResourceOption<Object> PAYLOAD =
                ResourceOption.builder("payload", Object.class).defaultValue("").build();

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

    private static class ServerOptions extends Options {
        public static final ResourceOption<Integer> ADMIN_PORT =
                ResourceOption.builder("admin-port", Integer.class).required().build();

        ServerOptions(Map<String, Object> arguments) {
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
    void resolvesInheritedAndDeclaredOptions() {
        ServerOptions server = new ServerOptions(Map.of("host", "demo", "admin-port", "8080"));
        assertThat(server.get(Options.HOST)).isEqualTo("demo");
        assertThat(server.get(ServerOptions.ADMIN_PORT)).isEqualTo(8080);
    }

    @Test
    void resolvesDeclaredValuesAndDefaults() {
        Options defaults = new Options(Map.of("host", "demo"));
        assertThat(defaults.get(Options.HOST)).isEqualTo("demo");
        assertThat(defaults.get(Options.COUNT)).isEqualTo(2L);
        assertThat(defaults.get(Options.LABEL)).isNull();

        Map<String, Object> args = new HashMap<>(Map.of("host", "demo"));
        args.put("label", null);
        assertThat(new Options(args).get(Options.LABEL)).isNull();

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
    void objectDefaultAppliesOnlyToMissingArguments() {
        Map<String, Object> args = new HashMap<>(Map.of("host", "demo"));
        assertThat(new Options(args).get(Options.PAYLOAD)).isEqualTo("");
        args.put("payload", false);
        assertThat(new Options(args).get(Options.PAYLOAD)).isEqualTo(false);
        args.put("payload", null);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Options(args))
                .withMessageContaining("payload");
    }

    @Test
    void rejectsInvalidArgumentsBeforeReading() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Options(Map.of()))
                .withMessageContaining("host");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Options(Collections.singletonMap("host", null)))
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
    void rejectsNonStringInputsWithoutPrintingThem() {
        for (Object value :
                Arrays.asList(
                        42,
                        true,
                        Map.of("nested", SECRET),
                        Arrays.asList(SECRET),
                        new StringBuilder(SECRET))) {
            assertValueFree(
                    catchThrowable(() -> new Options(Map.of("host", value))),
                    "host",
                    "expected a string");
            assertValueFree(
                    catchThrowable(() -> ResourceConfiguration.parse(Options.HOST, value)),
                    "host",
                    "expected a string");
        }
    }

    @Test
    void convertsDurationMapsAndFloatingPointArguments() {
        Map<String, Integer> settings = Map.of("a", 1);
        Options options =
                new Options(
                        Map.of(
                                "host",
                                "demo",
                                "settings",
                                settings,
                                "timeout",
                                "-1 s",
                                "ratio",
                                1e100,
                                "weight",
                                0.1f));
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
    void conversionErrorsNeverEchoValuesOrChainThem() {
        Map<ResourceOption<?>, String> invalidValues = new HashMap<>();
        invalidValues.put(Options.COUNT, "expected an integer");
        invalidValues.put(Options.PORT, "expected an integer");
        invalidValues.put(Options.RATIO, "expected a number");
        invalidValues.put(Options.WEIGHT, "expected a number");
        invalidValues.put(Options.ENABLED, "expected true or false");
        invalidValues.put(Options.MODE, "expected one of [FAST]");
        invalidValues.put(Options.TIMEOUT, "expected a duration");
        invalidValues.put(Options.SETTINGS, "expected java.util.Map");
        invalidValues.put(Options.FORMAT, "expected one of [json, text]");

        for (Map.Entry<ResourceOption<?>, String> entry : invalidValues.entrySet()) {
            ResourceOption<?> option = entry.getKey();
            String key = option.getKey();
            Map<String, Object> arguments = new HashMap<>();
            arguments.put("host", "demo");
            arguments.put(key, SECRET);

            assertValueFree(catchThrowable(() -> new Options(arguments)), key, entry.getValue());
            assertValueFree(
                    catchThrowable(() -> ResourceConfiguration.parse(option, SECRET)),
                    key,
                    entry.getValue());
        }

        // A container passed as a scalar option is rejected without printing its contents.
        for (ResourceOption<?> option :
                Arrays.asList(Options.COUNT, Options.PORT, Options.RATIO, Options.WEIGHT)) {
            Map<String, Object> secretMap = Map.of("nested", SECRET);
            Map<String, Object> arguments = new HashMap<>();
            arguments.put("host", "demo");
            arguments.put(option.getKey(), secretMap);
            assertValueFree(
                    catchThrowable(() -> new Options(arguments)), option.getKey(), "expected");
            assertValueFree(
                    catchThrowable(() -> ResourceConfiguration.parse(option, secretMap)),
                    option.getKey(),
                    "expected");
        }
    }

    @Test
    void constraintViolationsExplainTheRuleWithoutEchoingValues() {
        assertValueFree(
                catchThrowable(() -> new Options(Map.of("host", "demo", "count", -12345L))),
                "count",
                "below minimum 1");
        assertValueFree(
                catchThrowable(() -> ResourceConfiguration.parse(Options.COUNT, -12345L)),
                "count",
                "below minimum 1");
        assertValueFree(
                catchThrowable(() -> new Options(Map.of("host", "demo", "port", 70000))),
                "port",
                "above maximum 65535");
        assertValueFree(
                catchThrowable(() -> ResourceConfiguration.parse(Options.PORT, 0)),
                "port",
                "below minimum 1");
        assertValueFree(
                catchThrowable(() -> new Options(Map.of("host", "demo", "format", SECRET))),
                "format",
                "expected one of [json, text]");
        assertValueFree(
                catchThrowable(() -> ResourceConfiguration.parse(Options.FORMAT, SECRET)),
                "format",
                "expected one of [json, text]");
    }

    @Test
    void missingRequiredAndUnknownKeysNeverEchoValues() {
        assertValueFree(
                catchThrowable(() -> new Options(Map.of())), "host", "required option is missing");
        assertValueFree(
                catchThrowable(() -> ResourceConfiguration.parse(Options.HOST, null)),
                "host",
                "required option is missing");
        assertValueFree(
                catchThrowable(() -> new Options(Map.of("host", "demo", "api_keey", SECRET))),
                "api_keey",
                "Unknown resource parameter");
    }

    private static void assertValueFree(Throwable error, String key, String expectedDetail) {
        assertThat(error).isInstanceOf(IllegalArgumentException.class);
        assertThat(error.getMessage())
                .contains(key)
                .contains(expectedDetail)
                .doesNotContain(SECRET);
        Throwable cause = error.getCause();
        while (cause != null) {
            assertThat(cause.getMessage()).doesNotContain(SECRET);
            cause = cause.getCause();
        }
    }

    @Test
    void rejectsDuplicateKeysAndForeignOptions() {
        assertThatIllegalStateException().isThrownBy(Duplicate::new).withMessageContaining("host");
        Options options = new Options(Map.of("host", "demo"));
        ResourceOption<String> foreign =
                ResourceOption.builder("host", String.class).required().build();
        assertThatIllegalArgumentException()
                .isThrownBy(() -> options.get(foreign))
                .withMessageContaining("host");
    }
}
