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

package org.apache.flink.agenticstreams.api.chat.contextmanagement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import org.apache.flink.agenticstreams.api.utils.JacksonMapperFactory;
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
    void theDisabledPolicyHasNothingSet() throws Exception {
        ContextManagementPolicy disabled = ContextManagementPolicy.disabled();

        assertThat(disabled.getToolResultMaxChars()).isNull();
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
    void jsonWithAFieldThatIsNotOfAPolicyIsRejected() {
        assertThatThrownBy(
                        () ->
                                MAPPER.readValue(
                                        "{\"max_chars\":8000}", ContextManagementPolicy.class))
                .isInstanceOf(UnrecognizedPropertyException.class);
    }
}
