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

package org.apache.flink.agenticstreams.runtime.resource;

import org.apache.flink.agenticstreams.api.resource.Resource;

import java.util.List;

/** The resources registered by one MCP server before scope-specific hooks are applied. */
public final class MCPDiscoveryResult {
    private final List<Resource> tools;
    private final List<Resource> prompts;

    MCPDiscoveryResult(List<Resource> tools, List<Resource> prompts) {
        this.tools = List.copyOf(tools);
        this.prompts = List.copyOf(prompts);
    }

    public List<Resource> getTools() {
        return tools;
    }

    public List<Resource> getPrompts() {
        return prompts;
    }
}
