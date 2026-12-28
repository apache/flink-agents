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
package org.apache.flink.agenticstreams.integrations.chatmodels.ollama;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.github.ollama4j.models.request.OllamaChatEndpointCaller;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.api.yaml.spec.DescriptorSpec;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mockConstruction;

/** Checks numeric timeouts through declarations and SDK request configuration. */
class OllamaTimeoutConfigurationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void passesConfiguredHostAndTimeoutToSdk() {
        String host = "http://ollama.internal:11435";
        try (MockedConstruction<OllamaChatEndpointCaller> callers =
                mockConstruction(
                        OllamaChatEndpointCaller.class,
                        (mock, context) ->
                                assertThat(context.arguments())
                                        .isEqualTo(Arrays.asList(host, null, 7L)))) {
            new OllamaChatModelConnection(
                    new ResourceDescriptor(
                            OllamaChatModelConnection.class.getName(),
                            Map.of("host", host, "timeout", 7)),
                    null);
            assertThat(callers.constructed()).hasSize(1);
        }
    }

    @Test
    void rejectsUnknownParameters() {
        ResourceDescriptor descriptor =
                new ResourceDescriptor(
                        OllamaChatModelConnection.class.getName(),
                        Map.of("host", "http://localhost:11434", "request_timeout", 5));
        assertThatThrownBy(() -> new OllamaChatModelConnection(descriptor, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("request_timeout");
    }

    @Test
    void requiresNonEmptyHost() {
        for (Map<String, Object> arguments :
                List.of(
                        Map.<String, Object>of(),
                        Collections.<String, Object>singletonMap("host", null),
                        Map.<String, Object>of("host", ""))) {
            ResourceDescriptor descriptor =
                    new ResourceDescriptor(OllamaChatModelConnection.class.getName(), arguments);
            assertThatThrownBy(() -> new OllamaChatModelConnection(descriptor, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("host");
        }
    }

    @Test
    void absentTimeoutUsesDefault() throws Exception {
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(OllamaChatModelConnection.class.getName())
                        .addInitialArgument("host", "http://localhost:11434")
                        .build();
        OllamaChatModelConnection connection = new OllamaChatModelConnection(descriptor, null);
        try {
            assertThat(sdkTimeout(connection)).isEqualTo(60);
        } finally {
            connection.close();
        }
    }

    @Test
    void rejectsExplicitNullTimeout() throws Exception {
        for (ResourceDescriptor input : directAndJsonDescriptors(null)) {
            assertThatThrownBy(() -> new OllamaChatModelConnection(input, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("timeout")
                    .hasMessageContaining("explicit null");
        }
    }

    @Test
    void directAndJsonDeclarationsReachSdk() throws Exception {
        for (Object value : List.of(1, 60L, "7", (long) Integer.MAX_VALUE + 1)) {
            long expected = Long.parseLong(value.toString());
            for (ResourceDescriptor input : directAndJsonDescriptors(value)) {
                OllamaChatModelConnection connection = new OllamaChatModelConnection(input, null);
                try {
                    assertThat(sdkTimeout(connection)).as("timeout %s", value).isEqualTo(expected);
                } finally {
                    connection.close();
                }
            }
        }
    }

    @Test
    void rejectsInvalidNumericValues() {
        for (Object value :
                List.of(
                        -1,
                        -0.5,
                        1.5,
                        Double.NaN,
                        Double.POSITIVE_INFINITY,
                        3.0,
                        new BigDecimal("1500.0"),
                        true,
                        new BigInteger("9223372036854775808"),
                        new BigDecimal("1.0000000000000000001"),
                        0)) {
            assertThatThrownBy(() -> new OllamaChatModelConnection(descriptor(value), null))
                    .as("timeout %s", value)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("timeout");
        }
    }

    @Test
    void invalidTimeoutNeverEchoesValueOrCause() {
        String secret = "{{SECRET_6hc1s3gb}}";
        Throwable error =
                catchThrowable(() -> new OllamaChatModelConnection(descriptor(secret), null));
        assertThat(error)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout")
                .hasMessageNotContaining(secret)
                .hasNoCause();
    }

    @Test
    void yamlNumericTypesReachSdk() throws Exception {
        for (long value : new long[] {60, 2147483648L}) {
            String yaml =
                    "name: connection\nclazz: "
                            + OllamaChatModelConnection.class.getName()
                            + "\ntype: java\nhost: http://localhost:11434\ntimeout: "
                            + value;
            DescriptorSpec spec =
                    new ObjectMapper(new YAMLFactory()).readValue(yaml, DescriptorSpec.class);
            OllamaChatModelConnection connection =
                    new OllamaChatModelConnection(
                            YamlLoader.buildDescriptor(spec, ResourceType.CHAT_MODEL_CONNECTION),
                            null);
            try {
                assertThat(sdkTimeout(connection)).isEqualTo(value);
            } finally {
                connection.close();
            }
        }
    }

    private static List<ResourceDescriptor> directAndJsonDescriptors(Object timeout)
            throws Exception {
        ResourceDescriptor descriptor = descriptor(timeout);
        return List.of(
                descriptor,
                JSON.readValue(JSON.writeValueAsString(descriptor), ResourceDescriptor.class));
    }

    private static ResourceDescriptor descriptor(Object timeout) {
        return ResourceDescriptor.Builder.newBuilder(OllamaChatModelConnection.class.getName())
                .addInitialArgument("host", "http://localhost:11434")
                .addInitialArgument("timeout", timeout)
                .build();
    }

    private static long sdkTimeout(OllamaChatModelConnection connection) throws Exception {
        Object caller = field(connection, "caller");
        Method builder =
                caller.getClass()
                        .getSuperclass()
                        .getDeclaredMethod("getRequestBuilderDefault", URI.class);
        builder.setAccessible(true);
        HttpRequest request =
                ((HttpRequest.Builder)
                                builder.invoke(
                                        caller, URI.create("http://localhost:11434/api/chat")))
                        .build();
        return request.timeout().orElseThrow().getSeconds();
    }

    private static Object field(Object target, String name) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                // Continue with inherited SDK fields.
            }
        }
        throw new NoSuchFieldException(name);
    }
}
