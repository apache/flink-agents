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

import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.ChatModelSetup;
import org.apache.flink.agenticstreams.api.annotation.Tool;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.model.TestingChatSetup;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.SerializableResource;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.subagent.BaseDeferredSubagentSetup;
import org.apache.flink.agenticstreams.api.subagent.SubagentCall;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.api.vectorstores.Document;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQuery;
import org.apache.flink.agenticstreams.api.vectorstores.VectorStoreQueryResult;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.plan.resource.python.PythonChatModelSetup;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceWrapper;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaSerializableResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agenticstreams.plan.tools.HookedTool;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.agenticstreams.runtime.resource.ResourceContextImpl;
import org.apache.flink.agenticstreams.runtime.skill.AgentSkill;
import org.apache.flink.agenticstreams.runtime.skill.SkillManager;
import org.apache.flink.agenticstreams.runtime.skill.SkillRepository;
import org.apache.flink.agenticstreams.runtime.skill.repository.FileSystemSkillRepository;
import org.apache.flink.agenticstreams.runtime.subagent.InternalSubagentSetup;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.apache.flink.util.TemporaryClassLoaderContext;
import org.apache.flink.util.function.FunctionWithException;
import org.apache.flink.util.function.ThrowingConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;
import pemja.core.object.PyObject;

import javax.annotation.Nullable;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Tests for {@link ResourceCache}. */
public class ResourceCacheTest {

