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

package org.apache.flink.agents.integrations.mcp;

import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.TestResourceContexts;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Regression tests for MCP server descriptor arguments. */
class MCPDescriptorTest {
    private MCPServer server(String key, Object value) {
        return new MCPServer(
                new ResourceDescriptor(
                        ResourceName.MCP_SERVER,
                        Map.of("endpoint", "http://localhost/mcp", key, value)),
                TestResourceContexts.fromGetResource((name, type) -> null));
    }

    @Test
    void zeroDisablesRetries() {
        assertThat(server("max_retries", 0).getMaxRetries()).isZero();
    }

    @Test
    void fractionalRetryCountIsRejected() {
        assertThatThrownBy(() -> server("maxRetries", 1.75))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max_retries");
    }
}
