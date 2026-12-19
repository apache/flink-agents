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

package org.apache.flink.agents.api.chat.contextmanagement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link ContextManagementPolicy}. */
class ContextManagementPolicyTest {

    private static final ObjectMapper MAPPER = JacksonMapperFactory.builder().build();

    @Test
    void aPolicyHoldsTheLimitItWasBuiltWith() throws Exception {
        ContextManagementPolicy policy =
                ContextManagementPolicy.builder().toolResultMaxChars(8000).build();

        assertThat(policy.getToolResultMaxChars()).isEqualTo(8000);
        assertThat(policy)
                .isEqualTo(ContextManagementPolicy.builder().toolResultMaxChars(8000).build())
                .isNotEqualTo(ContextManagementPolicy.builder().toolResultMaxChars(9000).build());

        String json = MAPPER.writeValueAsString(policy);
        assertThat(json).isEqualTo("{\"tool_result_max_chars\":8000}");
        assertThat(MAPPER.readValue(json, ContextManagementPolicy.class)).isEqualTo(policy);
    }

    @Test
    void aPolicyHoldsTheMaskingItWasBuiltWith() throws Exception {
        ContextManagementPolicy policy =
                ContextManagementPolicy.builder()
                        .toolResultMaskStepRounds(5)
                        .toolResultKeepLastRounds(3)
                        .toolResultMaxChars(8000)
                        .build();

        assertThat(policy.getToolResultKeepLastRounds()).isEqualTo(3);
        assertThat(policy.getToolResultMaskStepRounds()).isEqualTo(5);
        assertThat(policy)
                .isNotEqualTo(ContextManagementPolicy.builder().toolResultMaxChars(8000).build())
                .isNotEqualTo(
                        ContextManagementPolicy.builder()
                                .toolResultMaxChars(8000)
                                .toolResultKeepLastRounds(3)
                                .build())
                .isNotEqualTo(
                        ContextManagementPolicy.builder()
                                .toolResultMaxChars(8000)
                                .toolResultKeepLastRounds(4)
                                .toolResultMaskStepRounds(5)
                                .build());

        String json = MAPPER.writeValueAsString(policy);
        assertThat(json)
                .isEqualTo(
                        "{\"tool_result_max_chars\":8000,\"tool_result_keep_last_rounds\":3,"
                                + "\"tool_result_mask_step_rounds\":5}");
        assertThat(MAPPER.readValue(json, ContextManagementPolicy.class)).isEqualTo(policy);
    }

    @Test
    void maskingWithoutAStepHasNoStepSet() throws Exception {
        ContextManagementPolicy policy =
                ContextManagementPolicy.builder().toolResultKeepLastRounds(3).build();

        assertThat(policy.getToolResultMaskStepRounds()).isNull();
        assertThat(policy.getToolResultMaxChars()).isNull();
        assertThat(MAPPER.writeValueAsString(policy))
                .isEqualTo("{\"tool_result_keep_last_rounds\":3}");
    }

    @Test
    void theDisabledPolicyHasNothingSet() throws Exception {
        ContextManagementPolicy disabled = ContextManagementPolicy.disabled();

        assertThat(disabled.getToolResultMaxChars()).isNull();
        assertThat(disabled.getToolResultKeepLastRounds()).isNull();
        assertThat(disabled.getToolResultMaskStepRounds()).isNull();
        assertThat(disabled).isEqualTo(ContextManagementPolicy.builder().build());

        // In JSON it is an empty object, and a field that is null is a field that is not set.
        assertThat(MAPPER.writeValueAsString(disabled)).isEqualTo("{}");
        for (String json : new String[] {"{}", "{\"tool_result_max_chars\":null}"}) {
            assertThat(MAPPER.readValue(json, ContextManagementPolicy.class)).isEqualTo(disabled);
        }
    }

    @Test
    void aLimitBelowTheMinimumIsRejected() {
        assertThatThrownBy(() -> ContextManagementPolicy.builder().toolResultMaxChars(99).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("tool_result_max_chars must be at least 100, got 99");
        assertThatThrownBy(
                        () ->
                                MAPPER.readValue(
                                        "{\"tool_result_max_chars\":99}",
                                        ContextManagementPolicy.class))
                .hasMessageContaining("tool_result_max_chars must be at least 100, got 99");
    }

    @Test
    void aNumberOfRoundsBelowOneIsRejected() {
        assertThatThrownBy(
                        () -> ContextManagementPolicy.builder().toolResultKeepLastRounds(0).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("tool_result_keep_last_rounds must be at least 1, got 0");
        assertThatThrownBy(
                        () ->
                                ContextManagementPolicy.builder()
                                        .toolResultKeepLastRounds(3)
                                        .toolResultMaskStepRounds(0)
                                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("tool_result_mask_step_rounds must be at least 1, got 0");
        assertThatThrownBy(
                        () ->
                                MAPPER.readValue(
                                        "{\"tool_result_keep_last_rounds\":-1}",
                                        ContextManagementPolicy.class))
                .hasMessageContaining("tool_result_keep_last_rounds must be at least 1, got -1");
    }

    @Test
    void aStepOfMaskingIsRejectedWithoutMasking() {
        String reason =
                "tool_result_mask_step_rounds is set without tool_result_keep_last_rounds,"
                        + " which switches masking on";
        assertThatThrownBy(
                        () -> ContextManagementPolicy.builder().toolResultMaskStepRounds(5).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(reason);
        assertThatThrownBy(
                        () ->
                                MAPPER.readValue(
                                        "{\"tool_result_mask_step_rounds\":5}",
                                        ContextManagementPolicy.class))
                .hasMessageContaining(reason);
    }

    @Test
    void jsonWithAFieldThatIsNotOfAPolicyIsRejected() {
        assertThatThrownBy(
                        () ->
                                MAPPER.readValue(
                                        "{\"max_chars\":8000}", ContextManagementPolicy.class))
                .isInstanceOf(UnrecognizedPropertyException.class);
    }
}
