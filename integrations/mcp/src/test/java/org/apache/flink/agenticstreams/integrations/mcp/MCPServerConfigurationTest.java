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

package org.apache.flink.agenticstreams.integrations.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.integrations.mcp.auth.ApiKeyAuth;
import org.apache.flink.agenticstreams.integrations.mcp.auth.Auth;
import org.apache.flink.agenticstreams.integrations.mcp.auth.BasicAuth;
import org.apache.flink.agenticstreams.integrations.mcp.auth.BearerTokenAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Counterpart to the Python MCP declaration and parsing tests. */
class MCPServerConfigurationTest {
    private static final String ENDPOINT = "http://localhost/mcp";

    @Test
    void optionDeclarations() throws Exception {
        Class<MCPServerConfiguration> config = MCPServerConfiguration.class;
        assertThat(config).hasAnnotation(Stable.class);
        Stable marker = config.getAnnotation(Stable.class);
        assertThat(marker.since()).isEqualTo(ApiVersions.V1_0_0);
        assertThat(MCPServerConfiguration.RESOURCE_NAME).isEqualTo(ResourceName.MCP_SERVER);
        assertThat(ResourceName.MCP_SERVER).isEqualTo("MCP_SERVER_PLACEHOLDER");
        assertThat(ResourceName.class.getField("MCP_SERVER").getAnnotation(Stable.class))
                .isEqualTo(marker);

        Map<String, ResourceOption<?>> options = new HashMap<>();
        for (Field field : config.getFields()) {
            if (field.getType() == ResourceOption.class) {
                ResourceOption<?> option = (ResourceOption<?>) field.get(null);
                assertThat(options.put(option.getKey(), option)).isNull();
                checkStability(field, option.getKey(), marker);
                assertThat(option.getDescription()).isNotBlank();
                assertThat(option.isRequired()).isEqualTo(option.getKey().equals("endpoint"));
                if (!option.getKey().equals("max_retries")) {
                    assertThat(option.getConstraint()).isNull();
                }
            }
        }
        assertThat(options)
                .containsOnlyKeys(
                        "endpoint",
                        "headers",
                        "auth",
                        "timeout",
                        "max_retries",
                        "initial_backoff",
                        "max_backoff");
        checkOption(options.get("endpoint"), String.class, null);
        checkOption(options.get("headers"), Map.class, null);
        checkOption(options.get("auth"), Auth.class, null);
        checkOption(options.get("timeout"), Duration.class, Duration.ofSeconds(30));
        checkOption(options.get("max_retries"), Integer.class, 3);
        checkOption(options.get("initial_backoff"), Duration.class, Duration.ofMillis(100));
        checkOption(options.get("max_backoff"), Duration.class, Duration.ofSeconds(10));
        NumericRange<?> range = (NumericRange<?>) options.get("max_retries").getConstraint();
        assertThat(range.getMinimum()).isEqualTo(0);
        assertThat(range.isMinimumInclusive()).isTrue();
        assertThat(range.getMaximum()).isEqualTo(Integer.MAX_VALUE - 1);
        assertThat(range.isMaximumInclusive()).isTrue();
    }

    private void checkOption(ResourceOption<?> option, Class<?> type, Object defaultValue) {
        assertThat(option.getType()).isEqualTo(type);
        assertThat(option.getDefaultValue()).isEqualTo(defaultValue);
    }

    private void checkStability(Field field, String key, Stable classMarker) {
        Stable stable = field.getAnnotation(Stable.class);
        Experimental experimental = field.getAnnotation(Experimental.class);
        assertThat(field.isAnnotationPresent(Internal.class)).isFalse();
        if (key.equals("auth")) {
            assertThat(stable).isNull();
            assertThat(experimental).isNotNull();
            assertThat(experimental.since()).isEqualTo(ApiVersions.V1_0_0);
            assertThat(experimental.inProgress()).isFalse();
        } else {
            assertThat(experimental).isNull();
            assertThat(stable == null ? classMarker : stable).isEqualTo(classMarker);
        }
    }

    private MCPServer server(Map<String, Object> args) {
        return new MCPServer(
                new ResourceDescriptor(ResourceName.MCP_SERVER, args),
                TestResourceContexts.fromGetResource((name, type) -> null));
    }

    private static Stream<Auth> builtInAuth() {
        return Stream.of(
                new BasicAuth("user", "password"),
                new BearerTokenAuth("token"),
                new ApiKeyAuth("X-Key", "key"));
    }

    @ParameterizedTest
    @NullSource
    @MethodSource("builtInAuth")
    void restoresAuthAfterDescriptorJsonRoundTrip(Auth auth) throws Exception {
        Map<String, Object> args = new HashMap<>();
        args.put("endpoint", ENDPOINT);
        args.put("auth", auth);
        ResourceDescriptor descriptor = new ResourceDescriptor(ResourceName.MCP_SERVER, args);
        ObjectMapper mapper = new ObjectMapper();
        ResourceDescriptor restored =
                mapper.readValue(mapper.writeValueAsBytes(descriptor), ResourceDescriptor.class);

        MCPServer server = new MCPServer(restored, null);
        assertThat(server.getAuth()).isEqualTo(auth);
        if (auth != null) {
            assertThat(restored.getInitialArguments().get("auth")).isInstanceOf(Map.class);
        }
    }

