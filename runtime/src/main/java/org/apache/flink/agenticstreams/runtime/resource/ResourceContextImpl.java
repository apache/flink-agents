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

import org.apache.flink.agenticstreams.api.configuration.ReadableConfiguration;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.plan.subagent.SubagentConstants;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agenticstreams.runtime.skill.SkillManager;
import org.apache.flink.agenticstreams.runtime.skill.repository.SkillMaterializer;

import javax.annotation.Nullable;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Default {@link ResourceContext} implementation that delegates resource lookup to a {@link
 * BiFunction} (typically the underlying {@code ResourceCache::getResource}).
 *
 * <p>Mirrors the Python {@code flink_agentic_streams.runtime.resource_context.ResourceContextImpl}.
 * The skill methods lazily build a {@link SkillManager} from the {@code _skills_config} resource —
 * if no such resource is registered they return safe defaults (empty string / empty list).
 */
public class ResourceContextImpl implements ResourceContext, AutoCloseable {

    private final BiFunction<String, ResourceType, Resource> getResource;
    private final ClassLoader classLoader;
    private final Map<String, MCPDiscoveryResult> mcpResources = new HashMap<>();

    @Nullable private SkillManager skillManager;
    private boolean skillManagerInitialized;
    private boolean inheritedSkills;
    private final Supplier<PythonInterpreterManager> interpreterManagerSupplier;
    private final ReadableConfiguration config;

    /**
     * Construct a context with explicit resource lookup, class loader, interpreter supplier and
     * agent configuration. The interpreter is resolved lazily when skills are first used, after
     * bridge setup. The cache supplies the effective configuration, including inherited settings.
     */
    public ResourceContextImpl(
            BiFunction<String, ResourceType, Resource> getResource,
            ClassLoader classLoader,
            Supplier<PythonInterpreterManager> interpreterManagerSupplier,
            ReadableConfiguration config) {
        this.getResource = getResource;
        this.classLoader = classLoader;
        this.interpreterManagerSupplier = interpreterManagerSupplier;
        this.config = Objects.requireNonNull(config);
    }

    @Override
    public Resource getResource(String name, ResourceType type) throws Exception {
        try {
            return getResource.apply(name, type);
        } catch (RuntimeException e) {
            if (e.getCause() instanceof Exception) {
                throw (Exception) e.getCause();
            }
            throw e;
        }
    }

    /** Retain the exact instances registered at startup, before applying any scope's hooks. */
    public void registerMcpResources(
            String serverName, List<Resource> tools, List<Resource> prompts) {
        mcpResources.put(serverName, new MCPDiscoveryResult(tools, prompts));
    }

    public MCPDiscoveryResult getMcpResources(String serverName) {
        MCPDiscoveryResult result = mcpResources.get(serverName);
        if (result == null) {
            throw new IllegalStateException(
                    "MCP server '" + serverName + "' has not been discovered");
        }
        return result;
    }

    @Override
    public Tool getSubagentTool(String subagentName) throws Exception {
        return (Tool)
                getResource(SubagentConstants.TOOL_NAME_PREFIX + subagentName, ResourceType.TOOL);
    }

    @Override
    public String generateAvailableSkillsPrompt(List<String> skillNames) throws Exception {
        SkillManager manager = ensureSkillManager();
        return manager == null ? "" : manager.generateDiscoveryPrompt(skillNames);
    }

    @Override
    public List<String> getSkillDirs(List<String> skillNames) throws Exception {
        SkillManager manager = ensureSkillManager();
        return manager == null ? Collections.emptyList() : manager.getSkillDirs(skillNames);
    }

    @Override
    public List<String> resolveSkillNamesForSources(List<SkillSourceSpec> sources)
            throws Exception {
        SkillManager manager = ensureSkillManager();
        return manager == null ? Collections.emptyList() : manager.getSkillNamesForSources(sources);
    }

    /**
     * Returns the cached {@link SkillManager} for this context, or {@code null} if not configured.
     */
    @Nullable
    public synchronized SkillManager getSkillManager() throws Exception {
        return ensureSkillManager();
    }

    @Nullable
    private synchronized SkillManager ensureSkillManager() throws Exception {
        if (!skillManagerInitialized) {
            skillManager = createSkillManager();
            skillManagerInitialized = true;
        }
        return skillManager;
    }

    @Nullable
    private SkillManager createSkillManager() throws Exception {
        Skills skills;
        try {
            Resource r = getResource(Skills.SKILLS_CONFIG, ResourceType.SKILLS);
            if (!(r instanceof Skills)) {
                return null;
            }
            skills = (Skills) r;
        } catch (Exception e) {
            // No skills config registered — that's fine, return null.
            return null;
        }
        // An inherited configuration and its materializations belong to the same parent scope.
        ResourceContext owner = skills.getResourceContext();
        if (owner != this && owner instanceof ResourceContextImpl) {
            inheritedSkills = true;
            return ((ResourceContextImpl) owner).getSkillManager();
        }
        return new SkillManager(
                skills,
                classLoader,
                interpreterManagerSupplier.get(),
                SkillMaterializer.Limits.fromConfig(config));
    }

    /**
     * Close the lazily-cached {@link SkillManager}, releasing every materialized temp directory
     * owned by its repositories. Idempotent. Called via {@code ResourceCache.close()} on operator
     * close, including during Flink failover when the JVM stays up.
     */
    @Override
    public synchronized void close() throws Exception {
        mcpResources.clear();
        if (skillManager != null) {
            try {
                if (!inheritedSkills) {
                    skillManager.close();
                }
            } finally {
                skillManager = null;
                inheritedSkills = false;
                skillManagerInitialized = false;
            }
        }
    }
}
