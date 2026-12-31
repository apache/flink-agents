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

import org.apache.flink.agenticstreams.api.configuration.ReadableConfiguration;
import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.api.tools.MCPServerNameProvider;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agenticstreams.plan.subagent.SubagentConstants;
import org.apache.flink.agenticstreams.plan.tools.FunctionTool;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agenticstreams.runtime.resource.ResourceContextImpl;
import org.apache.flink.agenticstreams.runtime.subagent.SubagentExecutor;
import org.apache.flink.agenticstreams.runtime.subagent.SubagentTool;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.TemporaryClassLoaderContext;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.apache.flink.util.Preconditions.checkState;

/**
 * Lazily resolves and caches Resource instances from ResourceProviders.
 *
 * <p>Resources are created on first access via their provider's {@code provide()} method and cached
 * for subsequent lookups. Supports recursive dependency resolution — a resource can depend on other
 * resources.
 *
 * <p>Async workers can reuse open resources. Only the operator thread or an action worker holding
 * the execution lock can initialize a resource, including its dependencies.
 *
 * <p>Threading: lookups of open resources, sub-agent executors and cached tool views take no lock.
 * Initialization, {@link #put} and {@link #eagerMaterialize} run only on initialization threads
 * (see {@link #canInitializeResources()}), under this cache's own reentrant init lock, and publish
 * a resource only after it has opened. A non-initialization thread that misses a resource, even one
 * being opened concurrently, fails fast instead of waiting, so only initialization threads ever
 * wait on a cache lock. Locks are acquired in the order execution lock, then a child's init lock,
 * then its ancestors' init locks, then the sub-agent executor map: a local resource's {@code
 * open()} may resolve ancestor resources, while a name without a local provider falls back to the
 * parent with no lock held. Nothing may acquire the execution lock or wait for the mailbox thread
 * while holding an init lock. These guarantees cover only the Java cache locks; waits inside the
 * Python bridge are unaffected. {@link #close()} takes no lock and must not run concurrently with
 * use or initialization.
 */
public class ResourceCache implements AutoCloseable {

    private final Map<ResourceType, Map<String, ResourceProvider>> resourceProviders;
    private final Map<ResourceType, Map<String, Resource>> cache = new ConcurrentHashMap<>();
    private final Map<SubagentSetup, SubagentExecutor> subagentExecutors =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private final ReentrantLock initLock = new ReentrantLock();
    private volatile PythonResourceAdapter pythonResourceAdapter;
    private volatile PythonActionExecutor pythonActionExecutor;
    private final ResourceContextImpl resourceContext;
    private final Supplier<PythonInterpreterManager> interpreterManagerSupplier;
    private final ResourceCache parent;
    private final ToolHookResolver toolHookResolver;
    private final ClassLoader userClassLoader;
    private final BooleanSupplier isInitializationThread;

    /**
     * Agent configuration that supplies the skill download/extraction limits. A sub-agent scope
     * without its own config inherits its parent's, so one job uses one set of limits.
     */
    private final ReadableConfiguration config;

    /**
     * Unique name identifying the sub-agent scope this cache serves, or {@code null} for the root
     * cache. Handed to the Python runtime so it initializes and looks up the scope's Python-owned
     * resources against the child plan instead of the root plan.
     */
    @Nullable private final String scope;

    /**
     * Construct a cache that initializes resources and resolves {@code classpath:} skill sources
     * with {@code classLoader}. Production code passes the Flink user-code class loader (from
     * {@code ActionExecutionOperator.getRuntimeContext().getUserCodeClassLoader()}); tests may call
     * {@link #ResourceCache(Map)}.
     */
    public ResourceCache(
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders,
            ClassLoader classLoader) {
        this(resourceProviders, classLoader, () -> null);
    }

    /** The interpreter becomes available during operator initialization, before resource use. */
    public ResourceCache(
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders,
            ClassLoader classLoader,
            Supplier<PythonInterpreterManager> interpreterManagerSupplier) {
        this(resourceProviders, List.of(), classLoader, interpreterManagerSupplier, null);
    }

    /**
     * Construct a cache with a parent for resource inheritance. Resolution order: own cache → own
     * providers → parent. The parent's resources are cached in the parent; this cache's {@link
     * #close()} does not affect them.
     */
    public ResourceCache(
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders,
            ClassLoader classLoader,
            ResourceCache parent) {
        this(resourceProviders, List.of(), classLoader, parent, null);
    }

