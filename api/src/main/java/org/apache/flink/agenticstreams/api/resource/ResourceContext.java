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

package org.apache.flink.agenticstreams.api.resource;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.tools.Tool;

import java.util.Collections;
import java.util.List;

/**
 * Capabilities available to a {@link Resource} during execution.
 *
 * <p>Mirrors the Python {@code flink_agentic_streams.api.resource_context.ResourceContext}.
 */
@Stable(since = ApiVersions.V1_0_0)
public interface ResourceContext {

    /**
     * Gets a resource visible in the current scope, including inherited resources.
     *
     * @throws Exception if the resource cannot be found or initialized
     */
    Resource getResource(String name, ResourceType type) throws Exception;

    /**
     * Gets a tool view of a subagent in this scope. Across languages, the view may expose only
     * metadata while the owning runtime executes the tool.
     *
     * @param subagentName the AGENT resource name, without the callable prefix
     * @throws UnsupportedOperationException if this context does not support subagent tools
     */
    @Experimental(since = ApiVersions.V1_0_0)
    Tool getSubagentTool(String subagentName) throws Exception;

    /**
     * Generate the available skills prompt for the given skill names.
     *
     * <p>Returns an empty string if no skills are configured.
     */
    String generateAvailableSkillsPrompt(List<String> skillNames) throws Exception;

    /**
     * Return absolute directory paths for the given skill names.
     *
     * <p>Returns an empty list if no skills are configured or none of the requested skills are
     * filesystem-backed.
     */
    List<String> getSkillDirs(List<String> skillNames) throws Exception;

    /**
     * Resolve skill names from the given source specifications.
     *
     * <p>At plan time, a descriptor may record a set of {@link SkillSourceSpec} entries as a marker
     * meaning "all skills from these sources." At runtime, this method resolves the marker into
     * actual skill names by looking up the sources in the agent's {@code SkillManager}.
     *
     * <p>Returns an empty list if no skills are configured or the sources are not loaded.
     */
    @Internal
    default List<String> resolveSkillNamesForSources(List<SkillSourceSpec> sources)
            throws Exception {
        return Collections.emptyList();
    }
}
