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

package org.apache.flink.agents.plan.contextmanagement;

import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for the agent's default {@link ContextManagementPolicy}, read from its configuration. */
class ContextManagementConfigurationTest {

    private static final String KEY = "context-management.tool-results.max-chars";

    @Test
    void theOptionSetsTheLimitOfTheDefaultPolicy() {
        AgentConfiguration typed = new AgentConfiguration();
        assertThat(ContextManagementPolicy.fromConfiguration(typed))
                .isEqualTo(ContextManagementPolicy.disabled());
        typed.set(AgentExecutionOptions.CONTEXT_MANAGEMENT_TOOL_RESULTS_MAX_CHARS, 8000);
        // A value from a configuration file is text.
        AgentConfiguration written = new AgentConfiguration(Map.of(KEY, "8000"));

        ContextManagementPolicy expected =
                ContextManagementPolicy.builder().toolResultMaxChars(8000).build();
        assertThat(ContextManagementPolicy.fromConfiguration(typed)).isEqualTo(expected);
        assertThat(ContextManagementPolicy.fromConfiguration(written)).isEqualTo(expected);
    }

    @Test
    void aValueThatIsNotALimitIsReportedByItsConfigurationKey() {
        assertThatThrownBy(
                        () ->
                                ContextManagementPolicy.fromConfiguration(
                                        new AgentConfiguration(Map.of(KEY, 50))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(KEY + " must be at least 100, got 50");
        for (String notALimit : new String[] {"many", "3000000000"}) {
            assertThatThrownBy(
                            () ->
                                    ContextManagementPolicy.fromConfiguration(
                                            new AgentConfiguration(Map.of(KEY, notALimit))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(
                            KEY
                                    + " must be an integer between 100 and 2147483647, got '"
                                    + notALimit
                                    + "'");
        }
    }
}