    /**
     * Construct a cache for a sub-agent scope. Resolution and the Python bridge fall back to {@code
     * parent}; {@code scope} is the unique scope name the Python runtime initializes and keys this
     * scope's Python-owned resources under, so they are built once in the scope rather than looked
     * up in the root plan. Python package sources reuse the operator interpreter.
     */
    public ResourceCache(
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders,
            List<HookBinding> hookBindings,
            ClassLoader classLoader,
            ResourceCache parent,
            @Nullable String scope) {
        this(
                resourceProviders,
                hookBindings,
                classLoader,
                parent,
                scope,
                parent == null ? () -> null : parent.interpreterManagerSupplier,
                null);
    }

    /**
     * Root cache that also takes the agent configuration supplying the {@code SkillOptions} limits.
     */
    public ResourceCache(
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders,
            List<HookBinding> hookBindings,
            ClassLoader classLoader,
            Supplier<PythonInterpreterManager> interpreterManagerSupplier,
            @Nullable ReadableConfiguration config) {
        this(
                resourceProviders,
                hookBindings,
                classLoader,
                null,
                null,
                interpreterManagerSupplier,
                config);
    }

    /**
     * Most general constructor. When {@code config} is {@code null} and a {@code parent} exists,
     * the parent's config is used.
     */
    public ResourceCache(
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders,
            List<HookBinding> hookBindings,
            ClassLoader classLoader,
            ResourceCache parent,
            @Nullable String scope,
            Supplier<PythonInterpreterManager> interpreterManagerSupplier,
            @Nullable ReadableConfiguration config) {
        this(
                resourceProviders,
                hookBindings,
                classLoader,
                parent,
                scope,
                interpreterManagerSupplier,
                config,
                parent == null ? ownerThreadCheck() : parent.isInitializationThread);
    }

    /** The root scope supplies the initialization check for all its children. */
    public ResourceCache(
            AgentPlan plan,
            ClassLoader classLoader,
            Supplier<PythonInterpreterManager> interpreterManagerSupplier,
            BooleanSupplier isInitializationThread) {
        this(
                plan.getResourceProviders(),
                plan.getHookBindings(),
                classLoader,
                null,
                null,
                interpreterManagerSupplier,
                plan.getConfig(),
                isInitializationThread);
    }

    private ResourceCache(
            Map<ResourceType, Map<String, ResourceProvider>> resourceProviders,
            List<HookBinding> hookBindings,
            ClassLoader classLoader,
            @Nullable ResourceCache parent,
            @Nullable String scope,
            Supplier<PythonInterpreterManager> interpreterManagerSupplier,
            @Nullable ReadableConfiguration config,
            BooleanSupplier isInitializationThread) {
        this.parent = parent;
        this.userClassLoader = classLoader;
        this.isInitializationThread = isInitializationThread;
        this.config =
                config != null
                        ? config
                        : (parent != null ? parent.config : new AgentConfiguration());
        this.scope = scope;
        this.interpreterManagerSupplier = interpreterManagerSupplier;
        // Defensive copy: the cache must not be affected by later mutations to the source map.
        Map<ResourceType, Map<String, ResourceProvider>> providers = new HashMap<>();
        for (Map.Entry<ResourceType, Map<String, ResourceProvider>> entry :
                resourceProviders.entrySet()) {
            providers.put(
                    entry.getKey(), Collections.unmodifiableMap(new HashMap<>(entry.getValue())));
        }
        this.resourceProviders = Collections.unmodifiableMap(providers);

        this.toolHookResolver = new ToolHookResolver(this, hookBindings);
        this.resourceContext =
                new ResourceContextImpl(this, classLoader, interpreterManagerSupplier, this.config);
    }

    private static BooleanSupplier ownerThreadCheck() {
        Thread owner = Thread.currentThread();
        return () -> Thread.currentThread() == owner;
    }

    /** All Java and Python resource scopes share the operator's initialization policy. */
    public boolean canInitializeResources() {
        return isInitializationThread.getAsBoolean();
    }

    /** Serializes initialization and mutation of this cache; held only by init threads. */
    ReentrantLock initLock() {
        return initLock;
    }

    private void checkCanInitialize(String operation, String name, ResourceType type) {
        checkState(
                canInitializeResources(),
                "Cannot %s resource '%s' of type %s in scope '%s' from an asynchronous thread. "
                        + "Initialize it on the action thread before submitting asynchronous work.",
                operation,
                name,
                type,
                scope == null ? "root" : scope);
    }

