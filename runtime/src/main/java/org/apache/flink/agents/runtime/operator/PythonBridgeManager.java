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
package org.apache.flink.agents.runtime.operator;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.memory.LongTermMemoryOptions;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.skills.Skills;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.resourceprovider.JavaSerializableResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agents.plan.subagent.InternalSubagentPlans;
import org.apache.flink.agents.plan.tools.FunctionTool;
import org.apache.flink.agents.runtime.PythonMCPResourceDiscovery;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.env.EmbeddedPythonEnvironment;
import org.apache.flink.agents.runtime.env.PythonEnvironmentManager;
import org.apache.flink.agents.runtime.memory.Mem0LongTermMemory;
import org.apache.flink.agents.runtime.memory.MemoryEventSettings;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.python.context.PythonRunnerContextImpl;
import org.apache.flink.agents.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agents.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.agents.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agents.runtime.python.utils.PythonResourceAdapterImpl;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.common.JobID;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.apache.flink.python.env.PythonDependencyInfo;
import org.apache.flink.util.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pemja.core.PythonInterpreter;
import pemja.core.object.PyObject;

import javax.annotation.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agents.plan.actions.Utils.requiredVersions;
import static org.apache.flink.agents.plan.actions.Utils.supportAsync;

/**
 * Owns the embedded Python runtime used by {@link ActionExecutionOperator} when an agent plan
 * contains Python actions, Python-defined resources, or Python package skill sources.
 *
 * <p>Owned state:
 *
 * <ul>
 *   <li>The {@link PythonEnvironmentManager} that prepares dependencies and the Pemja runtime.
 *   <li>The thread-confined Python interpreters obtained from that environment.
 *   <li>The {@link PythonActionExecutor} (when the plan contains Python actions, Python-owned
 *       resources, or Mem0).
 *   <li>The {@link PythonRunnerContextImpl} consumed by Python actions.
 *   <li>The Java/Python resource adapters that bridge resource lookups across languages.
 *   <li>The Java wrapper around Python Mem0 long-term memory (when configured).
 * </ul>
 *
 * <p>Lifecycle: instantiated by the operator's {@code open()} (lazy — not in the operator
 * constructor), then immediately initialized via {@link #open} in the same call. {@link #open} is a
 * no-op when the agent plan contains no Python actions, Python resources, Python package skill
 * sources, or Mem0 configuration — in that case all accessors return {@code null} and {@link
 * #isInitialized()} returns {@code false}. {@link #close()} closes the owned resources in the
 * reverse order of creation: {@code longTermMemory} → {@code pythonActionExecutor} → {@code
 * pythonResourceAdapter} → {@code pythonInterpreterManager} → {@code pythonEnvironmentManager}.
 *
 * <p>Design constraint: package-private; no manager-to-manager held references. Other managers
 * receive what they need (e.g. the Python runner context, the action executor) via method
 * parameters.
 */