    @ParameterizedTest
    @CsvSource({"true, root", "false, child#1"})
    void workerCanReuseButNotInitializeResources(boolean inherited, String ownerScope)
            throws Exception {
        ResourceProvider provider = mock(ResourceProvider.class);
        Resource tool = new TestTool("search");
        when(provider.provide(any(), any())).thenReturn(tool);
        Map<ResourceType, Map<String, ResourceProvider>> providers =
                Map.of(ResourceType.TOOL, Map.of("search", provider));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ResourceCache root = new ResourceCache(inherited ? providers : Map.of());
                ResourceCache child =
                        new ResourceCache(
                                inherited ? Map.of() : providers,
                                List.of(),
                                getClass().getClassLoader(),
                                root,
                                "child#1")) {
            ResourceContext context = child.getResourceContext();
            assertThatThrownBy(
                            () ->
                                    worker.submit(
                                                    () ->
                                                            context.getResource(
                                                                    "search", ResourceType.TOOL))
                                            .get(5, TimeUnit.SECONDS))
                    .cause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(
                            "resource 'search' of type TOOL in scope '%s'", ownerScope)
                    .hasMessageContaining("action thread");
            verify(provider, never()).provide(any(), any());
            assertThat(context.getResource("search", ResourceType.TOOL)).isSameAs(tool);
            assertThat(
                            worker.submit(() -> context.getResource("search", ResourceType.TOOL))
                                    .get(5, TimeUnit.SECONDS))
                    .isSameAs(tool);
            verify(provider).provide(any(), any());
        } finally {
            worker.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void workerLookupFailureDoesNotDisableSkills(boolean inherited) throws Exception {
        Path dir = Path.of("src/test/resources/skills").toAbsolutePath();
        ResourceProvider provider =
                JavaSerializableResourceProvider.createResourceProvider(
                        Skills.SKILLS_CONFIG,
                        ResourceType.SKILLS,
                        Skills.fromLocalDir(dir.toString()));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ResourceCache root =
                        new ResourceCache(
                                Map.of(
                                        ResourceType.SKILLS,
                                        Map.of(Skills.SKILLS_CONFIG, provider)));
                ResourceCache child =
                        new ResourceCache(Map.of(), getClass().getClassLoader(), root)) {
            ResourceContext context = (inherited ? child : root).getResourceContext();
            List<String> names = List.of("github");
            assertThatThrownBy(
                            () ->
                                    worker.submit(() -> context.getSkillDirs(names))
                                            .get(5, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("action thread");

            assertThat(context.getSkillDirs(names))
                    .containsExactly(dir.resolve("github").toString());
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void unconfiguredSkillsReturnEmptyResults() throws Exception {
        try (ResourceCache cache = new ResourceCache(Map.of())) {
            ResourceContext context = cache.getResourceContext();
            assertThat(context.getSkillDirs(List.of())).isEmpty();
            assertThat(context.generateAvailableSkillsPrompt(List.of())).isEmpty();
        }
    }

    /** Test tool resource class. */
    public static class TestTool extends SerializableResource {
        private final String name;

        public TestTool(@JsonProperty("name") String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.TOOL;
        }
    }

    /** Test chat model instantiated from a descriptor. */
    public static class TestChatModel extends TestingChatSetup {
        private ClassLoader openClassLoader;

        public TestChatModel(ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
        }

        @Override
        public void open() {
            openClassLoader = Thread.currentThread().getContextClassLoader();
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }
    }

    public static class TestPythonResource extends Resource implements PythonResourceWrapper {

        public TestPythonResource(
                PythonResourceAdapter adapter,
                PyObject chatModel,
                ResourceDescriptor descriptor,
                ResourceContext resourceContext) {
            super(descriptor, resourceContext);
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.CHAT_MODEL;
        }

        @Override
        public Object getPythonResource() {
            return null;
        }
    }

    /** Test agent class with resource annotations. */
    public static class TestAgentWithResources extends Agent {

        @Tool private TestTool myTool = new TestTool("myTool");

        @ChatModelSetup
        public static ResourceDescriptor chatModel() {
            return ResourceDescriptor.Builder.newBuilder(TestChatModel.class.getName())
                    .addInitialArgument("connection", "test")
                    .addInitialArgument("model", "test-model")
                    .build();
        }

        @Tool private TestTool anotherTool = new TestTool("anotherTool");

        @ChatModelSetup
        public static ResourceDescriptor pythonChatModel() {
            return PythonResourceDescriptor.Builder.newBuilder("test.module.TestClazz")
                    .addInitialArgument("connection", "test")
                    .build();
        }

        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        public void handleInputEvent(Event event, RunnerContext context) {
            InputEvent inputEvent = InputEvent.fromEvent(event);
        }
    }

    public static class TestPythonResourceAdapter implements PythonResourceAdapter {

        @Override
        public PyObject getResource(String resourceName, String resourceType) {
            return null;
        }

        @Override
        public List<PyObject> getMcpResources(String serverName, ResourceType type) {
            return List.of();
        }

        @Override
        public void close() {}

        @Override
        public Object toPythonChatMessage(ChatMessage message) {
            return null;
        }

        @Override
        public org.apache.flink.agenticstreams.api.chat.messages.ChatResult fromPythonChatResult(
                Object response) {
            return null;
        }

        @Override
        public ChatMessage fromPythonChatMessage(Object pythonChatMessage) {
            return null;
        }

        @Override
        public Object toPythonDocuments(List<Document> documents) {
            return null;
        }

        @Override
        public List<Document> fromPythonDocuments(List<PyObject> pythonDocuments) {
            return List.of();
        }

        @Override
        public Object toPythonVectorStoreQuery(VectorStoreQuery query) {
            return null;
        }

        @Override
        public VectorStoreQueryResult fromPythonVectorStoreQueryResult(
                PyObject pythonVectorStoreQueryResult) {
            return null;
        }

        @Override
        public Object callMethod(Object obj, String methodName, Map<String, Object> kwargs) {
            return null;
        }

        @Override
        public Object invoke(String name, Object... args) {
            return null;
        }

        @Override
        public Map<String, String> getPythonToolMetadata(String module, String qualName) {
            return Map.of("name", qualName, "description", "", "inputSchema", "{}");
        }

        @Override
        public Map<String, String> getPythonToolMetadata(
                String module, String qualName, List<String> injectedArgs) {
            return getPythonToolMetadata(module, qualName);
        }

        @Override
        public Object invokePythonTool(
                String module,
                String qualName,
                Map<String, Object> kwargs,
                List<String> injectedArgs) {
            return null;
        }
    }

    /** Stands in for a handle to a resource that the Python runtime owns. */
    public static class TestPythonHandle extends Resource {
        @Override
        public ResourceType getResourceType() {
            return ResourceType.CHAT_MODEL;
        }
    }

    @Test
    public void testEagerMaterializeResolvesEveryJavaOwnedResourceOfTheType() throws Exception {
        TestAgentWithResources agent = new TestAgentWithResources();
        AgentPlan agentPlan = new AgentPlan(agent);
        ResourceCache cache = new ResourceCache(agentPlan.getResourceProviders());

        List<Resource> materialized = cache.eagerMaterialize(ResourceType.TOOL);

        assertThat(materialized)
                .containsExactlyInAnyOrder(
                        cache.getResource("myTool", ResourceType.TOOL),
                        cache.getResource("anotherTool", ResourceType.TOOL));
    }

    @Test
    public void testEagerMaterializeAsksThePythonRuntimeForTheResourcesItOwns() throws Exception {
        TestAgentWithResources agent = new TestAgentWithResources();
        AgentPlan agentPlan = new AgentPlan(agent);
        ResourceCache cache = new ResourceCache(agentPlan.getResourceProviders());
        TestPythonHandle handle = new TestPythonHandle();
        // No Python resource adapter is wired, so resolving the Python provider here would fail:
        // the type materializes only because the Python runtime is asked for its own resources.
        PythonActionExecutor pythonActionExecutor = mock(PythonActionExecutor.class);
        when(pythonActionExecutor.eagerMaterialize(ResourceType.CHAT_MODEL, null))
                .thenReturn(Collections.singletonMap("pythonChatModel", handle));
        cache.setPythonActionExecutor(pythonActionExecutor);

        List<Resource> materialized = cache.eagerMaterialize(ResourceType.CHAT_MODEL);

        assertThat(materialized).hasSize(2).contains(handle);
        assertThat(cache.getResource("pythonChatModel", ResourceType.CHAT_MODEL)).isSameAs(handle);
    }

    @Test
    public void testEagerMaterializeFailsWhenNoPythonRuntimeWasInitialized() throws Exception {
        TestAgentWithResources agent = new TestAgentWithResources();
        AgentPlan agentPlan = new AgentPlan(agent);
        ResourceCache cache = new ResourceCache(agentPlan.getResourceProviders());

        assertThatThrownBy(() -> cache.eagerMaterialize(ResourceType.CHAT_MODEL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("declared in Python but no Python runtime was initialized");
    }

    /**
     * An internal child that registers a Python-owned external sub-agent must materialize it even
     * though the operator never wires the child cache with the Python bridge: the cache inherits
     * the root's executor, initializes its Python resource scope once under a unique scope key, and
     * asks Python for that scope's resources rather than the root plan's.
     */
    @Test
    public void testInternalChildCacheMaterializesPythonOwnedResourcesThroughTheRootBridge()
            throws Exception {
        PythonResourceProvider pythonAgent =
                new PythonResourceProvider(
                        "external",
                        ResourceType.AGENT,
                        new PythonResourceDescriptor("test.module", "ExternalSubagent", Map.of()));
        Map<ResourceType, Map<String, ResourceProvider>> childProviders = new HashMap<>();
        childProviders.put(ResourceType.AGENT, new HashMap<>(Map.of("external", pythonAgent)));
        InternalSubagentSetup setup =
                new InternalSubagentSetup(
                        org.apache.flink.agenticstreams.api.resource.ResourceDescriptor.Builder
                                .newBuilder(
                                        org.apache.flink.agenticstreams.api.subagent
                                                .InternalSubagentResourceDescriptorBuilder
                                                .SETUP_CLASS)
                                .addInitialArgument("scope", "child")
                                .addInitialArgument(
                                        "plan",
                                        new com.fasterxml.jackson.databind.ObjectMapper()
                                                .convertValue(
                                                        new AgentPlan(Map.of(), childProviders),
                                                        Map.class))
                                .build(),
                        null);

        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        ResourceCache rootCache = new ResourceCache(new HashMap<>(), classLoader);
        PythonActionExecutor executor = mock(PythonActionExecutor.class);
        TestPythonHandle handle = new TestPythonHandle();
        rootCache.setPythonActionExecutor(executor);

        // The operator builds the child cache from the root cache as parent, never wiring the
        // Python bridge onto the child itself.
        ResourceCache childCache = setup.getOrCreateChildCache(classLoader, rootCache);
        verify(executor)
                .initializeResourceScope(
                        childCache.getScope(),
                        setup.getPlanJson(),
                        childCache.getResourceContext());
        when(executor.eagerMaterialize(ResourceType.AGENT, childCache.getScope()))
                .thenReturn(Collections.singletonMap("external", handle));
        List<Resource> materialized = childCache.eagerMaterialize(ResourceType.AGENT);

        assertThat(materialized).containsExactly(handle);
        assertThat(childCache.getResource("external", ResourceType.AGENT)).isSameAs(handle);
        // The runtime is asked for the child plan's resources, keyed by the child scope name.
        verify(executor).eagerMaterialize(ResourceType.AGENT, childCache.getScope());
    }

    @Test
    public void testDistinctSubagentSetupsWithIdenticalPlansOrNamesGetUniqueScopeKeys()
            throws Exception {
        AgentPlan emptyPlan = new AgentPlan(Map.of(), Map.of());
        Map<?, ?> rawPlan =
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .convertValue(emptyPlan, Map.class);
        String setupClass =
                org.apache.flink.agenticstreams.api.subagent
                        .InternalSubagentResourceDescriptorBuilder.SETUP_CLASS;
        InternalSubagentSetup first =
                new InternalSubagentSetup(
                        org.apache.flink.agenticstreams.api.resource.ResourceDescriptor.Builder
                                .newBuilder(setupClass)
                                .addInitialArgument("scope", "reviewer")
                                .addInitialArgument("plan", rawPlan)
                                .build(),
                        null);
        InternalSubagentSetup second =
                new InternalSubagentSetup(
                        org.apache.flink.agenticstreams.api.resource.ResourceDescriptor.Builder
                                .newBuilder(setupClass)
                                .addInitialArgument("scope", "other")
                                .addInitialArgument("plan", rawPlan)
                                .build(),
                        null);
        InternalSubagentSetup nestedSameName =
                new InternalSubagentSetup(
                        org.apache.flink.agenticstreams.api.resource.ResourceDescriptor.Builder
                                .newBuilder(setupClass)
                                .addInitialArgument("scope", "reviewer")
                                .addInitialArgument("plan", rawPlan)
                                .build(),
                        null);

        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        ResourceCache rootCache = new ResourceCache(new HashMap<>(), classLoader);
        PythonActionExecutor executor = mock(PythonActionExecutor.class);
        rootCache.setPythonActionExecutor(executor);

        ResourceCache firstCache = first.getOrCreateChildCache(classLoader, rootCache);
        ResourceCache secondCache = second.getOrCreateChildCache(classLoader, rootCache);
        ResourceCache nestedCache = nestedSameName.getOrCreateChildCache(classLoader, rootCache);

        assertThat(firstCache.getScope()).startsWith("reviewer#");
        assertThat(secondCache.getScope()).startsWith("other#");
        assertThat(nestedCache.getScope()).startsWith("reviewer#");
        assertThat(firstCache.getScope())
                .isNotEqualTo(secondCache.getScope())
                .isNotEqualTo(nestedCache.getScope());
        assertThat(secondCache.getScope()).isNotEqualTo(nestedCache.getScope());

        // Even without Python MCP servers, child scope creation initializes Python scope state
        // with each cache's own Java ResourceContext.
        verify(executor)
                .initializeResourceScope(
                        firstCache.getScope(),
                        first.getPlanJson(),
                        firstCache.getResourceContext());
        verify(executor)
                .initializeResourceScope(
                        secondCache.getScope(),
                        second.getPlanJson(),
                        secondCache.getResourceContext());
        verify(executor)
                .initializeResourceScope(
                        nestedCache.getScope(),
                        nestedSameName.getPlanJson(),
                        nestedCache.getResourceContext());

        RunnerContextImpl runner =
                new RunnerContextImpl(
                        new FlinkAgentsMetricGroupImpl(
                                UnregisteredMetricGroups.createUnregisteredOperatorMetricGroup()),
                        () -> {},
                        emptyPlan,
                        rootCache,
                        "job-1",
                        org.apache.flink.api.common.typeinfo.TypeInformation.of(
                                        org.apache.flink.agenticstreams.api.Event.class)
                                .createSerializer(new SerializerConfigImpl()),
                        false);
        assertThat(runner.getActiveScopeName()).isNull();
        runner.setResourceScope(first.childScope(runner));
        assertThat(runner.getActiveScopeName()).isEqualTo(firstCache.getScope());
        runner.setResourceScope(nestedSameName.childScope(runner));
        assertThat(runner.getActiveScopeName()).isEqualTo(nestedCache.getScope());
        runner.setResourceScope(null);
        assertThat(runner.getActiveScopeName()).isNull();
    }

    @Test
    public void testGetResourceNotFound() throws Exception {
        Agent agent = new Agent();
        AgentPlan agentPlan = new AgentPlan(agent);
        ResourceCache cache = new ResourceCache(agentPlan.getResourceProviders());

        assertThatThrownBy(() -> cache.getResource("non-existent", ResourceType.CHAT_MODEL))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Resource not found: non-existent");
    }

    @Test
    void opensResourceWithUserClassLoaderAndRestoresWorkerClassLoader() throws Exception {
        AgentPlan plan = new AgentPlan(new TestAgentWithResources());
        ClassLoader userLoader = getClass().getClassLoader();
        ClassLoader workerLoader = ClassLoader.getPlatformClassLoader();
        try (ResourceCache cache = new ResourceCache(plan.getResourceProviders(), userLoader);
                TemporaryClassLoaderContext ignored =
                        TemporaryClassLoaderContext.of(workerLoader)) {
            TestChatModel model =
                    (TestChatModel) cache.getResource("chatModel", ResourceType.CHAT_MODEL);
            assertThat(model.openClassLoader).isSameAs(userLoader);
            assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(workerLoader);
        }
    }

    @Test
    public void getResourceClosesUncachedResourceWhenOpenFails() throws Exception {
        ClassLoader userLoader = getClass().getClassLoader();
        ClassLoader workerLoader = ClassLoader.getPlatformClassLoader();
        RuntimeException openFailure = new RuntimeException("open failed");
        RuntimeException closeFailure = new RuntimeException("close failed");
        Resource resource = mock(Resource.class);
        ResourceProvider provider = mock(ResourceProvider.class);
        when(provider.provide(any(), any())).thenReturn(resource);
        doThrow(openFailure).when(resource).open();
        doAnswer(
                        invocation -> {
                            assertThat(Thread.currentThread().getContextClassLoader())
                                    .isSameAs(userLoader);
                            throw closeFailure;
                        })
                .when(resource)
                .close();
        ResourceCache cache =
                new ResourceCache(Map.of(ResourceType.TOOL, Map.of("tool", provider)), userLoader);

        try (TemporaryClassLoaderContext ignored = TemporaryClassLoaderContext.of(workerLoader)) {
            assertThatThrownBy(() -> cache.getResource("tool", ResourceType.TOOL))
                    .isSameAs(openFailure)
                    .satisfies(
                            thrown ->
                                    assertThat(thrown.getSuppressed())
                                            .containsExactly(closeFailure));
            assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(workerLoader);
        }

        verify(resource).close();
        assertThat(cachedResources(cache)).isEmpty();
    }

    /** A registered tool whose dependency may fail during startup. */
    public static class DependentTool extends TestTool {
        private boolean closed;

        public DependentTool(@JsonProperty("name") String name) {
            super(name);
        }

        @Override
        public void open() throws Exception {
            getResourceContext().getResource("prompt", ResourceType.PROMPT);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void retriesFailedToolStartupWithAFreshInstance() throws Exception {
        Agent agent = new Agent().addResource("tool", ResourceType.TOOL, new DependentTool("tool"));
        DependentTool tool;
        try (ResourceCache cache = new ResourceCache(new AgentPlan(agent).getResourceProviders())) {
            assertThatThrownBy(() -> cache.getResource("tool", ResourceType.TOOL))
                    .hasMessageContaining("Resource not found: prompt");

            cache.put("prompt", ResourceType.PROMPT, Prompt.fromText("ready"));
            tool = (DependentTool) cache.getResource("tool", ResourceType.TOOL);
            assertThat(tool.closed).isFalse();
            assertThat(cache.getResource("tool", ResourceType.TOOL)).isSameAs(tool);
        }
        assertThat(tool.closed).isTrue();
    }

    @Test
    public void testHasResourceCoversProvidersAndCachedOnlyEntries() throws Exception {
        TestAgentWithResources agent = new TestAgentWithResources();
        AgentPlan agentPlan = new AgentPlan(agent);
        ResourceCache cache = new ResourceCache(agentPlan.getResourceProviders());

        // registered provider, resource not yet created
        assertThat(cache.hasResource("myTool", ResourceType.TOOL)).isTrue();
        assertThat(cache.hasResource("non-existent", ResourceType.TOOL)).isFalse();

        // a resource inserted directly into the cache has no provider but must still be visible
        Resource cachedOnly =
                new Resource(new ResourceDescriptor("cachedOnly", Map.of()), null) {
                    @Override
                    public ResourceType getResourceType() {
                        return ResourceType.CHAT_MODEL;
                    }
                };
        assertThat(cache.hasResource("cachedOnly", ResourceType.CHAT_MODEL)).isFalse();
        cache.put("cachedOnly", ResourceType.CHAT_MODEL, cachedOnly);
        assertThat(cache.hasResource("cachedOnly", ResourceType.CHAT_MODEL)).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
        "CHAT_MODEL, MODEL_ROUTER, false, true",
        "CHAT_MODEL, MODEL_ROUTER, true, true",
        "MODEL_ROUTER, CHAT_MODEL, false, true",
        "MODEL_ROUTER, CHAT_MODEL, true, true",
        "TOOL, PROMPT, false, false",
        "TOOL, PROMPT, true, false",
        "PROMPT, TOOL, false, false",
        "PROMPT, TOOL, true, false"
    })
    void localModelsShadowBothModelTypesWhileOtherTypesInheritIndependently(
            ResourceType localType,
            ResourceType parentType,
            boolean cachedOnly,
            boolean shadowsParent)
            throws Exception {
        Resource ancestor = mock(Resource.class);
        Resource local = mock(Resource.class);
        ResourceProvider provider = mock(ResourceProvider.class);
        when(provider.provide(any(ResourceContext.class), any())).thenReturn(local);
        ResourceCache parent = new ResourceCache(Map.of());
        parent.put("model", parentType, ancestor);
        ResourceCache child =
                new ResourceCache(
                        cachedOnly ? Map.of() : Map.of(localType, Map.of("model", provider)),
                        getClass().getClassLoader(),
                        parent);
        if (cachedOnly) {
            child.put("model", localType, local);
        }
        ResourceCache grandchild = new ResourceCache(Map.of(), getClass().getClassLoader(), child);

        for (ResourceCache scope : List.of(child, grandchild)) {
            assertThat(scope.hasResource("model", localType)).isTrue();
            assertThat(scope.hasResource("model", parentType)).isEqualTo(!shadowsParent);
            if (shadowsParent) {
                assertThatThrownBy(() -> scope.getResource("model", parentType))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("Resource not found: model");
            } else {
                assertThat(scope.getResource("model", parentType)).isSameAs(ancestor);
            }
        }
        // Inspecting registrations does not construct a resource.
        verifyNoInteractions(provider, local, ancestor);
        assertThat(child.getResource("model", localType)).isSameAs(local);
        assertThat(grandchild.getResource("model", localType)).isSameAs(local);
        assertThat(parent.getResource("model", parentType)).isSameAs(ancestor);
    }

    @Test
    void inheritedResourcesRemainOwnedByTheirDeclaringScope() throws Exception {
        Resource router = mock(Resource.class);
        ResourceProvider provider = mock(ResourceProvider.class);
        when(provider.provide(any(ResourceContext.class), any())).thenReturn(router);
        ResourceCache parent =
                new ResourceCache(Map.of(ResourceType.MODEL_ROUTER, Map.of("model", provider)));
        ResourceCache child = new ResourceCache(Map.of(), getClass().getClassLoader(), parent);
        ResourceCache grandchild = new ResourceCache(Map.of(), getClass().getClassLoader(), child);
        PythonResourceAdapter parentAdapter = new TestPythonResourceAdapter();
        parent.bindPythonResourceAdapter(parentAdapter);
        grandchild.bindPythonResourceAdapter(new TestPythonResourceAdapter());
        // An unrelated resource type does not shadow the inherited router.
        child.put("model", ResourceType.TOOL, mock(Resource.class));

        assertThat(grandchild.hasResource("model", ResourceType.MODEL_ROUTER)).isTrue();
        verifyNoInteractions(provider, router);
        assertThat(grandchild.getResource("model", ResourceType.MODEL_ROUTER)).isSameAs(router);
        assertThat(parent.getResource("model", ResourceType.MODEL_ROUTER)).isSameAs(router);
        verify(provider).provide(parent.getResourceContext(), parentAdapter);
        verify(router).open();
        grandchild.close();
        child.close();
        verify(router, org.mockito.Mockito.never()).close();
        parent.close();
        verify(router).close();
    }

    @Test
    void failingLocalProviderDoesNotFallBackToParent() throws Exception {
        Resource inherited = mock(Resource.class);
        ResourceProvider provider = mock(ResourceProvider.class);
        IllegalStateException failure = new IllegalStateException("local model failed");
        when(provider.provide(any(ResourceContext.class), any())).thenThrow(failure);
        ResourceCache parent = new ResourceCache(Map.of());
        parent.put("model", ResourceType.CHAT_MODEL, inherited);
        ResourceCache child =
                new ResourceCache(
                        Map.of(ResourceType.CHAT_MODEL, Map.of("model", provider)),
                        getClass().getClassLoader(),
                        parent);

        assertThat(child.hasResource("model", ResourceType.CHAT_MODEL)).isTrue();
        assertThatThrownBy(() -> child.getResource("model", ResourceType.CHAT_MODEL))
                .isSameAs(failure);
        verifyNoInteractions(inherited);
    }

    @Test
    public void testGetResourceFromResourceProvider() throws Exception {
        TestAgentWithResources agent = new TestAgentWithResources();
        AgentPlan agentPlan = new AgentPlan(agent);
        ResourceCache cache = new ResourceCache(agentPlan.getResourceProviders());

        // Test getting a tool resource
        Resource myTool = cache.getResource("myTool", ResourceType.TOOL);
        assertThat(myTool).isNotNull();
        assertThat(myTool).isInstanceOf(TestTool.class);
        assertThat(myTool.getResourceType()).isEqualTo(ResourceType.TOOL);

        // Test getting a chat model resource
        Resource chatModel = cache.getResource("chatModel", ResourceType.CHAT_MODEL);
        assertThat(chatModel).isNotNull();
        assertThat(chatModel).isInstanceOf(TestChatModel.class);
        assertThat(chatModel.getResourceType()).isEqualTo(ResourceType.CHAT_MODEL);
        assertThat(((TestChatModel) chatModel).getModel()).isEqualTo("test-model");
        assertThat(cache.getResource("chatModel", ResourceType.CHAT_MODEL)).isSameAs(chatModel);

        assertThatThrownBy(() -> cache.getResource("pythonChatModel", ResourceType.CHAT_MODEL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PythonResourceAdapter is not set");

        cache.bindPythonResourceAdapter(new TestPythonResourceAdapter());
        Resource pythonChatModel = cache.getResource("pythonChatModel", ResourceType.CHAT_MODEL);
        assertThat(pythonChatModel).isNotNull();
        assertThat(pythonChatModel).isInstanceOf(PythonChatModelSetup.class);
        assertThat(pythonChatModel.getResourceType()).isEqualTo(ResourceType.CHAT_MODEL);

        // Test that resources are cached (should be the same instance)
        Resource myToolAgain = cache.getResource("myTool", ResourceType.TOOL);
        assertThat(myTool).isSameAs(myToolAgain);
    }

    /**
     * A cached resource failing with a non-{@code Exception} {@code Throwable} must not strand the
     * remaining resources, the cache clear, or the resource context. {@code
     * ActionExecutionOperator.close()} closes this cache before the Python interpreter precisely
     * because cached resources may hold Python references, so leaving resources open here while the
     * interpreter behind them is torn down would break that ordering.
     */
    @Test
    public void closeClosesEveryResourceWhenAnEarlierResourceThrowsError() throws Exception {
        ResourceCache cache = new ResourceCache(new HashMap<>());
        OutOfMemoryError failure = new OutOfMemoryError("resource close failed");
        RecordingResource failing = new RecordingResource(ResourceType.TOOL, failure);
        RecordingResource surviving = new RecordingResource(ResourceType.CHAT_MODEL, null);
        cache.put("failing", ResourceType.TOOL, failing);
        cache.put("surviving", ResourceType.CHAT_MODEL, surviving);
        // A real skill manager over a recorded repository, so that resourceContext.close()
        // running is observable rather than merely assumed from its position in the method.
        try (MockedConstruction<FileSystemSkillRepository> repos =
                mockConstruction(FileSystemSkillRepository.class)) {
            cache.put(Skills.SKILLS_CONFIG, ResourceType.SKILLS, Skills.fromLocalDir("unused"));
            cache.getResourceContext().getSkillDirs(List.of());
            assertThat(repos.constructed()).hasSize(1);

            // The Error reaches the caller unchanged rather than wrapped in an Exception, and
            // with nothing attached to it.
            assertThatThrownBy(cache::close)
                    .isSameAs(failure)
                    .satisfies(thrown -> assertThat(thrown.getSuppressed()).isEmpty());

            assertThat(failing.closed).isTrue();
            assertThat(surviving.closed).isTrue();
            // Neither the cache clear nor the resource context is skipped by the Error.
            assertThat(cachedResources(cache)).isEmpty();
            verify(repos.constructed().get(0)).close();
        }
    }

    /** The first failure is rethrown and any later one is attached as suppressed, never dropped. */
    @Test
    public void closeReportsFirstResourceFailureWithLaterOnesSuppressed() throws Exception {
        ResourceCache cache = new ResourceCache(new HashMap<>());
        RecordingResource first =
                new RecordingResource(ResourceType.TOOL, new IllegalStateException("first"));
        RecordingResource second =
                new RecordingResource(ResourceType.TOOL, new IllegalStateException("second"));
        cache.put("first", ResourceType.TOOL, first);
        cache.put("second", ResourceType.TOOL, second);

        Throwable thrown = catchThrowable(cache::close);

        // Iteration order over the cache is unspecified, so pin the aggregation rather than which
        // of the two lands first: one is thrown and the other is suppressed on it.
        assertThat(thrown).isInstanceOf(IllegalStateException.class);
        assertThat(thrown.getSuppressed()).hasSize(1);
        assertThat(new String[] {thrown.getMessage(), thrown.getSuppressed()[0].getMessage()})
                .containsExactlyInAnyOrder("first", "second");
        assertThat(first.closed).isTrue();
        assertThat(second.closed).isTrue();
    }

    /**
     * The close-all guarantee has to reach the nested skill repositories, not stop at {@code
     * ResourceContextImpl}. Exercised through the real production path — {@code
     * ResourceCache.close()} → {@code ResourceContextImpl.close()} → {@code SkillManager.close()} →
     * the repos — because {@code ResourceContextImpl} clears its manager reference in a {@code
     * finally}, so a repo skipped here can never be retried and leaks its temp directory.
     */
    @Test
    public void closeClosesEverySkillRepositoryWhenAnEarlierRepoThrowsError() throws Exception {
        // Both repos fail, so the assertions do not depend on the de-dup set's iteration order:
        // a handler narrowed to Exception anywhere along the chain stops at whichever runs first
        // and leaves the other unclosed, which fails here either way round.
        Error firstBoom = new Error("repo close failed");
        Error secondBoom = new Error("other repo close failed");
        RecordingRepo failing = new RecordingRepo("alpha", firstBoom);
        RecordingRepo surviving = new RecordingRepo("beta", secondBoom);
        List<RecordingRepo> ordered = List.of(failing, surviving);
        Skills skills = Skills.fromLocalDir("first", "second");
        try (MockedConstruction<FileSystemSkillRepository> ignored =
                mockConstruction(
                        FileSystemSkillRepository.class,
                        (repo, context) -> {
                            RecordingRepo recording = ordered.get(context.getCount() - 1);
                            when(repo.getSkills()).thenAnswer(invocation -> recording.getSkills());
                            when(repo.getSkillDir(org.mockito.ArgumentMatchers.anyString()))
                                    .thenReturn(java.nio.file.Path.of("unused"));
                            org.mockito.Mockito.doAnswer(
                                            invocation -> {
                                                recording.close();
                                                return null;
                                            })
                                    .when(repo)
                                    .close();
                        })) {
            ResourceCache cache = new ResourceCache(new HashMap<>());
            cache.put(Skills.SKILLS_CONFIG, ResourceType.SKILLS, skills);
            // Force the lazily-cached SkillManager to exist, so close() has repos to release.
            cache.getResourceContext().getSkillDirs(List.of("alpha"));

            // The Error reaches the caller unwrapped, through both intervening close() methods.
            Throwable thrown = catchThrowable(cache::close);

            assertThat(thrown).isInstanceOf(Error.class);
            assertThat(failing.closed).isTrue();
            assertThat(surviving.closed).isTrue();
            assertThat(thrown.getSuppressed()).hasSize(1);
            assertThat(List.of(thrown, thrown.getSuppressed()[0]))
                    .containsExactlyInAnyOrder(firstBoom, secondBoom);
        }
    }

    /** A skill repository that records its close and can be made to fail it. */
    private static final class RecordingRepo implements SkillRepository {
        private final AgentSkill skill;
        private final Throwable failure;
        private boolean closed = false;

        private RecordingRepo(String skillName, Throwable failure) {
            this.skill = new AgentSkill(skillName, "fake", "body", null, null, null);
            this.failure = failure;
        }

        @Override
        public AgentSkill getSkill(String name) {
            return name.equals(skill.getName()) ? skill : null;
        }

        @Override
        public List<AgentSkill> getSkills() {
            return List.of(skill);
        }

        @Override
        public Map<String, String> getResources(String name) {
            return Map.of();
        }

        @Override
        public void close() {
            closed = true;
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            if (failure instanceof RuntimeException) {
                throw (RuntimeException) failure;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<ResourceType, Map<String, Resource>> cachedResources(ResourceCache cache)
            throws Exception {
        Field field = ResourceCache.class.getDeclaredField("cache");
        field.setAccessible(true);
        return (Map<ResourceType, Map<String, Resource>>) field.get(cache);
    }

    /** Records whether {@code close()} ran, and optionally fails it. */
    private static final class RecordingResource extends Resource {
        private final ResourceType type;
        private final Throwable failure;
        private boolean closed = false;

        private RecordingResource(ResourceType type, Throwable failure) {
            this.type = type;
            this.failure = failure;
        }

        @Override
        public ResourceType getResourceType() {
            return type;
        }

        @Override
        public void close() throws Exception {
            closed = true;
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            if (failure instanceof Exception) {
                throw (Exception) failure;
            }
        }
    }

    /** Test Java sub-agent setup, registered as an AGENT resource. */
    public static class TestAgentSetup extends BaseDeferredSubagentSetup {

        public TestAgentSetup() {
            this(
                    ResourceDescriptor.Builder.newBuilder(TestAgentSetup.class.getName()).build(),
                    null);
        }

        public TestAgentSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
        }

        @Override
        public SubagentCall prepare(
                RunnerContext ctx, Object prompt, String sessionId, String callId) {
            return null;
        }
    }

    @Test
    public void testMaterializingAnAgentInjectsTheResourceNameAsSubagentName() throws Exception {
        Map<ResourceType, Map<String, ResourceProvider>> providers = new HashMap<>();
        Map<String, ResourceProvider> agentProviders = new HashMap<>();
        agentProviders.put(
                "reviewer",
                new org.apache.flink.agenticstreams.plan.resourceprovider.JavaResourceProvider(
                        "reviewer",
                        ResourceType.AGENT,
                        ResourceDescriptor.Builder.newBuilder(TestAgentSetup.class.getName())
                                .build()));
        providers.put(ResourceType.AGENT, agentProviders);

        ResourceCache cache = new ResourceCache(providers);
        List<Resource> materialized = cache.eagerMaterialize(ResourceType.AGENT);

        assertThat(materialized).hasSize(1);
        assertThat(materialized.get(0)).isInstanceOf(TestAgentSetup.class);
        // The framework owns the identity: the resource name becomes the sub-agent name.
        assertThat(
                        cache.getSubagentExecutor((TestAgentSetup) materialized.get(0))
                                .getSubagentName())
                .isEqualTo("reviewer");
    }

    // ---------------------------------------------------------------------------------------
    // Concurrency. Every wait is bounded so a lock regression fails instead of hanging. Tests
    // tagged "Regression" fail or time out on the monitor-based cache they replace.
    // ---------------------------------------------------------------------------------------

    private static final long WAIT_SECONDS = 10;

    private static ExecutorService daemonThread(String name) {
        return Executors.newSingleThreadExecutor(
                runnable -> {
                    Thread thread = new Thread(runnable, name);
                    thread.setDaemon(true);
                    return thread;
                });
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("latch released").isTrue();
    }

    private static <T> T get(Future<T> future) throws Exception {
        return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static ResourceProvider provider(
            String name,
            ResourceType type,
            FunctionWithException<ResourceContext, Resource, Exception> factory) {
        return new ResourceProvider(name, type) {
            @Override
            public Resource provide(ResourceContext resourceContext) throws Exception {
                return factory.apply(resourceContext);
            }
        };
    }

    private static ResourceProvider skillsProvider() throws Exception {
        return JavaSerializableResourceProvider.createResourceProvider(
                Skills.SKILLS_CONFIG,
                ResourceType.SKILLS,
                Skills.fromLocalDir(
                        Path.of("src/test/resources/skills").toAbsolutePath().toString()));
    }

    /** A resource whose {@code open()} runs a test action against its resource context. */
    private static final class OnOpen extends Resource {
        private final ResourceContext context;
        private final ThrowingConsumer<ResourceContext, Exception> action;

        private OnOpen(
                ResourceContext context, ThrowingConsumer<ResourceContext, Exception> action) {
            this.context = context;
            this.action = action;
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.CHAT_MODEL;
        }

        @Override
        public void open() throws Exception {
            action.accept(context);
        }
    }

    /** A resource whose {@code open()} signals entry and stays inside until released. */
    private static final class GatedResource extends Resource {
        private final CountDownLatch opening = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile boolean opened;

        @Override
        public ResourceType getResourceType() {
            return ResourceType.CHAT_MODEL;
        }

        @Override
        public void open() throws Exception {
            opening.countDown();
            // Longer than any test-side wait, so the test's own timeout reports a regression.
            if (!release.await(6 * WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Gated open was never released");
            }
            opened = true;
        }
    }

    /**
     * Runs {@code check} on a worker while the init thread is inside {@code gated.open()} for
     * resource {@code b} of {@code cache}. The check must finish before the open is released.
     */
    private static <T> T whileOpening(
            ResourceCache cache, GatedResource gated, ExecutorService init, Callable<T> check)
            throws Exception {
        ExecutorService worker = daemonThread("worker");
        try {
            Future<Resource> opening =
                    init.submit(() -> cache.getResource("b", ResourceType.CHAT_MODEL));
            await(gated.opening);
            T result;
            try {
                result = get(worker.submit(check));
            } finally {
                gated.release.countDown();
            }
            assertThat(get(opening)).isSameAs(gated);
            return result;
        } finally {
            worker.shutdownNow();
        }
    }

    /**
     * Seam between the context's skill-manager initialization and the cache: on the previous
     * implementation {@code hasResource} ran while holding the context monitor and before taking
     * the cache monitor, so parking the designated thread here reproduces the exact inversion.
     */
    private static final class InversionSeamCache extends ResourceCache {
        private final CountDownLatch workerInContext = new CountDownLatch(1);
        private final CountDownLatch releaseWorker = new CountDownLatch(1);
        private volatile Thread gated;

        private InversionSeamCache(
                Map<ResourceType, Map<String, ResourceProvider>> providers,
                @Nullable ResourceCache parent) {
            super(providers, InversionSeamCache.class.getClassLoader(), parent);
        }

        @Override
        public boolean hasResource(String name, ResourceType type) {
            if (Thread.currentThread() == gated && Skills.SKILLS_CONFIG.equals(name)) {
                gated = null;
                workerInContext.countDown();
                try {
                    await(releaseWorker);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return super.hasResource(name, type);
        }
    }

    /** Regression: a worker's first skill use must not deadlock with a model opening skills. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(60)
    void skillManagerFirstUseDoesNotDeadlockWithChatModelOpen(boolean inChild) throws Exception {
        ExecutorService init = daemonThread("init");
        ExecutorService worker = daemonThread("worker");
        try {
            AtomicReference<SkillManager> modelManager = new AtomicReference<>();
            AtomicReference<InversionSeamCache> seamRef = new AtomicReference<>();
            ResourceProvider model =
                    provider(
                            "model",
                            ResourceType.CHAT_MODEL,
                            context ->
                                    new OnOpen(
                                            context,
                                            ctx -> {
                                                InversionSeamCache seam = seamRef.get();
                                                await(seam.workerInContext);
                                                seam.releaseWorker.countDown();
                                                ctx.generateAvailableSkillsPrompt(List.of());
                                                modelManager.set(
                                                        ((ResourceContextImpl) ctx)
                                                                .getSkillManager());
                                            }));
            ResourceCache owner =
                    get(
                            init.submit(
                                    () -> {
                                        ResourceCache root;
                                        InversionSeamCache seam;
                                        if (inChild) {
                                            root =
                                                    new ResourceCache(
                                                            Map.of(
                                                                    ResourceType.SKILLS,
                                                                    Map.of(
                                                                            Skills.SKILLS_CONFIG,
                                                                            skillsProvider())));
                                            seam =
                                                    new InversionSeamCache(
                                                            Map.of(
                                                                    ResourceType.CHAT_MODEL,
                                                                    Map.of("model", model)),
                                                            root);
                                        } else {
                                            seam =
                                                    new InversionSeamCache(
                                                            Map.of(
                                                                    ResourceType.SKILLS,
                                                                    Map.of(
                                                                            Skills.SKILLS_CONFIG,
                                                                            skillsProvider()),
                                                                    ResourceType.CHAT_MODEL,
                                                                    Map.of("model", model)),
                                                            null);
                                            root = seam;
                                        }
                                        root.getResource(Skills.SKILLS_CONFIG, ResourceType.SKILLS);
                                        seamRef.set(seam);
                                        return root;
                                    }));
            InversionSeamCache seam = seamRef.get();
            ResourceContextImpl context = seam.getResourceContext();

            Future<SkillManager> fromWorker =
                    worker.submit(
                            () -> {
                                seam.gated = Thread.currentThread();
                                context.getSkillDirs(List.of("github"));
                                return context.getSkillManager();
                            });
            Future<Resource> opened =
                    init.submit(() -> seam.getResource("model", ResourceType.CHAT_MODEL));

            SkillManager manager = get(fromWorker);
            get(opened);
            assertThat(manager)
                    .isNotNull()
                    .isSameAs(modelManager.get())
                    .isSameAs(owner.getResourceContext().getSkillManager());
        } finally {
            init.shutdownNow();
            worker.shutdownNow();
        }
    }

    /** Regression: a hit does not wait for another resource's open. */
    @Test
    @Timeout(60)
    void hitDoesNotWaitForSlowOpen() throws Exception {
        ExecutorService init = daemonThread("init");
        try {
            GatedResource gated = new GatedResource();
            TestTool tool = new TestTool("a");
            ResourceCache cache =
                    get(
                            init.submit(
                                    () ->
                                            new ResourceCache(
                                                    Map.of(
                                                            ResourceType.TOOL,
                                                            Map.of(
                                                                    "a",
                                                                    provider(
                                                                            "a",
                                                                            ResourceType.TOOL,
                                                                            ctx -> tool)),
                                                            ResourceType.CHAT_MODEL,
                                                            Map.of(
                                                                    "b",
                                                                    provider(
                                                                            "b",
                                                                            ResourceType.CHAT_MODEL,
                                                                            ctx -> gated))))));
            get(init.submit(() -> cache.getResource("a", ResourceType.TOOL)));

            assertThat(
                            whileOpening(
                                    cache,
                                    gated,
                                    init,
                                    () -> cache.getResource("a", ResourceType.TOOL)))
                    .isSameAs(tool);
        } finally {
            init.shutdownNow();
        }
    }

    private static Map<ResourceType, Map<String, ResourceProvider>> agentAndGatedProviders(
            @Nullable GatedResource gated) {
        Map<ResourceType, Map<String, ResourceProvider>> providers = new HashMap<>();
        providers.put(
                ResourceType.AGENT,
                Map.of(
                        "reviewer",
                        new JavaResourceProvider(
                                "reviewer",
                                ResourceType.AGENT,
                                ResourceDescriptor.Builder.newBuilder(
                                                TestAgentSetup.class.getName())
                                        .build())));
        if (gated != null) {
            providers.put(
                    ResourceType.CHAT_MODEL,
                    Map.of("b", provider("b", ResourceType.CHAT_MODEL, ctx -> gated)));
        }
        return providers;
    }

    /** Regression: a local executor lookup does not wait for an open in the same cache. */
    @Test
    @Timeout(60)
    void subagentExecutorLookupDoesNotWaitForSlowOpen() throws Exception {
        ExecutorService init = daemonThread("init");
        try {
            GatedResource gated = new GatedResource();
            ResourceCache cache =
                    get(init.submit(() -> new ResourceCache(agentAndGatedProviders(gated))));
            SubagentSetup setup =
                    (SubagentSetup)
                            get(
                                    init.submit(
                                            () ->
                                                    cache.getResource(
                                                            "reviewer", ResourceType.AGENT)));

            assertThat(whileOpening(cache, gated, init, () -> cache.getSubagentExecutor(setup)))
                    .isNotNull();
        } finally {
            init.shutdownNow();
        }
    }

    /** Regression: a child's lookup of a parent executor does not wait for the child's open. */
    @Test
    @Timeout(60)
    void inheritedSubagentExecutorLookupDoesNotWaitForChildOpen() throws Exception {
        ExecutorService init = daemonThread("init");
        try {
            GatedResource gated = new GatedResource();
            ResourceCache root =
                    get(init.submit(() -> new ResourceCache(agentAndGatedProviders(null))));
            ResourceCache child =
                    new ResourceCache(
                            Map.of(
                                    ResourceType.CHAT_MODEL,
                                    Map.of(
                                            "b",
                                            provider("b", ResourceType.CHAT_MODEL, ctx -> gated))),
                            getClass().getClassLoader(),
                            root);
            SubagentSetup setup =
                    (SubagentSetup)
                            get(
                                    init.submit(
                                            () ->
                                                    root.getResource(
                                                            "reviewer", ResourceType.AGENT)));

            assertThat(whileOpening(child, gated, init, () -> child.getSubagentExecutor(setup)))
                    .isSameAs(root.getSubagentExecutor(setup));
        } finally {
            init.shutdownNow();
        }
    }

    /** Regression: a cached hooked tool view does not wait for an open in the same cache. */
    @Test
    @Timeout(60)
    void cachedToolViewDoesNotWaitForSlowOpen() throws Exception {
        ExecutorService init = daemonThread("init");
        try {
            GatedResource gated = new GatedResource();
            AgentPlan plan = new AgentPlan(new ToolHooksTest.SearchAgent());
            Map<ResourceType, Map<String, ResourceProvider>> providers =
                    new HashMap<>(plan.getResourceProviders());
            providers.put(
                    ResourceType.CHAT_MODEL,
                    Map.of("b", provider("b", ResourceType.CHAT_MODEL, ctx -> gated)));
            ResourceCache cache =
                    get(
                            init.submit(
                                    () ->
                                            new ResourceCache(
                                                    providers,
                                                    plan.getHookBindings(),
                                                    getClass().getClassLoader(),
                                                    (ResourceCache) null,
                                                    null)));
            Resource view = get(init.submit(() -> cache.getResource("search", ResourceType.TOOL)));
            assertThat(view).isInstanceOf(HookedTool.class);

            assertThat(
                            whileOpening(
                                    cache,
                                    gated,
                                    init,
                                    () -> cache.getResource("search", ResourceType.TOOL)))
                    .isSameAs(view);
        } finally {
            init.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    void skillManagerHitDoesNotWaitForSlowOpen() throws Exception {
        ExecutorService init = daemonThread("init");
        try {
            GatedResource gated = new GatedResource();
            ResourceCache cache =
                    get(
                            init.submit(
                                    () ->
                                            new ResourceCache(
                                                    Map.of(
                                                            ResourceType.SKILLS,
                                                            Map.of(
                                                                    Skills.SKILLS_CONFIG,
                                                                    skillsProvider()),
                                                            ResourceType.CHAT_MODEL,
                                                            Map.of(
                                                                    "b",
                                                                    provider(
                                                                            "b",
                                                                            ResourceType.CHAT_MODEL,
                                                                            ctx -> gated))))));
            ResourceContext context = cache.getResourceContext();
            List<String> dirs = get(init.submit(() -> context.getSkillDirs(List.of("github"))));

            assertThat(
                            whileOpening(
                                    cache,
                                    gated,
                                    init,
                                    () -> context.getSkillDirs(List.of("github"))))
                    .isEqualTo(dirs);
        } finally {
            init.shutdownNow();
        }
    }

    /** Regression: a worker missing a resource fails fast, even one that is being opened. */
    @Test
    @Timeout(60)
    void nonInitMissFailsFastDuringSlowOpen() throws Exception {
        ExecutorService init = daemonThread("init");
        try {
            GatedResource gated = new GatedResource();
            AtomicInteger gatedProvided = new AtomicInteger();
            AtomicInteger otherProvided = new AtomicInteger();
            ResourceCache cache =
                    get(
                            init.submit(
                                    () ->
                                            new ResourceCache(
                                                    Map.of(
                                                            ResourceType.CHAT_MODEL,
                                                            Map.of(
                                                                    "b",
                                                                    provider(
                                                                            "b",
                                                                            ResourceType.CHAT_MODEL,
                                                                            ctx -> {
                                                                                gatedProvided
                                                                                        .incrementAndGet();
                                                                                return gated;
                                                                            }),
                                                                    "c",
                                                                    provider(
                                                                            "c",
                                                                            ResourceType.CHAT_MODEL,
                                                                            ctx -> {
                                                                                otherProvided
                                                                                        .incrementAndGet();
                                                                                return new TestPythonHandle();
                                                                            }))))));

            whileOpening(
                    cache,
                    gated,
                    init,
                    () -> {
                        for (String name : List.of("b", "c")) {
                            assertThatThrownBy(
                                            () -> cache.getResource(name, ResourceType.CHAT_MODEL))
                                    .isInstanceOf(IllegalStateException.class)
                                    .hasMessageContaining("resource '%s' of type CHAT_MODEL", name)
                                    .hasMessageContaining("asynchronous thread");
                        }
                        return null;
                    });
            assertThat(gatedProvided).hasValue(1);
            assertThat(otherProvided).hasValue(0);
        } finally {
            init.shutdownNow();
        }
    }

    /** Regression: {@code put} waits for an initialization in progress in the same cache. */
    @Test
    @Timeout(60)
    void putIsSerializedWithInitialization() throws Exception {
        ExecutorService first = daemonThread("init-a");
        ExecutorService second = daemonThread("init-b");
        try {
            GatedResource gated = new GatedResource();
            AgentPlan plan =
                    new AgentPlan(
                            Map.of(),
                            Map.of(
                                    ResourceType.CHAT_MODEL,
                                    Map.of(
                                            "b",
                                            provider("b", ResourceType.CHAT_MODEL, ctx -> gated))));
            ResourceCache cache =
                    new ResourceCache(plan, getClass().getClassLoader(), () -> null, () -> true);
            CountDownLatch contenderStarted = new CountDownLatch(1);

            Future<Resource> opening =
                    first.submit(() -> cache.getResource("b", ResourceType.CHAT_MODEL));
            await(gated.opening);
            Future<Boolean> openFinishedWhenPutReturned =
                    second.submit(
                            () -> {
                                contenderStarted.countDown();
                                cache.put("x", ResourceType.TOOL, new TestTool("x"));
                                return gated.opened;
                            });
            await(contenderStarted);
            gated.release.countDown();

            assertThat(get(openFinishedWhenPutReturned)).isTrue();
            assertThat(get(opening)).isSameAs(gated);
        } finally {
            first.shutdownNow();
            second.shutdownNow();
        }
    }

    /** Regression: only initialization threads may register resources. */
    @Test
    @Timeout(60)
    void putFromNonInitThreadIsRejected() throws Exception {
        ExecutorService worker = daemonThread("worker");
        try {
            ResourceCache cache = new ResourceCache(Map.of());
            assertThatThrownBy(
                            () ->
                                    get(
                                            worker.submit(
                                                    () -> {
                                                        cache.put(
                                                                "x",
                                                                ResourceType.TOOL,
                                                                new TestTool("x"));
                                                        return null;
                                                    })))
                    .cause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("resource 'x' of type TOOL");
            assertThat(cache.hasResource("x", ResourceType.TOOL)).isFalse();
        } finally {
            worker.shutdownNow();
        }
    }

    /**
     * Sibling scopes keep separate init locks: an open in one sibling may wait for an open in the
     * other, which itself resolves a parent resource.
     */
    @Test
    @Timeout(60)
    void siblingScopeOpensDoNotDeadlock() throws Exception {
        ExecutorService mailbox = daemonThread("mailbox");
        ExecutorService action = daemonThread("action");
        try {
            CountDownLatch xOpening = new CountDownLatch(1);
            CountDownLatch yOpened = new CountDownLatch(1);
            TestTool parentTool = new TestTool("p");
            AgentPlan plan =
                    new AgentPlan(
                            Map.of(),
                            Map.of(
                                    ResourceType.TOOL,
                                    Map.of(
                                            "p",
                                            provider("p", ResourceType.TOOL, ctx -> parentTool))));
            ResourceCache root =
                    new ResourceCache(plan, getClass().getClassLoader(), () -> null, () -> true);
            ResourceCache first =
                    new ResourceCache(
                            Map.of(
                                    ResourceType.CHAT_MODEL,
                                    Map.of(
                                            "x",
                                            provider(
                                                    "x",
                                                    ResourceType.CHAT_MODEL,
                                                    context ->
                                                            new OnOpen(
                                                                    context,
                                                                    ctx -> {
                                                                        xOpening.countDown();
                                                                        await(yOpened);
                                                                    })))),
                            getClass().getClassLoader(),
                            root);
            ResourceCache second =
                    new ResourceCache(
                            Map.of(
                                    ResourceType.CHAT_MODEL,
                                    Map.of(
                                            "y",
                                            provider(
                                                    "y",
                                                    ResourceType.CHAT_MODEL,
                                                    context ->
                                                            new OnOpen(
                                                                    context,
                                                                    ctx -> {
                                                                        assertThat(
                                                                                        ctx
                                                                                                .getResource(
                                                                                                        "p",
                                                                                                        ResourceType
                                                                                                                .TOOL))
                                                                                .isSameAs(
                                                                                        parentTool);
                                                                        yOpened.countDown();
                                                                    })))),
                            getClass().getClassLoader(),
                            root);

            Future<Resource> x =
                    mailbox.submit(() -> first.getResource("x", ResourceType.CHAT_MODEL));
            await(xOpening);
            Future<Resource> y =
                    action.submit(() -> second.getResource("y", ResourceType.CHAT_MODEL));

            assertThat(get(y)).isInstanceOf(OnOpen.class);
            assertThat(get(x)).isInstanceOf(OnOpen.class);
        } finally {
            mailbox.shutdownNow();
            action.shutdownNow();
        }
    }
}