    /** Convenience overload that uses the current thread's context class loader. */
    public ResourceCache(Map<ResourceType, Map<String, ResourceProvider>> resourceProviders) {
        this(resourceProviders, Thread.currentThread().getContextClassLoader());
    }

    /** Bind this scope to its peer Python cache. */
    public void bindPythonResourceAdapter(PythonResourceAdapter adapter) {
        this.pythonResourceAdapter = adapter;
    }

    /**
     * Wires the executor that reaches the Python runtime, so the cache can ask that runtime to
     * materialize the resources it owns. The runtime bridge calls this while the operator opens,
     * before any resource is resolved.
     */
    public void setPythonActionExecutor(PythonActionExecutor pythonActionExecutor) {
        this.pythonActionExecutor = pythonActionExecutor;
    }

    /**
     * The bridge that reaches the Python runtime for this cache: its own when wired, else the
     * nearest ancestor's. A sub-agent scope's cache is built with the root cache as parent and is
     * never wired directly, yet one Python runtime serves the whole plan tree, so the scope
     * materializes and resolves its Python-owned resources through the inherited bridge.
     */
    @Nullable
    private PythonActionExecutor effectivePythonActionExecutor() {
        if (pythonActionExecutor != null) {
            return pythonActionExecutor;
        }
        return parent != null ? parent.effectivePythonActionExecutor() : null;
    }

    @Nullable
    public String getScope() {
        return scope;
    }

    /** Validate tool hook bindings after dynamic tools are visible, without opening tools. */
    public void validateToolHookBindings() {
        toolHookResolver.validateBindings();
    }

    public ResourceContextImpl getResourceContext() {
        return resourceContext;
    }

    /**
     * Initializes a child scope's Java and Python resource caches and discovers its local MCP
     * servers before its first action.
     */
    public void initializeResourceScope(@Nullable String planJson) throws Exception {
        JavaMCPResourceDiscovery.discoverJavaMCPResources(resourceProviders, this);
        PythonActionExecutor executor = effectivePythonActionExecutor();
        if (scope != null && executor != null) {
            checkState(
                    planJson != null,
                    "Sub-agent scope '%s' requires a serialized plan to initialize its Python"
                            + " resource cache",
                    scope);
            bindPythonResourceAdapter(
                    executor.initializeResourceScope(scope, planJson, resourceContext));
        }
        discoverPythonMCPResourcesIfPresent();
    }

    private void discoverPythonMCPResourcesIfPresent() throws Exception {
        Map<String, ResourceProvider> servers = resourceProviders.get(ResourceType.MCP_SERVER);
        if (servers == null
                || servers.values().stream().noneMatch(ResourceProvider::isPythonOwned)) {
            return;
        }
        checkState(
                pythonResourceAdapter != null,
                "Python MCP servers require an initialized Python runtime");
        PythonMCPResourceDiscovery.discoverPythonMCPResources(resourceProviders, this);
    }

    /**
     * Checks whether a resource is available without creating it, matching {@link #getResource}.
     */
    public boolean hasResource(String name, ResourceType type) {
        if (type == ResourceType.TOOL && name.startsWith(SubagentConstants.TOOL_NAME_PREFIX)) {
            return hasResource(
                    name.substring(SubagentConstants.TOOL_NAME_PREFIX.length()),
                    ResourceType.AGENT);
        }
        return hasLocalResource(name, type)
                || (parent != null
                        && canInheritResource(name, type)
                        && parent.hasResource(name, type));
    }

    @Nullable
    ResourceCache getParent() {
        return parent;
    }

    /** Includes registered providers and resources inserted directly via {@link #put}. */
    boolean hasLocalResource(String name, ResourceType type) {
        Map<String, Resource> cached = cache.get(type);
        if (cached != null && cached.containsKey(name)) {
            return true;
        }
        Map<String, ResourceProvider> providers = resourceProviders.get(type);
        return providers != null && providers.containsKey(name);
    }

    /** A local model or router hides both types with the same name in parent agents. */
    private boolean canInheritResource(String name, ResourceType type) {
        if (type == ResourceType.CHAT_MODEL || type == ResourceType.MODEL_ROUTER) {
            return !hasLocalResource(name, ResourceType.CHAT_MODEL)
                    && !hasLocalResource(name, ResourceType.MODEL_ROUTER);
        }
        return true;
    }