class PythonBridgeManager implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PythonBridgeManager.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PythonEnvironmentManager pythonEnvironmentManager;
    private PythonInterpreter initializingPythonInterpreter;
    private PythonInterpreterManager pythonInterpreterManager;
    private PythonActionExecutor pythonActionExecutor;
    private PythonRunnerContextImpl pythonRunnerContext;
    private PythonResourceAdapterImpl pythonResourceAdapter;
    private JavaResourceAdapter javaResourceAdapter;
    private Mem0LongTermMemory longTermMemory;
    private boolean initialized;

    PythonBridgeManager() {
        this.initialized = false;
    }

    /**
     * Initializes the Python runtime if the agent plan needs it.
     *
     * <p>Scans the agent plan for any {@link PythonFunction} action or resource requiring Python.
     * If none of those or Python package skill sources are present and Mem0 is not configured, this
     * method is a no-op and {@link #isInitialized()} stays {@code false}. Otherwise it builds the
     * {@link PythonEnvironmentManager}, opens an owner {@link PythonInterpreter}, refreshes the
     * shared import state for the current dependency generation, and creates a {@link
     * PythonInterpreterManager} that binds interpreters to managed Java workers and routes other
     * callers through bounded callback workers. It then constructs the shared {@link
     * PythonRunnerContextImpl}, wires the Java/Python resource adapters, and conditionally
     * initializes the Python resource adapter (when Python-owned resources or Mem0 are present) and
     * the Python action executor (when Python actions, Python-owned resources, or Mem0 are present,
     * since the executor is also the bridge that materializes Python-owned resources). The
     * generation guard runs immediately after owner-interpreter construction and before any user
     * module import.
     *
     * @param agentPlan the agent plan describing actions and resources.
     * @param resourceCache the resource cache visible to both languages.
     * @param executionConfig used to derive Python dependency information.
     * @param distributedCache used to resolve distributed Python files.
     * @param tmpDirs Flink-managed temp directories made available to Python.
     * @param jobId the Flink job id.
     * @param metricGroup the agent metric group, exposed to Python via the runner context.
     * @param mailboxThreadChecker hook used by the runner context to assert mailbox-thread access.
     * @param jobIdentifier the job identifier used to scope Python state.
     * @param userCodeClassLoader the operator's user-code class loader, propagated to {@link
     *     JavaResourceAdapter} so reflective Java tool resolution sees user jars added via {@code
     *     env.add_jars(...)}.
     * @param eventSerializer the job-configured serializer for delayed Events.
     * @param usesBatchStateBackend whether the operator uses Flink's batch state backend, which
     *     makes the runner context reject timer registration.
     */
    void open(
            AgentPlan agentPlan,
            ResourceCache resourceCache,
            ExecutionConfig executionConfig,
            org.apache.flink.api.common.cache.DistributedCache distributedCache,
            String[] tmpDirs,
            JobID jobId,
            FlinkAgentsMetricGroupImpl metricGroup,
            Runnable mailboxThreadChecker,
            String jobIdentifier,
            ClassLoader userCodeClassLoader,
            TypeSerializer<Event> eventSerializer,
            boolean usesBatchStateBackend)
            throws Exception {
        // One Python runtime serves the whole plan tree: an internal sub-agent's child scope runs
        // its Python actions and materializes its Python-owned resources through the root's
        // executor (ResourceCache.effectivePythonActionExecutor falls back to the parent), and this
        // runs before sub-agent setups are registered, so it can only inspect plans statically.
        // Scanning the root alone would leave a Java root with a Python-bearing child uninitialized
        // and the child's eagerMaterialize would then fail its "no Python runtime was initialized"
        // guard. Mem0 stays a root-only check: long-term memory is wired against the root plan
        // (wireLongTermMemory), not a child scope.
        boolean containPythonAction = treeContainsPythonAction(agentPlan);
        boolean hasResourceRequiringPython = treeHasResourceRequiringPython(agentPlan);

        boolean mem0Configured = isMem0Configured(agentPlan);
        boolean packageSkills = hasPackageSkills(agentPlan);

        if (containPythonAction || hasResourceRequiringPython || mem0Configured || packageSkills) {
            LOG.debug("Begin initialize PythonEnvironmentManager.");
            PythonDependencyInfo dependencyInfo =
                    PythonDependencyInfo.create(
                            executionConfig.toConfiguration(), distributedCache);
            pythonEnvironmentManager =
                    new PythonEnvironmentManager(
                            dependencyInfo, tmpDirs, new HashMap<>(System.getenv()), jobId);
            pythonEnvironmentManager.open();
            EmbeddedPythonEnvironment env = pythonEnvironmentManager.createEnvironment();
            PythonInterpreter ownerInterpreter = env.getInterpreter();
            initializingPythonInterpreter = ownerInterpreter;
            String dependencyGeneration = pythonEnvironmentManager.getBaseDirectory();
            String pythonPath = env.getEnv().get("PYTHONPATH");
            boolean dependencyGenerationChanged =
                    PythonDependencyGenerationManager.ensurePythonDependencyGeneration(
                            ownerInterpreter,
                            jobId,
                            dependencyGeneration,
                            pythonPath == null ? "" : pythonPath);
            if (dependencyGenerationChanged) {
                LOG.info(
                        "Activated Python dependency generation {} for job {}.",
                        dependencyGeneration,
                        jobId);
            }
            // Transfer ownership only after dependency generation is active. If generation setup
            // fails, close() can still release initializingPythonInterpreter; if manager
            // construction fails, its constructor releases the owner itself.
            initializingPythonInterpreter = null;
            pythonInterpreterManager =
                    new PythonInterpreterManager(
                            ownerInterpreter,
                            env::getInterpreter,
                            agentPlan.getConfig().get(AgentExecutionOptions.NUM_ASYNC_THREADS),
                            mailboxThreadChecker);
            pythonRunnerContext =
                    new PythonRunnerContextImpl(
                            metricGroup,
                            mailboxThreadChecker,
                            agentPlan,
                            resourceCache,
                            jobIdentifier,
                            eventSerializer,
                            usesBatchStateBackend);

            javaResourceAdapter =
                    new JavaResourceAdapter(
                            resourceCache.getResourceContext(), userCodeClassLoader);
            if (hasResourceRequiringPython || mem0Configured) {
                initPythonResourceAdapter(agentPlan, resourceCache);
            }
            if (containPythonAction || hasResourceRequiringPython || mem0Configured) {
                initPythonActionExecutor(agentPlan, jobIdentifier);
                resourceCache.setPythonActionExecutor(pythonActionExecutor);
            }
            if (mem0Configured) {
                wireLongTermMemory(agentPlan, mailboxThreadChecker);
            }
            initialized = true;
        }
    }

    /** Inspect serialized configuration only; do not initialize user resources during bootstrap. */
    static boolean hasPackageSkills(AgentPlan agentPlan) throws IOException {
        ResourceProvider provider =
                agentPlan
                        .getResourceProviders()
                        .getOrDefault(ResourceType.SKILLS, java.util.Collections.emptyMap())
                        .get(Skills.SKILLS_CONFIG);
        if (!(provider instanceof JavaSerializableResourceProvider)) {
            // Python-owned providers already trigger initialization through isPythonOwned().
            return false;
        }
        Skills skills =
                new ObjectMapper()
                        .readValue(
                                ((JavaSerializableResourceProvider) provider)
                                        .getSerializedResource(),
                                Skills.class);
        return skills.getSources().stream()
                .anyMatch(source -> "package".equalsIgnoreCase(source.getScheme()));
    }

    /** Whether any plan in {@code plan}'s tree declares a {@link PythonFunction} action. */
    static boolean treeContainsPythonAction(AgentPlan plan) {
        return planTree(plan).stream()
                .flatMap(p -> p.getActions().values().stream())
                .anyMatch(action -> action.getExec() instanceof PythonFunction);
    }

    /** Whether a resource in the plan tree needs the Python bridge. */
    static boolean treeHasResourceRequiringPython(AgentPlan plan) {
        return planTree(plan).stream()
                .flatMap(p -> p.getResourceProviders().values().stream())
                .flatMap(resourceProviderMap -> resourceProviderMap.values().stream())
                .anyMatch(PythonBridgeManager::resourceRequiresPython);
    }

    static boolean resourceRequiresPython(ResourceProvider provider) {
        if (ResourceProvider.isPythonOwned(provider)) {
            return true;
        }
        if (!(provider instanceof JavaSerializableResourceProvider)) {
            return false;
        }
        JavaSerializableResourceProvider serialized = (JavaSerializableResourceProvider) provider;
        if (provider.getType() != ResourceType.HOOK
                && !FunctionTool.class.getName().equals(serialized.getClazz())) {
            return false;
        }
        // Java plans may reference a Python callable without a Python-owned resource.
        // Inspect its language tag without loading user code during operator bootstrap.
        try {
            return PythonFunction.class
                    .getSimpleName()
                    .equals(
                            MAPPER.readTree(serialized.getSerializedResource())
                                    .path("function")
                                    .path("func_type")
                                    .asText());
        } catch (IOException ex) {
            throw new IllegalArgumentException(
                    "Invalid function resource: " + provider.getName(), ex);
        }
    }

    /**
     * Every plan in the tree rooted at {@code plan}: the plan itself plus each internal sub-agent's
     * child plan, recursively. Internal sub-agents are the only nested plans reachable from a
     * parent's {@link ResourceType#AGENT} providers, through {@link
     * InternalSubagentPlans#plan(ResourceProvider)}. Compilation rejects cycles. Each descriptor
     * stores its own child-plan data, including when declarations share an Agent.
     */
    static List<AgentPlan> planTree(AgentPlan plan) {
        List<AgentPlan> plans = new ArrayList<>();
        collectPlanTree(plan, plans);
        return plans;
    }

    private static void collectPlanTree(AgentPlan plan, List<AgentPlan> acc) {
        acc.add(plan);
        Map<String, ResourceProvider> agents =
                plan.getResourceProviders()
                        .getOrDefault(ResourceType.AGENT, Collections.emptyMap());
        for (ResourceProvider provider : agents.values()) {
            InternalSubagentPlans.plan(provider).ifPresent(child -> collectPlanTree(child, acc));
        }
    }

    /**
     * Whether the agent's configuration enables Mem0 as the long-term memory backend.
     *
     * <p>Mirrors the Python {@code _init_long_term_memory}: Mem0 is considered configured only when
     * all three resource references are present (chat model setup, embedding model setup, vector
     * store). Otherwise the Python side returns no LTM and the embedded Python interpreter cost
     * should be avoided. When configured alongside Java actions, the runtime requires a Flink
     * version that ships the async-friendly pemja fix.
     *
     * @param agentPlan the agent plan whose configuration is inspected.
     * @return {@code true} when Mem0 is fully configured.
     */
    private boolean isMem0Configured(AgentPlan agentPlan) {
        var config = agentPlan.getConfig();
        boolean configured =
                config.get(LongTermMemoryOptions.Mem0.CHAT_MODEL_SETUP) != null
                        && config.get(LongTermMemoryOptions.Mem0.EMBEDDING_MODEL_SETUP) != null
                        && config.get(LongTermMemoryOptions.Mem0.VECTOR_STORE) != null;

        boolean containJavaAction =
                agentPlan.getActions().values().stream()
                        .anyMatch(action -> action.getExec() instanceof JavaFunction);

        // Mem0 will call chat model and embedding model in its own thread executor, this behavior
        // is same as the async execution for cross-language resources, and also requires the fix
        // in pemja.
        if (configured && containJavaAction && !supportAsync()) {
            throw new RuntimeException(
                    String.format(
                            "Using Mem0 based Long-Term Memory in java requires flink version higher "
                                    + "than %s. You can upgrade flink or use python api.",
                            requiredVersions));
        }
        return configured;
    }

    /**
     * Pull the {@code long_term_memory} attribute off the Python {@code FlinkRunnerContext} (which
     * {@code create_flink_runner_context} already initialised via {@code _init_long_term_memory})
     * and wrap it as a Java {@link Mem0LongTermMemory}.
     */
    private void wireLongTermMemory(AgentPlan agentPlan, Runnable mailboxThreadChecker) {
        PyObject pyCtx = pythonActionExecutor.getPythonRunnerContext();
        Object pyLtm =
                pythonInterpreterManager.invoke("python_java_utils.get_long_term_memory", pyCtx);
        if (pyLtm == null) {
            throw new IllegalStateException(
                    String.format(
                            "Mem0 long-term memory is configured on the Java side but the Python "
                                    + "runner context returned no long-term memory. Verify that %s, "
                                    + "%s, and %s all reference resources that exist and that the "
                                    + "Python-side _init_long_term_memory succeeded.",
                            LongTermMemoryOptions.Mem0.CHAT_MODEL_SETUP.getKey(),
                            LongTermMemoryOptions.Mem0.EMBEDDING_MODEL_SETUP.getKey(),
                            LongTermMemoryOptions.Mem0.VECTOR_STORE.getKey()));
        }
        longTermMemory =
                new Mem0LongTermMemory(
                        pythonResourceAdapter, (PyObject) pyLtm, mailboxThreadChecker);
        MemoryEventSettings settings = MemoryEventSettings.from(agentPlan.getConfigData());
        longTermMemory.configureObservation(
                settings.generate(MemoryEventSettings.MemoryOp.LONG_TERM_UPDATE),
                settings.generate(MemoryEventSettings.MemoryOp.LONG_TERM_GET),
                settings.generate(MemoryEventSettings.MemoryOp.LONG_TERM_SEARCH));
        // The Python runner context drains LTM observation records at action finish.
        pythonRunnerContext.setLongTermMemory(longTermMemory);
    }

    private void initPythonActionExecutor(AgentPlan agentPlan, String jobIdentifier)
            throws Exception {
        pythonActionExecutor =
                new PythonActionExecutor(
                        pythonInterpreterManager,
                        agentPlan,
                        javaResourceAdapter,
                        pythonRunnerContext,
                        jobIdentifier);
        pythonActionExecutor.open();
    }

    private void initPythonResourceAdapter(AgentPlan agentPlan, ResourceCache resourceCache)
            throws Exception {
        pythonResourceAdapter =
                new PythonResourceAdapterImpl(
                        resourceCache.getResourceContext(),
                        pythonInterpreterManager,
                        javaResourceAdapter);
        pythonResourceAdapter.open();
        PythonMCPResourceDiscovery.discoverPythonMCPResources(
                agentPlan.getResourceProviders(), pythonResourceAdapter, resourceCache);
    }

    /** The operator's interpreter manager, or null before initialization or for Java-only plans. */
    @Nullable
    PythonInterpreterManager getPythonInterpreterManager() {
        return pythonInterpreterManager;
    }

    /**
     * @return the Python action executor, or {@code null} if the agent plan contains neither Python
     *     actions nor Python-owned resources (or {@link #open} has not yet been called).
     */
    @Nullable
    PythonActionExecutor getPythonActionExecutor() {
        return pythonActionExecutor;
    }

    /**
     * @return the Python runner context, or {@code null} if no Python runtime was initialized
     *     because the agent plan has neither Python actions nor Python resources.
     */
    @Nullable
    PythonRunnerContextImpl getPythonRunnerContext() {
        return pythonRunnerContext;
    }

    /**
     * @return the wired Mem0-backed long-term memory, or {@code null} when Mem0 is not configured.
     */
    @Nullable
    Mem0LongTermMemory getLongTermMemory() {
        return longTermMemory;
    }

    boolean isInitialized() {
        return initialized;
    }

    /** Releases a Python interpreter bound to the current managed Java async worker. */
    void releaseCurrentThreadInterpreter() {
        if (pythonInterpreterManager != null) {
            pythonInterpreterManager.releaseCurrentThreadInterpreter();
        }
    }

    @Override
    public void close() throws Exception {
        // Close every component even when an earlier one fails, so a failing action executor
        // cannot leak the interpreter or the environment manager. The first failure is
        // rethrown with the later ones suppressed.
        //
        // The ladder catches Throwable, not Exception, and IOUtils.closeAll is deliberately not
        // used: both stop at the first non-Exception Throwable without closing what follows, and
        // what follows here is the native Python state.
        Throwable firstFailure = null;
        for (AutoCloseable closeable :
                new AutoCloseable[] {
                    longTermMemory,
                    pythonActionExecutor,
                    pythonResourceAdapter,
                    pythonInterpreterManager,
                    initializingPythonInterpreter,
                    pythonEnvironmentManager
                }) {
            if (closeable == null) {
                continue;
            }
            try {
                closeable.close();
            } catch (Throwable t) {
                firstFailure = ExceptionUtils.firstOrSuppressed(t, firstFailure);
            }
        }
        if (firstFailure != null) {
            ExceptionUtils.rethrowException(firstFailure);
        }
    }
}
