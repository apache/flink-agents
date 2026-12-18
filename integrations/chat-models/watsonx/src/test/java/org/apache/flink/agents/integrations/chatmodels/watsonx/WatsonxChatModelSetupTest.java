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
package org.apache.flink.agents.integrations.chatmodels.watsonx;

import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit tests for {@link WatsonxChatModelSetup}. */
class WatsonxChatModelSetupTest {

    private static final ResourceContext NOOP =
            TestResourceContexts.fromGetResource((a, b) -> null);

    private static WatsonxChatModelSetup setup(Map<String, Object> arguments) {
        ResourceDescriptor.Builder builder =
                ResourceDescriptor.Builder.newBuilder(WatsonxChatModelSetup.class.getName())
                        .addInitialArgument("connection", "watsonx");
        arguments.forEach(builder::addInitialArgument);
        return new WatsonxChatModelSetup(builder.build(), NOOP);
    }

    @Test
    void testDefaultModel() {
        assertThat(setup(Map.of()).getParameters())
                .containsEntry("model", WatsonxChatModelSetup.DEFAULT_MODEL)
                .containsEntry("extract_reasoning", false)
                .doesNotContainKeys("temperature", "max_completion_tokens", "additional_kwargs");
    }

    @Test
    void nullModelUsesDefaultAndExtrasAreIsolated() {
        Map<String, Object> seed = new HashMap<>(Map.of("value", 7));
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("model", null);
        arguments.put("additional_kwargs", Map.of("metadata", seed));
        WatsonxChatModelSetup setup = setup(arguments);

        seed.clear();
        Map<String, Object> first = setup.getParameters();
        assertThat(first.get("model")).isEqualTo(WatsonxChatModelSetup.DEFAULT_MODEL);
        assertThat(first.get("metadata")).isEqualTo(Map.of("value", 7));
        ((Map<?, ?>) first.get("metadata")).clear();
        assertThat(setup.getParameters().get("metadata")).isEqualTo(Map.of("value", 7));
    }

    @ParameterizedTest
    @ValueSource(strings = {"extract_reasoning", "additional_kwargs"})
    void rejectsNullForDefaultedOptions(String option) {
        assertThatThrownBy(() -> setup(Collections.singletonMap(option, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(option);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "model_id",
                "messages",
                "tools",
                "project_id",
                "space_id",
                "output_schema",
                "additional_kwargs"
            })
    void rejectsRequestOwnedFieldsInExtras(String option) {
        assertThatThrownBy(() -> setup(Map.of("additional_kwargs", Map.of(option, "override"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(option);
    }

    @Test
    void rejectsUnknownOrConflictingSetupOptions() {
        for (Map.Entry<String, ?> option :
                List.of(
                        entry("max_token", 10),
                        entry("model", 42),
                        entry("extract_reasoning", "yes"),
                        entry("additional_kwargs", Map.of(1, "x")))) {
            assertThatThrownBy(() -> setup(Map.of(option.getKey(), option.getValue())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(option.getKey());
        }
    }

    @Test
    void pointsLegacyTokenLimitsToTheNewOption() {
        Map<String, Object> legacy = Map.of("max_tokens", 10);
        for (Map<String, Object> arguments :
                List.<Map<String, Object>>of(legacy, Map.of("additional_kwargs", legacy))) {
            assertThatThrownBy(() -> setup(arguments))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("max_tokens")
                    .hasMessageContaining("max_completion_tokens");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void testBlankModelRejected(String model) {
        assertThatThrownBy(() -> setup(Map.of("model", model)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Chat model setup model must not be blank.");
    }

    @Test
    void testConfiguredParameters() {
        Map<String, Object> arguments =
                Map.ofEntries(
                        entry("model", "ibm/granite-3-3-8b-instruct"),
                        entry("temperature", 0.2),
                        entry("max_completion_tokens", Integer.MAX_VALUE),
                        entry("extract_reasoning", true),
                        entry("additional_kwargs", Map.of("top_p", 0.9, "seed", 7)));
        assertThat(setup(arguments).getParameters())
                .containsEntry("model", "ibm/granite-3-3-8b-instruct")
                .containsEntry("temperature", 0.2)
                .containsEntry("max_completion_tokens", Integer.MAX_VALUE)
                .containsEntry("extract_reasoning", true)
                .containsEntry("top_p", 0.9)
                .containsEntry("seed", 7)
                .doesNotContainKey("additional_kwargs");
    }

    @Test
    void extrasWinBeforeParsingAndValidation() {
        Map<String, Object> extras =
                Map.ofEntries(
                        entry("model", "custom"),
                        entry("temperature", "2"),
                        entry("max_completion_tokens", "0"),
                        entry("extract_reasoning", "true"),
                        entry("seed", "7"));
        WatsonxChatModelSetup setup =
                setup(
                        Map.ofEntries(
                                entry("model", 1),
                                entry("temperature", -1),
                                entry("max_completion_tokens", "invalid"),
                                entry("extract_reasoning", "invalid"),
                                entry("additional_kwargs", extras)));
        assertThat(setup.getModel()).isEqualTo("custom");
        assertThat(setup.getParameters())
                .containsEntry("model", "custom")
                .containsEntry("temperature", 2.0)
                .containsEntry("max_completion_tokens", 0)
                .containsEntry("extract_reasoning", true)
                .containsEntry("seed", "7")
                .doesNotContainKey("additional_kwargs");
    }

    @ParameterizedTest
    @ValueSource(strings = {"temperature", "max_completion_tokens"})
    void extrasCanClearOptionalParameters(String key) {
        Map<String, Object> extras = Collections.singletonMap(key, null);
        WatsonxChatModelSetup setup = setup(Map.of(key, 1, "additional_kwargs", extras));
        assertThat(setup.getParameters()).doesNotContainKey(key);
    }

    @Test
    @DisplayName("Out-of-range and non-finite temperatures are rejected")
    void testTemperatureValidation() {
        for (double invalid : new double[] {-0.1, 2.5, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatThrownBy(() -> setup(Map.of("temperature", invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("temperature");
        }
    }

    @Test
    void testMaxCompletionTokensValidation() {
        for (Number invalid :
                new Number[] {-1, 1.0, 1.5, 2147483648L, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatThrownBy(() -> setup(Map.of("max_completion_tokens", invalid)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("max_completion_tokens");
        }
        assertThatThrownBy(
                        () ->
                                setup(
                                        Map.of(
                                                "max_completion_tokens",
                                                10,
                                                "additional_kwargs",
                                                Map.of("max_completion_tokens", -1))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_completion_tokens");
    }
}