    @Test
    void descriptorAcceptsBothSpellingsWithoutMutatingInputs() {
        for (boolean legacy : List.of(false, true)) {
            Map<String, String> headers = new HashMap<>(Map.of("X-Trace", "1"));
            Auth auth = new BearerTokenAuth("test");
            Map<String, Object> args =
                    Map.of(
                            "endpoint",
                            ENDPOINT,
                            "headers",
                            headers,
                            "auth",
                            auth,
                            "timeout",
                            "500 us",
                            legacy ? "maxRetries" : "max_retries",
                            "7",
                            legacy ? "initialBackoff" : "initial_backoff",
                            "200",
                            legacy ? "maxBackoff" : "max_backoff",
                            "PT1S");
            MCPServer server = server(args);
            headers.clear();
            assertThat(server.getHeaders()).containsOnlyKeys("X-Trace");
            assertThat(server.getAuth()).isSameAs(auth);
            assertThat(server.getResourceContext()).isNotNull();
            assertThat(server.getTimeout()).isEqualTo(Duration.ofNanos(500_000));
            assertThat(server.getMaxRetries()).isEqualTo(7);
            assertThat(server.getInitialBackoffMs()).isEqualTo(200);
            assertThat(server.getMaxBackoffMs()).isEqualTo(1000);
            assertThat(server(Map.of("endpoint", ENDPOINT)).getHeaders()).isEmpty();
        }
    }

    @Test
    void zeroDisablesRetries() {
        assertThat(server(Map.of("endpoint", ENDPOINT, "max_retries", 0)).getMaxRetries()).isZero();
    }

    @Test
    void fractionalRetryCountIsRejected() {
        rejectArguments("max_retries", Map.of("endpoint", ENDPOINT, "maxRetries", 1.75));
    }

