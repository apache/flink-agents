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
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agenticstreams.runtime.skill.SkillManager;
import org.apache.flink.agenticstreams.runtime.skill.repository.SkillMaterializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Default {@link ResourceContext} backed by the current scope's {@link ResourceCache}.
 *
 * <p>Mirrors the Python {@code flink_agentic_streams.runtime.resource_context.ResourceContextImpl}.
 * The skill methods lazily build a {@link SkillManager} from the {@code _skills_config} resource —
 * if no such resource is registered they return safe defaults (empty string / empty list).
 *
 * <p>Threading: this class takes no locks. The skill state is published atomically; concurrent
 * first users may each build a {@link SkillManager}, but exactly one is published and the others
 * are closed by the thread that built them. A build that completes after {@link #close()} is closed
 * and fails with an {@link IllegalStateException}; the next call rebuilds. A scope that inherits
 * its skills configuration re-reads the owning scope's manager on every call.
 */
public class ResourceContextImpl implements ResourceContext, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ResourceContextImpl.class);

    private final ResourceCache resourceCache;
    private final ClassLoader classLoader;
    private final Map<String, MCPDiscoveryResult> mcpResources = new ConcurrentHashMap<>();

    private final AtomicReference<SkillState> skillState =
            new AtomicReference<>(SkillState.uninitialized());
    private final Supplier<PythonInterpreterManager> interpreterManagerSupplier;
    private final ReadableConfiguration config;

    /**
     * The cache supplies the effective configuration, including inherited settings. The interpreter
     * is resolved lazily when skills are first used, after bridge setup.
     */
    public ResourceContextImpl(
            ResourceCache resourceCache,
            ClassLoader classLoader,
            Supplier<PythonInterpreterManager> interpreterManagerSupplier,
            ReadableConfiguration config) {
        this.resourceCache = resourceCache;
        this.classLoader = classLoader;
        this.interpreterManagerSupplier = interpreterManagerSupplier;
        this.config = Objects.requireNonNull(config);
    }

    @Override
    public Resource getResource(String name, ResourceType type) throws Exception {
        return resourceCache.getResource(name, type);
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
     * Returns the {@link SkillManager} for this context, or {@code null} if not configured. A scope
     * that inherits its skills configuration returns the owning scope's current manager.
     */
    @Nullable
    public SkillManager getSkillManager() throws Exception {
        return ensureSkillManager();
    }

    @Nullable
    private SkillManager ensureSkillManager() throws Exception {
        SkillState current = skillState.get();
        switch (current.kind) {
            case NONE:
                return null;
            case OWNED:
                return current.manager;
            case INHERITED:
                return current.owner.getSkillManager();
            default:
                return initializeSkillManager(current);
        }
    }

    @Nullable
    private SkillManager initializeSkillManager(SkillState epoch) throws Exception {
        if (!resourceCache.hasResource(Skills.SKILLS_CONFIG, ResourceType.SKILLS)) {
            return publish(epoch, SkillState.none(epoch), null);
        }
        Skills skills = (Skills) getResource(Skills.SKILLS_CONFIG, ResourceType.SKILLS);
        // An inherited configuration and its materializations belong to the same parent scope.
        ResourceContext owner = skills.getResourceContext();
        if (owner != this && owner instanceof ResourceContextImpl) {
            ResourceContextImpl ownerContext = (ResourceContextImpl) owner;
            SkillManager manager = ownerContext.getSkillManager();
            publish(epoch, SkillState.inherited(epoch, ownerContext), null);
            return manager;
        }
        SkillManager manager =
                new SkillManager(
                        skills,
                        classLoader,
                        interpreterManagerSupplier.get(),
                        SkillMaterializer.Limits.fromConfig(config));
        return publish(epoch, SkillState.owned(epoch, manager), manager);
    }

    /**
     * Publishes {@code candidate} if the state is still {@code epoch}. A losing thread closes only
     * the manager it built, then adopts the winner unless {@link #close()} reset the state.
     */
    @Nullable
    private SkillManager publish(
            SkillState epoch, SkillState candidate, @Nullable SkillManager built) throws Exception {
        if (skillState.compareAndSet(epoch, candidate)) {
            return candidate.manager;
        }
        Exception closeFailure = null;
        if (built != null) {
            try {
                built.close();
            } catch (Exception e) {
                closeFailure = e;
            }
        }
        SkillState current = skillState.get();
        if (current.epoch != epoch) {
            IllegalStateException reset =
                    new IllegalStateException(
                            "Skill state was reset by close() during initialization");
            if (closeFailure != null) {
                reset.addSuppressed(closeFailure);
            }
            throw reset;
        }
        if (closeFailure != null) {
            LOG.warn("Failed to close a duplicate skill manager", closeFailure);
        }
        return current.kind == SkillState.Kind.INHERITED
                ? current.owner.getSkillManager()
                : current.manager;
    }

    /**
     * Close the lazily-cached {@link SkillManager}, releasing every materialized temp directory
     * owned by its repositories. Idempotent. Called via {@code ResourceCache.close()} on operator
     * close, including during Flink failover when the JVM stays up. A manager inherited from
     * another scope is released but not closed; an unconfigured state is kept. Any other state
     * starts a new epoch, so a build still in flight closes its manager and fails.
     */
    @Override
    public void close() throws Exception {
        mcpResources.clear();
        SkillState previous =
                skillState.getAndUpdate(
                        state ->
                                state.kind == SkillState.Kind.NONE
                                        ? state
                                        : SkillState.uninitialized());
        if (previous.kind == SkillState.Kind.OWNED) {
            previous.manager.close();
        }
    }

    /** Immutable skill state. {@code epoch} is the uninitialized state it was derived from. */
    private static final class SkillState {
        private enum Kind {
            UNINITIALIZED,
            NONE,
            OWNED,
            INHERITED
        }

        private final Kind kind;
        private final SkillState epoch;
        @Nullable private final SkillManager manager;
        @Nullable private final ResourceContextImpl owner;

        private SkillState(
                Kind kind,
                @Nullable SkillState epoch,
                @Nullable SkillManager manager,
                @Nullable ResourceContextImpl owner) {
            this.kind = kind;
            this.epoch = epoch == null ? this : epoch;
            this.manager = manager;
            this.owner = owner;
        }

        static SkillState uninitialized() {
            return new SkillState(Kind.UNINITIALIZED, null, null, null);
        }

        static SkillState none(SkillState epoch) {
            return new SkillState(Kind.NONE, epoch, null, null);
        }

        static SkillState owned(SkillState epoch, SkillManager manager) {
            return new SkillState(Kind.OWNED, epoch, manager, null);
        }

        static SkillState inherited(SkillState epoch, ResourceContextImpl owner) {
            return new SkillState(Kind.INHERITED, epoch, null, owner);
        }
    }
}
