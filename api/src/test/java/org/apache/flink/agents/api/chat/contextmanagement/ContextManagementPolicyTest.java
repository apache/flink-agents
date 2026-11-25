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

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for {@link ContextManagementPolicy}. */
class ContextManagementPolicyTest {

    @Test
    void aPolicyHoldsTheLimitItWasBuiltWith() {
        ContextManagementPolicy policy =
                ContextManagementPolicy.builder().toolResultMaxChars(8000).build();

        assertThat(policy.getToolResultMaxChars()).isEqualTo(8000);
        assertThat(policy.toMap()).containsExactly(Map.entry("tool_result_max_chars", 8000));
        assertThat(ContextManagementPolicy.fromMap(policy.toMap())).isEqualTo(policy);
        assertThat(ContextManagementPolicy.fromMap(Map.of("tool_result_max_chars", 8000L)))
                .isEqualTo(policy);
        assertThat(policy)
                .isEqualTo(ContextManagementPolicy.builder().toolResultMaxChars(8000).build())
                .isNotEqualTo(ContextManagementPolicy.builder().toolResultMaxChars(9000).build());
    }

    @Test
    void theDisabledPolicyHasNothingSet() {
        ContextManagementPolicy disabled = ContextManagementPolicy.disabled();

        assertThat(disabled.getToolResultMaxChars()).isNull();
        assertThat(disabled.toMap()).isEmpty();
        assertThat(disabled)
                .isEqualTo(ContextManagementPolicy.builder().build())
                .isEqualTo(ContextManagementPolicy.fromMap(Map.of()));
    }

    @Test
    void aLimitBelowTheMinimumIsRejected() {
        assertThatThrownBy(() -> ContextManagementPolicy.builder().toolResultMaxChars(99).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("tool_result_max_chars must be at least 100, got 99");
    }

    @Test
    void aNullEntryOfTheMapFormIsIgnored() {
        Map<String, Object> map = new HashMap<>();
        map.put("tool_result_max_chars", null);

        assertThat(ContextManagementPolicy.fromMap(map))
                .isEqualTo(ContextManagementPolicy.disabled());
    }

    @Test
    void theMapFormRejectsWhatIsNotAPolicy() {
        assertThatThrownBy(() -> ContextManagementPolicy.fromMap(Map.of("max_chars", 8000)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown context management policy field 'max_chars'");
        for (Object notALimit : new Object[] {"8000", 8000.0, true, 5_000_000_000L}) {
            assertThatThrownBy(
                            () ->
                                    ContextManagementPolicy.fromMap(
                                            Map.of("tool_result_max_chars", notALimit)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(
                            "tool_result_max_chars must be an integer between 100 and 2147483647,"
                                    + " got "
                                    + notALimit
                                    + " ("
                                    + notALimit.getClass().getSimpleName()
                                    + ")");
        }
    }
}