    @Test
    void nullIsAcceptedOnlyForHeadersAndAuth() {
        Map<String, Object> args = new HashMap<>();
        args.put("endpoint", ENDPOINT);
        args.put("headers", null);
        args.put("auth", null);
        assertThat(server(args)).isEqualTo(new MCPServer(ENDPOINT));
        for (String key :
                List.of("endpoint", "timeout", "max_retries", "initial_backoff", "max_backoff")) {
            Map<String, Object> invalid = new HashMap<>(args);
            invalid.put(key, null);
            assertThatThrownBy(() -> server(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key);
        }
    }

    @Test
    void invalidDescriptorValuesFailAtConstruction() {
        assertThatThrownBy(() -> server(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("endpoint");
        for (Object value :
                List.of(
                        " ",
                        "ftp://host",
                        "http:///path",
                        "http://:123",
                        "http://host:70000",
                        "http://127.0.0.1/m\u0000cp",
                        "http://127.0.0.1/m\u007fcp",
                        12,
                        new StringBuilder(ENDPOINT))) {
            assertThatThrownBy(() -> server(Map.of("endpoint", value)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("endpoint");
        }
        for (Object value :
                List.of(
                        true,
                        1.0,
                        -1,
                        Integer.MAX_VALUE,
                        "2147483647",
                        2147483648L,
                        "2147483648",
                        "1.5",
                        "bogus")) {
            reject("max_retries", value);
        }
        for (Object value : List.of(Map.of(1, "v"), Map.of("x", 1), "bad")) {
            reject("headers", value);
        }
        reject("auth", "sensitive");
        for (Map<String, Object> auth :
                List.<Map<String, Object>>of(
                        Map.of("authType", "unknown", "token", "sensitive"),
                        Map.of("token", "sensitive"),
                        Map.of("authType", "bearer", "token", "sensitive", "typo", "sensitive"),
                        Map.of("authType", "bearer", "token", List.of("sensitive")))) {
            // Jackson's message may quote credentials, so it is not kept as the cause.
            assertThatThrownBy(() -> server(Map.of("endpoint", ENDPOINT, "auth", auth)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("auth")
                    .hasMessageNotContaining("sensitive")
                    .hasNoCause();
        }
        reject("unknown", 1);
        reject("sse_read_timeout", 500);
        reject("timeout", 0);
        reject("initial_backoff", "1500 us");
        reject("initial_backoff", "11 s");
        reject("max_backoff", 99);
    }

    private void reject(String key, Object value) {
        rejectArguments(key, Map.of("endpoint", ENDPOINT, key, value));
    }

    private void rejectArguments(String key, Map<String, Object> args) {
        Throwable error = catchThrowable(() -> server(args));
        assertThat(error)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key)
                .hasMessageNotContaining("sensitive");
        Throwable cause = error.getCause();
        while (cause != null) {
            assertThat(cause.getMessage()).doesNotContain("sensitive");
            cause = cause.getCause();
        }
    }

    @Test
    void misspelledKeysAndNestedHeadersNeverEchoValues() {
        rejectArguments("api_keey", Map.of("endpoint", ENDPOINT, "api_keey", "sensitive"));
        rejectArguments(
                "headers",
                Map.of("endpoint", ENDPOINT, "headers", Map.of("X-Key", List.of("sensitive"))));
        rejectArguments("timeout", Map.of("endpoint", ENDPOINT, "timeout", "sensitive"));
        rejectArguments(
                "initial_backoff", Map.of("endpoint", ENDPOINT, "initial_backoff", "sensitive"));
    }

    @Test
    void retryLimitsFitBothRetryLoops() {
        // RetryExecutor counts attempts in an int, so the final attempt must still fit.
        // Backoff windows stay below Python's timedelta limit of 1,000,000,000 days.
        Duration pythonLimit = Duration.ofDays(1_000_000_000L);
        Duration longest = pythonLimit.minusMillis(1);
        for (Object backoff : List.of(longest, longest.toMillis(), "86399999999999999")) {
            MCPServer server =
                    server(
                            Map.of(
                                    "endpoint",
                                    ENDPOINT,
                                    "max_retries",
                                    Integer.MAX_VALUE - 1,
                                    "initial_backoff",
                                    backoff,
                                    "max_backoff",
                                    backoff));
            assertThat(Math.addExact(server.getMaxRetries(), 1)).isEqualTo(Integer.MAX_VALUE);
            // The executor adds one to the window and doubles it.
            assertThat(server.getMaxBackoffMs()).isEqualTo(86_399_999_999_999_999L);
            assertThat(Math.multiplyExact(server.getMaxBackoffMs(), 2) + 1).isPositive();
        }
        for (Object tooLong : List.of(pythonLimit, pythonLimit.toMillis(), "1000000000 d")) {
            reject("max_backoff", tooLong);
            rejectArguments(
                    "initial_backoff",
                    Map.of(
                            "endpoint",
                            ENDPOINT,
                            "initial_backoff",
                            tooLong,
                            "max_backoff",
                            tooLong));
        }
        reject("max_retries", Integer.MAX_VALUE);
    }

    @Test
    void headerTextRejectsControlCharactersBeforeFirstUse() {
        Map<String, String> tab = Map.of("X-Trace", "a\tb");
        assertThat(server(Map.of("endpoint", ENDPOINT, "headers", tab)).getHeaders())
                .isEqualTo(tab);
        for (String text : List.of("\n", "\r", "\u0000", "\u001f", "\u007f")) {
            reject("headers", Map.of("X-Trace", "sensitive" + text));
            reject("headers", Map.of("X-Trace" + text, "sensitive"));
            reject("auth", new BearerTokenAuth("sensitive" + text));
            reject("auth", new ApiKeyAuth("X-Key", "sensitive" + text));
            reject("auth", new ApiKeyAuth("X-Key" + text, "sensitive"));
        }
        // Basic credentials are Base64-encoded before they reach a header.
        assertThat(
                        server(Map.of("endpoint", ENDPOINT, "auth", new BasicAuth("a\nb", "c")))
                                .getAuth())
                .isEqualTo(new BasicAuth("a\nb", "c"));
    }

    @Test
    void aliasesAreMutuallyExclusiveInEitherOrder() {
        Map.of(
                        "max_retries",
                        "maxRetries",
                        "initial_backoff",
                        "initialBackoff",
                        "max_backoff",
                        "maxBackoff")
                .forEach(
                        (key, alias) -> {
                            for (boolean legacyFirst : List.of(false, true)) {
                                Map<String, Object> args = new LinkedHashMap<>();
                                args.put("endpoint", ENDPOINT);
                                args.put(legacyFirst ? alias : key, 100);
                                args.put(legacyFirst ? key : alias, 200);
                                assertThatThrownBy(() -> server(args))
                                        .isInstanceOf(IllegalArgumentException.class)
                                        .hasMessageContaining(key)
                                        .hasMessageContaining(alias);
                            }
                        });
    }

    @Test
    void builderAndDirectConstructorUseTheSameBounds() {
        assertThat(
                        MCPServer.builder(ENDPOINT)
                                .maxRetries(0)
                                .initialBackoff(Duration.ZERO)
                                .maxBackoff(Duration.ZERO)
                                .build())
                .isEqualTo(
                        new MCPServer(
                                ENDPOINT,
                                null,
                                Duration.ofSeconds(30),
                                null,
                                0,
                                Duration.ZERO,
                                Duration.ZERO));
        assertThatThrownBy(() -> MCPServer.builder(ENDPOINT).maxRetries(-1).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_retries");
        assertThatThrownBy(() -> MCPServer.builder(ENDPOINT).maxBackoff(Duration.ZERO).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_backoff");
        assertThatThrownBy(() -> MCPServer.builder(ENDPOINT).timeout(null).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout");
        assertThatThrownBy(
                        () ->
                                new MCPServer(
                                        ENDPOINT,
                                        null,
                                        Duration.ofSeconds(1),
                                        null,
                                        0,
                                        Duration.ofMillis(1),
                                        Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_backoff");
    }
}