    /**
     * Resolves a resource by name and type, creating it from its provider if not cached.
     *
     * <p>A hit takes no lock. A miss initializes the resource only on an initialization thread and
     * otherwise fails fast with an {@link IllegalStateException}.
     *
     * @param name the resource name
     * @param type the resource type
     * @return the resource instance
     * @throws Exception if the resource cannot be found or created
     */
    public Resource getResource(String name, ResourceType type) throws Exception {
        if (type != ResourceType.TOOL) {
            return resolveResource(name, type);
        }
        return toolHookResolver.resolve(name);
    }

    Resource resolveResource(String name, ResourceType type) throws Exception {
        // The reserved callable namespace is a view of AGENT resources in the current scope.
        if (type == ResourceType.TOOL && name.startsWith(SubagentConstants.TOOL_NAME_PREFIX)) {
            String agentName = name.substring(SubagentConstants.TOOL_NAME_PREFIX.length());
            return SubagentTool.of(
                    agentName, getResource(agentName, ResourceType.AGENT), resourceContext);
        }
        Map<String, Resource> typed = cache.get(type);
        if (typed != null) {
            Resource cached = typed.get(name);
            if (cached != null) {
                return cached;
            }
        }

        Map<String, ResourceProvider> providers = resourceProviders.get(type);
        ResourceProvider provider = providers == null ? null : providers.get(name);
        if (provider == null) {
            if (parent != null && canInheritResource(name, type)) {
                return parent.getResource(name, type);
            }
            throw new IllegalArgumentException("Resource not found: " + name + " of type " + type);
        }
        checkCanInitialize("initialize", name, type);
        initLock.lock();
        try {
            Map<String, Resource> current = cache.get(type);
            Resource cached = current == null ? null : current.get(name);
            if (cached != null) {
                return cached;
            }
            Resource resource;
            try (TemporaryClassLoaderContext ignored =
                    TemporaryClassLoaderContext.of(userClassLoader)) {
                resource = initializeResource(provider);
            }
            if (resource instanceof SubagentSetup) {
                SubagentSetup setup = (SubagentSetup) resource;
                subagentExecutors.put(setup, SubagentExecutor.create(setup, name));
            }
            // Published only after open() and executor registration, so lock-free hits never
            // observe a half-initialized resource.
            cache.computeIfAbsent(type, k -> new ConcurrentHashMap<>()).put(name, resource);
            return resource;
        } finally {
            initLock.unlock();
        }
    }

    private Resource initializeResource(ResourceProvider provider) throws Exception {
        PythonResourceAdapter adapter = pythonResourceAdapter;
        Resource resource = provider.provide(resourceContext, adapter);
        try {
            initializeHook(resource);
            if (adapter != null && resource instanceof FunctionTool) {
                ((FunctionTool) resource).setPythonResourceAdapter(adapter);
            }
            resource.open();
            return resource;
        } catch (Throwable initializationFailure) {
            try {
                resource.close();
            } catch (Throwable closeFailure) {
                initializationFailure.addSuppressed(closeFailure);
            }
            throw initializationFailure;
        }
    }

    /** Resolves execution state for a setup materialized in this scope or an ancestor. */
    public SubagentExecutor getSubagentExecutor(SubagentSetup setup) {
        SubagentExecutor executor = subagentExecutors.get(setup);
        if (executor != null) {
            return executor;
        }
        if (parent != null) {
            return parent.getSubagentExecutor(setup);
        }
        throw new IllegalArgumentException(
                "Sub-agent setup must be registered in the current resource scope");
    }

    /**
     * Puts a resource directly into the cache. Must run on an initialization thread, and is
     * serialized with initialization in this cache.
     *
     * @param name the resource name
     * @param type the resource type
     * @param resource the resource instance
     * @throws IllegalStateException if called from a thread that cannot initialize resources
     */
    public void put(String name, ResourceType type, Resource resource) {
        checkCanInitialize("register", name, type);
        initLock.lock();
        try {
            initializeHook(resource);
            cache.computeIfAbsent(type, k -> new ConcurrentHashMap<>()).put(name, resource);
            if (type == ResourceType.TOOL) {
                toolHookResolver.invalidate(name);
            }
        } finally {
            initLock.unlock();
        }
    }

    @Nullable
    String localMcpServerForTool(String name) {
        Resource tool = cache.getOrDefault(ResourceType.TOOL, Map.of()).get(name);
        return tool instanceof MCPServerNameProvider
                ? ((MCPServerNameProvider) tool).getMcpServerName()
                : null;
    }

