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

package org.apache.flink.agenticstreams.integrations.embeddingmodels.openai;

import com.openai.client.OpenAIClient;
import com.openai.core.ClientOptions;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Tests for the parameters of {@link OpenAIEmbeddingModelConnection}. */
class OpenAIEmbeddingModelConnectionTest {

    private static final String SECRET = "sk-secret-do-not-echo";

    private static OpenAIEmbeddingModelConnection connection(Map<String, Object> arguments) {
        return new OpenAIEmbeddingModelConnection(
                new ResourceDescriptor(OpenAIEmbeddingModelConnection.class.getName(), arguments),
                TestResourceContexts.fromGetResource((name, type) -> null));
    }

    /** Creates a connection and returns the options of the SDK client it built. */
    private static ClientOptions clientOptions(Map<String, Object> arguments) throws Exception {
        OpenAIEmbeddingModelConnection connection = connection(arguments);
        try {
            OpenAIClient client = (OpenAIClient) readField(connection, "client");
            return (ClientOptions) readField(client, "clientOptions");
        } finally {
            connection.close();
        }
    }

    private static Object readField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    @Test
    @DisplayName("Omitted options use the declared defaults")
    void testDefaultsReachClient() throws Exception {
        ClientOptions options = clientOptions(Map.of("api_key", "test-key"));
        assertThat(options.apiKey()).contains("test-key");
        assertThat(options.baseUrl()).isEqualTo("https://api.openai.com/v1");
        assertThat(options.timeout().request()).isEqualTo(Duration.ofSeconds(30));
        assertThat(options.maxRetries()).isEqualTo(3);
        assertThat(options.headers().values("OpenAI-Organization")).isEmpty();
        assertThat(options.headers().values("OpenAI-Project")).isEmpty();
        assertThat(options.queryParams().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("Explicit options reach the client, base_url without validation")
    void testExplicitOptionsReachClient() throws Exception {
        ClientOptions options =
                clientOptions(
                        Map.of(
                                "api_key",
                                "test-key",
                                "base_url",
                                "http://host/v1#f",
                                "max_retries",
                                0,
                                "default_query",
                                Map.of("route", "shared"),
                                "default_headers",
                                Map.of(
                                        "OpenAI-Organization",
                                        "org-1",
                                        "X-Space",
                                        "a b",
                                        "X-Tab",
                                        "a\tb",
                                        "X-Empty",
                                        "")));
        assertThat(options.baseUrl()).isEqualTo("http://host/v1#f");
        assertThat(options.maxRetries()).isZero();
        assertThat(options.queryParams().values("route")).containsExactly("shared");
        assertThat(options.headers().values("OpenAI-Organization")).containsExactly("org-1");
        assertThat(options.headers().values("X-Space")).containsExactly("a b");
        assertThat(options.headers().values("X-Tab")).containsExactly("a\tb");
        assertThat(options.headers().values("X-Empty")).containsExactly("");
    }

    static Stream<Arguments> validTimeouts() {
        return Stream.of(
                // 0 disables the timeout, so a sub-millisecond value must not become 0.
                Arguments.of(0, Duration.ZERO),
                Arguments.of("1 us", Duration.ofMillis(1)),
                Arguments.of("1500 us", Duration.ofMillis(2)),
                Arguments.of(Integer.MAX_VALUE, Duration.ofMillis(Integer.MAX_VALUE)));
    }

    @ParameterizedTest
    @MethodSource("validTimeouts")
    @DisplayName("timeout applies to every phase, rounded up to whole milliseconds")
    void testTimeoutReachesClient(Object timeout, Duration expected) throws Exception {
        ClientOptions options = clientOptions(Map.of("api_key", "test-key", "timeout", timeout));
        assertThat(options.timeout().connect()).isEqualTo(expected);
        assertThat(options.timeout().read()).isEqualTo(expected);
        assertThat(options.timeout().write()).isEqualTo(expected);
        assertThat(options.timeout().request()).isEqualTo(expected);
    }

    static Stream<Arguments> invalidParameters() {
        String stringHeaders = "default_headers: expected string names and values";
        return Stream.of(
                Arguments.of("api_key", null, "api_key: required option is missing"),
                Arguments.of("api_key", " ", "api_key: value must not be blank"),
                Arguments.of("api_key", List.of(SECRET), "api_key: expected a string"),
                Arguments.of("base_url", null, "base_url: explicit null"),
                Arguments.of("base_url", " ", "base_url: value must not be blank"),
                Arguments.of("base_url", 8080, "base_url: expected a string"),
                Arguments.of(
                        "default_query",
                        Map.of("version", 1),
                        "default_query: expected string names and values"),
                Arguments.of("default_headers", "x", "default_headers: "),
                Arguments.of("default_headers", Map.of("X-Key", 5), stringHeaders),
                Arguments.of("default_headers", Map.of(5, "x"), stringHeaders),
                Arguments.of("organization", "org-1", "Unknown resource parameter: organization"),
                Arguments.of("project", "proj-1", "Unknown resource parameter: project"),
                Arguments.of("timeout", null, "timeout: explicit null"),
                Arguments.of("timeout", -1, "timeout: "),
                Arguments.of("timeout", "soon", "timeout: "),
                Arguments.of("max_retries", null, "max_retries: explicit null"),
                Arguments.of("max_retries", -1, "max_retries: value is below"),
                Arguments.of("max_retries", 1.5, "max_retries: "),
                Arguments.of("request_timeout", 5, "Unknown resource parameter: request_timeout"),
                Arguments.of("model", "m", "Unknown resource parameter: model"));
    }

    @ParameterizedTest
    @MethodSource("invalidParameters")
    @DisplayName("Invalid and unknown parameters are named without showing the API key")
    void testInvalidParameterRejected(String key, Object value, String message) {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("api_key", SECRET);
        arguments.put(key, value);
        assertValueFree(catchThrowable(() -> connection(arguments)), key, message);
    }

    @Test
    @DisplayName("Nested header values and misspelled keys never leak in errors or causes")
    void testNestedHeadersAndUnknownKeysNeverLeakValues() {
        Map<String, Object> nestedHeader = new HashMap<>();
        nestedHeader.put("api_key", SECRET);
        nestedHeader.put("default_headers", Map.of("X-Key", Map.of("secret", SECRET)));
        assertValueFree(
                catchThrowable(() -> connection(nestedHeader)),
                "default_headers",
                "default_headers: expected string names and values");

        Map<String, Object> misspelled = new HashMap<>();
        misspelled.put("api_key", SECRET);
        misspelled.put("api_keey", SECRET);
        assertValueFree(
                catchThrowable(() -> connection(misspelled)),
                "api_keey",
                "Unknown resource parameter: api_keey");

        Map<String, Object> wrongType = new HashMap<>();
        wrongType.put("api_key", SECRET);
        wrongType.put("timeout", SECRET);
        assertValueFree(
                catchThrowable(() -> connection(wrongType)),
                "timeout",
                "timeout: expected a duration");
    }

    private static void assertValueFree(Throwable error, String key, String message) {
        assertThat(error)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message)
                .hasMessageNotContaining(SECRET);
        Throwable cause = error.getCause();
        while (cause != null) {
            assertThat(cause.getMessage()).doesNotContain(SECRET);
            cause = cause.getCause();
        }
    }

    @Test
    @DisplayName("An oversized timeout is rejected without showing the value")
    void testOversizedTimeoutRejectedWithoutValue() {
        assertThatThrownBy(
                        () ->
                                connection(
                                        Map.of(
                                                "api_key",
                                                "test-key",
                                                "timeout",
                                                Duration.ofMillis(Integer.MAX_VALUE)
                                                        .plusNanos(1_000))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("timeout: expected a duration from 0 ms to 2147483647 ms");
    }
}
