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

package org.apache.flink.agenticstreams.runtime;

import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import java.util.List;

/**
 * A self-contained fake Java MCP server for the YAML discovery near-end-to-end test.
 *
 * <p>It is declared from YAML by its fully-qualified name, so the real plan path instantiates it
 * reflectively through {@code JavaResourceProvider.provide} exactly as it would a user-provided
 * custom MCP server, without any MCP SDK or live endpoint.
 */
public class FakeYamlMCPServer extends Resource {

    private final ResourceDescriptor descriptor;
    private boolean closed;

    public FakeYamlMCPServer(ResourceDescriptor descriptor, ResourceContext context) {
        this.descriptor = descriptor;
    }

    public ResourceDescriptor getDescriptor() {
        return descriptor;
    }

    public boolean isClosed() {
        return closed;
    }

    public List<DiscoveredTool> listTools() {
        return List.of(new DiscoveredTool("yaml_fake_tool"));
    }

    public boolean supportsPrompts() {
        return true;
    }

    public List<DiscoveredPrompt> listPrompts() {
        return List.of(new DiscoveredPrompt("yaml_fake_prompt"));
    }

    @Override
    public void close() {
        closed = true;
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.MCP_SERVER;
    }

    /** Tool advertised by this fake server. */
    public static class DiscoveredTool extends Resource {
        private final String name;
        private final String mcpServerName;

        public DiscoveredTool(String name) {
            this(name, null);
        }

        private DiscoveredTool(String name, String mcpServerName) {
            this.name = name;
            this.mcpServerName = mcpServerName;
        }

        public String getName() {
            return name;
        }

        public String getMcpServerName() {
            return mcpServerName;
        }

        public DiscoveredTool withMcpServerName(String mcpServerName) {
            return new DiscoveredTool(name, mcpServerName);
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.TOOL;
        }
    }

    /** Prompt advertised by this fake server. */
    public static class DiscoveredPrompt extends Resource {
        private final String name;

        public DiscoveredPrompt(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.PROMPT;
        }
    }
}