    @Nullable
    String mcpServerForTool(String name) {
        if (parent != null && !hasLocalResource(name, ResourceType.TOOL)) {
            String serverName = parent.mcpServerForTool(name);
            // A local server with the same name did not discover this inherited tool.
            return serverName != null && hasLocalResource(serverName, ResourceType.MCP_SERVER)
                    ? null
                    : serverName;
        }
        return localMcpServerForTool(name);
    }

    private void initializeHook(Resource resource) {
        if (resource instanceof Hook) {
            ((Hook) resource).setPythonResourceAdapter(pythonResourceAdapter);
        }
    }

    /** Snapshot of the resources of the given type already materialized in this cache. */
    public List<Resource> materializedResources(ResourceType type) {
        Map<String, Resource> typed = cache.get(type);
        if (typed == null) {
            return new ArrayList<>();
        }
        return new ArrayList<>(typed.values());
    }

    /**
     * Eagerly materializes every resource of the given type, wherever it lives. Java-owned
     * resources are resolved through their provider exactly like a first {@link #getResource}
     * access, while Python-owned resources are materialized in the Python runtime and represented
     * by a handle. Every instance is returned and cached, so a later lookup by name resolves to the
     * same instance. Providers are resolved in no particular order, and resource construction must
     * not depend on it.
     *
     * @param type the resource type to materialize.
     * @return the materialized resources, empty when the type has none.
     * @throws IllegalStateException if the type has Python-owned resources while the Python runtime
     *     is unavailable, which leaves them unreachable for the whole job, or if called from a
     *     thread that cannot initialize resources.
     */
    public List<Resource> eagerMaterialize(ResourceType type) throws Exception {
        checkState(
                canInitializeResources(),
                "Cannot materialize resources of type %s in scope '%s' from an asynchronous"
                        + " thread.",
                type,
                scope == null ? "root" : scope);
        initLock.lock();
        try {
            return eagerMaterializeLocked(type);
        } finally {
            initLock.unlock();
        }
    }

    private List<Resource> eagerMaterializeLocked(ResourceType type) throws Exception {
        Map<String, ResourceProvider> providers = resourceProviders.get(type);
        List<Resource> materialized = new ArrayList<>();
        if (providers == null) {
            return materialized;
        }
        boolean hasPythonOwned = false;
        for (Map.Entry<String, ResourceProvider> entry : providers.entrySet()) {
            ResourceProvider provider = entry.getValue();
            if (ResourceProvider.isPythonOwned(provider)) {
                hasPythonOwned = true;
                continue;
            }
            materialized.add(getResource(entry.getKey(), type));
        }
        if (!hasPythonOwned) {
            return materialized;
        }
        PythonActionExecutor executor = effectivePythonActionExecutor();
        checkState(
                executor != null,
                "Resources of type %s are declared in Python but no Python runtime was"
                        + " initialized for this plan, so they cannot be materialized.",
                type);
        // The Python runtime owns these resources: it built and opened them, so the handles are
        // cached as they are instead of being opened again here.
        Map<String, Resource> handles = executor.eagerMaterialize(type, scope);
        for (Map.Entry<String, Resource> handle : handles.entrySet()) {
            put(handle.getKey(), type, handle.getValue());
            materialized.add(handle.getValue());
        }
        return materialized;
    }

    @Override
    public void close() throws Exception {
        // Close every cached resource, then the resource context, even when an earlier close
        // fails. The first failure is rethrown with the later ones suppressed.
        //
        // The ladders catch Throwable, not Exception: ActionExecutionOperator.close() closes this
        // cache before the Python interpreter because cached resources may hold Python references,
        // so a non-Exception Throwable escaping here would leave the remaining resources open
        // while the interpreter behind them is torn down anyway. ExceptionUtils.rethrowException
        // passes Error and Exception through unchanged, so the caller still sees the original.
        Throwable firstFailure = null;
        for (Map<String, Resource> resources : cache.values()) {
            for (Resource resource : resources.values()) {
                try {
                    resource.close();
                } catch (Throwable t) {
                    firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
                }
            }
        }
        toolHookResolver.clear();
        cache.clear();
        if (pythonResourceAdapter != null) {
            try {
                pythonResourceAdapter.close();
            } catch (Throwable t) {
                firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
            }
            pythonResourceAdapter = null;
        }
        subagentExecutors.clear();
        try {
            resourceContext.close();
        } catch (Throwable t) {
            firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
        }
        if (firstFailure != null) {
            ExceptionUtils.rethrowException(firstFailure);
        }
    }
}
