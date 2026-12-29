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

package org.apache.flink.agenticstreams.plan;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.ChatModelSetup;
import org.apache.flink.agenticstreams.api.annotation.MCPServer;
import org.apache.flink.agenticstreams.api.annotation.MediaModelConnection;
import org.apache.flink.agenticstreams.api.annotation.MediaModelSetup;
import org.apache.flink.agenticstreams.api.annotation.RerankModelConnection;
import org.apache.flink.agenticstreams.api.annotation.RerankModelSetup;
import org.apache.flink.agenticstreams.api.annotation.Tool;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.function.PythonFunction;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.SerializableResource;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaSerializableResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.util.InstantiationUtil;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Test for {@link AgentPlan} constructor that takes an Agent. */
public class AgentPlanTest {

    @Test
    void largePromptSurvivesPlanSerialization() throws Exception {
        // Fewer than 65,535 characters, but more than 65,535 modified UTF-8 bytes.
        String text = "订单".repeat(12000) + "{id}";
        Agent agent =
                new TestAgent()
                        .addResource("instructions", ResourceType.PROMPT, Prompt.fromText(text));

        AgentPlan restored = InstantiationUtil.clone(new AgentPlan(agent));
        Prompt prompt =
                (Prompt)
                        restored.getResourceProviders()
                                .get(ResourceType.PROMPT)
                                .get("instructions")
                                .provide(null);
        assertThat(prompt.formatString(Map.of("id", "42"))).isEqualTo("订单".repeat(12000) + "42");
    }

    /** Test event class for testing. */
    public static class TestEvent extends Event {
        public static final String EVENT_TYPE = "TestEvent";

        private final String data;

        public TestEvent(String data) {
            super(EVENT_TYPE);
            this.data = data;
        }

        public String getData() {
            return data;
        }
    }

    /** Test tool resource class. */
    public static class TestTool extends SerializableResource {
        private final String name;

        public TestTool(String name) {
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

    /** Test agent class with annotated methods. */
    public static class TestAgent extends Agent {

        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        public void handleInputEvent(Event event, RunnerContext context) {
            InputEvent inputEvent = InputEvent.fromEvent(event);
        }

        @org.apache.flink.agenticstreams.api.annotation.Action({
            TestEvent.EVENT_TYPE,
            EventType.OutputEvent
        })
        public void handleMultipleEvents(Event event, RunnerContext context) {
            // Test action implementation
        }

        // This method is not annotated, so it should not be included
        public void nonAnnotatedMethod(Event event, RunnerContext context) {
            // This should not be included in the agent plan
        }
    }

    /** Test agent class with resource annotations. */
    public static class TestAgentWithResources extends Agent {

        @Tool private TestTool myTool = new TestTool("myTool");

        @ChatModelSetup
        public static ResourceDescriptor chatModel() {
            return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_SETUP)
                    .addInitialArgument("connection", "ollama")
                    .addInitialArgument("model", "test-model")
                    .build();
        }

        @ChatModelSetup
        public static ResourceDescriptor pythonChatModel() {
            return PythonResourceDescriptor.Builder.newBuilder("test.module.TestClazz").build();
        }

        @Tool private TestTool anotherTool = new TestTool("anotherTool");

        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        public void handleInputEvent(Event event, RunnerContext context) {
            InputEvent inputEvent = InputEvent.fromEvent(event);
        }
    }

    @Test
    public void testConstructorWithAgent() throws Exception {
        // Create an agent instance
        TestAgent agent = new TestAgent();

        // Create AgentPlan using the new constructor
        AgentPlan agentPlan = new AgentPlan(agent);

        // Verify that actions were collected correctly
        assertThat(agentPlan.getActions().size()).isEqualTo(6);
        assertThat(agentPlan.getActions()).containsKey("handleInputEvent");
        assertThat(agentPlan.getActions()).containsKey("handleMultipleEvents");

        // Verify action details for handleInputEvent
        Action inputAction = agentPlan.getActions().get("handleInputEvent");
        assertThat(inputAction).isNotNull();
        assertThat(inputAction.getName()).isEqualTo("handleInputEvent");
        assertThat(inputAction.getTriggerConditions()).isEqualTo(List.of(InputEvent.EVENT_TYPE));
        assertThat(inputAction.getExec()).isInstanceOf(JavaFunction.class);

        // Check that the JavaFunction instance has the correct method/class/params
        JavaFunction exec = (JavaFunction) inputAction.getExec();
        assertThat(exec.getQualName()).isEqualTo(TestAgent.class.getName());
        assertThat(exec.getMethodName()).isEqualTo("handleInputEvent");
        assertThat(exec.getParameterTypes()).containsExactly(Event.class, RunnerContext.class);

        // Verify action details for handleMultipleEvents
        Action multiAction = agentPlan.getActions().get("handleMultipleEvents");
        assertThat(multiAction).isNotNull();
        assertThat(multiAction.getName()).isEqualTo("handleMultipleEvents");
        assertThat(multiAction.getTriggerConditions())
                .isEqualTo(List.of(TestEvent.EVENT_TYPE, OutputEvent.EVENT_TYPE));
        assertThat(multiAction.getExec()).isInstanceOf(JavaFunction.class);
    }

    @Test
    public void rejectsInvalidConditionsInPlan() {
        for (String[] invalidConditions :
                List.<String[]>of(new String[0], new String[] {"  "}, new String[] {null})) {
            Agent agent = new Agent();
            agent.addAction(
                    "invalid", invalidConditions, new PythonFunction("pkg", "function"), null);

            assertThat(agent.getActions()).containsKey("invalid");
            assertThatThrownBy(() -> new AgentPlan(agent))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    public void preservesYamlActionOrder(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("ordered_actions.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    actions:\n"
                        + "      - name: first\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [input]\n"
                        + "      - name: second\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [input]\n"
                        + "      - name: third\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [input]\n"
                        + "      - name: fourth\n"
                        + "        function: pkg.mod:fn\n"
                        + "        trigger_conditions: [input]\n");
        Agent agent = YamlLoader.buildAgents(file).getAgents().get("a");

        assertThat(new AgentPlan(agent).getActions().keySet())
                .containsExactly(
                        "chat_model_action",
                        "decision_model_action",
                        "tool_call_action",
                        "context_retrieval_action",
                        "first",
                        "second",
                        "third",
                        "fourth");
    }

    @Test
    public void testConstructorWithAgentNoActions() throws Exception {
        // Create an agent with no annotated methods
        Agent emptyAgent = new Agent() {
                    // No annotated methods
                };

        // Create AgentPlan using the new constructor
        AgentPlan agentPlan = new AgentPlan(emptyAgent);

        // Verify that no actions were collected
        assertThat(agentPlan.getActions().size()).isEqualTo(4);
    }

    @Test
    public void testBuiltInActionsAreJavaNativeAfterCompile() throws Exception {
        AgentPlan agentPlan = new AgentPlan(new Agent() {});

        for (String name :
                List.of(
                        "chat_model_action",
                        "decision_model_action",
                        "tool_call_action",
                        "context_retrieval_action")) {
            Action action = agentPlan.getActions().get(name);
            assertThat(action).isNotNull();
            assertThat(action.getExec()).isInstanceOf(JavaFunction.class);
        }
    }

    /** Cross-language action via an {@code @Action}-annotated descriptor field. */
    public static class AgentWithCrossLanguageAction extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        private static final PythonFunction handle =
                PythonFunction.of("my_pkg.handlers", "handle_input");
    }

    @Test
    public void testFieldDescriptorCompilesToPythonFunctionExec() throws Exception {
        AgentPlan plan = new AgentPlan(new AgentWithCrossLanguageAction());

        Action action = plan.getActions().get("handle");
        assertThat(action).isNotNull();
        assertThat(action.getExec())
                .as("a PythonFunction descriptor field must compile to a plan PythonFunction exec")
                .isInstanceOf(org.apache.flink.agenticstreams.plan.PythonFunction.class);

        org.apache.flink.agenticstreams.plan.PythonFunction exec =
                (org.apache.flink.agenticstreams.plan.PythonFunction) action.getExec();
        assertThat(exec.getModule()).isEqualTo("my_pkg.handlers");
        assertThat(exec.getQualName()).isEqualTo("handle_input");
        assertThat(action.getTriggerConditions()).containsExactly(InputEvent.EVENT_TYPE);
    }

    /** Plain {@code @Action} on a method compiles to a native Java exec. */
    public static class AgentWithNativeJavaAction extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        public static void handle(Event event, RunnerContext ctx) {
            // intentionally empty
        }
    }

    @Test
    public void testNativeMethodActionCompilesToJavaFunctionExec() throws Exception {
        AgentPlan plan = new AgentPlan(new AgentWithNativeJavaAction());

        Action action = plan.getActions().get("handle");
        assertThat(action).isNotNull();
        assertThat(action.getExec())
                .as("an @Action method must compile to a plan JavaFunction exec")
                .isInstanceOf(JavaFunction.class);
    }

    /** {@code @Action(name = ...)} overrides the default member name. */
    public static class AgentWithRenamedFieldAction extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(
                value = EventType.InputEvent,
                name = "renamed")
        private static final PythonFunction handle =
                PythonFunction.of("my_pkg.handlers", "handle_input");
    }

    @Test
    public void testNameOverrideReplacesMemberName() throws Exception {
        AgentPlan plan = new AgentPlan(new AgentWithRenamedFieldAction());
        assertThat(plan.getActions()).containsKey("renamed");
        assertThat(plan.getActions()).doesNotContainKey("handle");
    }

    /** {@code @Action(name = ...)} on a method overrides the default method name. */
    public static class AgentWithRenamedMethodAction extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(
                value = EventType.InputEvent,
                name = "renamedMethod")
        public static void handle(Event event, RunnerContext ctx) {
            // intentionally empty
        }
    }

    @Test
    public void testNameOverrideReplacesMethodName() throws Exception {
        AgentPlan plan = new AgentPlan(new AgentWithRenamedMethodAction());
        assertThat(plan.getActions()).containsKey("renamedMethod");
        assertThat(plan.getActions()).doesNotContainKey("handle");
    }

    /** {@code @Action} on a non-{@code static final} field is rejected at compile. */
    public static class AgentWithNonFinalActionField extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        private PythonFunction handle = PythonFunction.of("my_pkg.handlers", "handle_input");
    }

    @Test
    public void testNonStaticFinalActionFieldIsRejected() {
        assertThatThrownBy(() -> new AgentPlan(new AgentWithNonFinalActionField()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("handle")
                .hasMessageContaining("static final");
    }

    /** {@code @Action} on a field holding a non-descriptor value is rejected at compile. */
    public static class AgentWithNonDescriptorActionField extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        private static final String handle = "not a descriptor";
    }

    @Test
    public void testNonDescriptorActionFieldIsRejected() {
        assertThatThrownBy(() -> new AgentPlan(new AgentWithNonDescriptorActionField()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("handle")
                .hasMessageContaining("Function descriptor");
    }

    /** {@code @Action} on a field holding a null descriptor is rejected at compile. */
    public static class AgentWithNullActionField extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        private static final PythonFunction handle = null;
    }

    @Test
    public void testNullActionFieldIsRejected() {
        assertThatThrownBy(() -> new AgentPlan(new AgentWithNullActionField()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("handle")
                .hasMessageContaining("non-null");
    }

    /**
     * @Action declared on a parent agent class — must be rejected loudly, not silently dropped.
     */
    public abstract static class BaseAgentWithInheritedAction extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        public static void sharedAction(Event event, RunnerContext ctx) {
            throw new UnsupportedOperationException("test stub");
        }
    }

    public static class ConcreteAgentInheritingAction extends BaseAgentWithInheritedAction {}

    @Test
    public void testActionInheritedFromParentAgentClassIsRejected() {
        assertThatThrownBy(() -> new AgentPlan(new ConcreteAgentInheritingAction()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sharedAction")
                .hasMessageContaining("BaseAgentWithInheritedAction")
                .hasMessageContaining("Inherited @Action");
    }

    /** An {@code @Action} descriptor field on a parent class is rejected too. */
    public abstract static class BaseAgentWithInheritedActionField extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        protected static final PythonFunction sharedAction =
                PythonFunction.of("my_pkg.handlers", "handle_input");
    }

    public static class ConcreteAgentInheritingActionField
            extends BaseAgentWithInheritedActionField {}

    @Test
    public void testActionFieldInheritedFromParentAgentClassIsRejected() {
        assertThatThrownBy(() -> new AgentPlan(new ConcreteAgentInheritingActionField()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sharedAction")
                .hasMessageContaining("BaseAgentWithInheritedActionField")
                .hasMessageContaining("Inherited @Action");
    }

    /** Two members resolving to the same action name are rejected at compile. */
    public static class AgentWithDuplicateActionName extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Action(EventType.InputEvent)
        public static void handle(Event event, RunnerContext ctx) {
            // intentionally empty
        }

        @org.apache.flink.agenticstreams.api.annotation.Action(
                value = EventType.OutputEvent,
                name = "handle")
        private static final PythonFunction other =
                PythonFunction.of("my_pkg.handlers", "handle_input");
    }

    @Test
    public void testDuplicateActionNameIsRejected() {
        assertThatThrownBy(() -> new AgentPlan(new AgentWithDuplicateActionName()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate action name")
                .hasMessageContaining("handle");
    }

    @Test
    public void testAgentPlanResourceProviders() throws Exception {
        // Test that AgentPlan initializes resource providers correctly
        TestAgent agent = new TestAgent();
        AgentPlan agentPlan = new AgentPlan(agent);

        // Verify that resource providers map is initialized
        Map<ResourceType, Map<String, ResourceProvider>> resourceProviders =
                agentPlan.getResourceProviders();
        assertThat(resourceProviders).isNotNull();

        assertThat(resourceProviders).isEmpty();
    }

    @Test
    public void testAgentAddAction() throws Exception {
        // Construct agent plan from declare api.
        AgentPlan expectedPlan = new AgentPlan(new TestAgent());

        Agent agent = new Agent();
        Map<String, Object> config = Map.of("key", 123);
        agent.addAction(
                        new String[] {InputEvent.EVENT_TYPE},
                        TestAgent.class.getMethod(
                                "handleInputEvent", Event.class, RunnerContext.class))
                .addAction(
                        new String[] {TestEvent.EVENT_TYPE, OutputEvent.EVENT_TYPE},
                        TestAgent.class.getMethod(
                                "handleMultipleEvents", Event.class, RunnerContext.class),
                        config);
        AgentPlan actualPlan = new AgentPlan(agent);

        Assertions.assertEquals(expectedPlan.getActions().size(), actualPlan.getActions().size());

        Action expectedInputAction = expectedPlan.getActions().get("handleInputEvent");
        Action actualInputAction = actualPlan.getActions().get("handleInputEvent");
        Assertions.assertEquals(expectedInputAction.getName(), actualInputAction.getName());
        Assertions.assertEquals(expectedInputAction.getExec(), actualInputAction.getExec());
        Assertions.assertEquals(
                expectedInputAction.getTriggerConditions(),
                actualInputAction.getTriggerConditions());

        expectedInputAction = expectedPlan.getActions().get("handleMultipleEvents");
        actualInputAction = actualPlan.getActions().get("handleMultipleEvents");
        Assertions.assertEquals(expectedInputAction.getName(), actualInputAction.getName());
        Assertions.assertEquals(expectedInputAction.getExec(), actualInputAction.getExec());
        Assertions.assertEquals(
                expectedInputAction.getTriggerConditions(),
                actualInputAction.getTriggerConditions());
        Assertions.assertEquals(
                123, actualPlan.getActionConfigValue("handleMultipleEvents", "key"));
    }

    @Test
    public void testExtractResourceProvidersFromAgent() throws Exception {
        // Create an agent with resource annotations
        TestAgentWithResources agent = new TestAgentWithResources();
        AgentPlan agentPlan = new AgentPlan(agent);

        // Verify that resource providers were extracted correctly
        Map<ResourceType, Map<String, ResourceProvider>> resourceProviders =
                agentPlan.getResourceProviders();
        assertThat(resourceProviders).isNotNull();
        assertThat(resourceProviders).hasSize(2); // TOOL and CHAT_MODEL

        // Verify TOOL resource providers
        Map<String, ResourceProvider> toolProviders = resourceProviders.get(ResourceType.TOOL);
        assertThat(toolProviders).isNotNull();
        assertThat(toolProviders).containsOnlyKeys("myTool", "anotherTool");
        assertThat(toolProviders).containsKey("myTool");
        assertThat(toolProviders).containsKey("anotherTool");

        // Tool fields use JavaSerializableResourceProvider.
        ResourceProvider myToolProvider = toolProviders.get("myTool");
        assertThat(myToolProvider).isInstanceOf(JavaSerializableResourceProvider.class);
        assertThat(myToolProvider.getName()).isEqualTo("myTool");
        assertThat(myToolProvider.getType()).isEqualTo(ResourceType.TOOL);

        ResourceProvider anotherToolProvider = toolProviders.get("anotherTool");
        assertThat(anotherToolProvider).isInstanceOf(JavaSerializableResourceProvider.class);
        assertThat(anotherToolProvider.getName()).isEqualTo("anotherTool");
        assertThat(anotherToolProvider.getType()).isEqualTo(ResourceType.TOOL);

        // Verify CHAT_MODEL resource providers
        Map<String, ResourceProvider> chatModelProviders =
                resourceProviders.get(ResourceType.CHAT_MODEL);
        assertThat(chatModelProviders).isNotNull();
        assertThat(chatModelProviders).hasSize(2);
        assertThat(chatModelProviders).containsKey("chatModel");
        assertThat(chatModelProviders).containsKey("pythonChatModel");

        // Chat model setup methods use descriptor-based providers.
        ResourceProvider chatModelProvider = chatModelProviders.get("chatModel");
        assertThat(chatModelProvider).isInstanceOf(JavaResourceProvider.class);
        assertThat(chatModelProvider.getName()).isEqualTo("chatModel");
        assertThat(chatModelProvider.getType()).isEqualTo(ResourceType.CHAT_MODEL);

        ResourceDescriptor descriptor = ((JavaResourceProvider) chatModelProvider).getDescriptor();
        assertThat(descriptor.getClazz()).isEqualTo(ResourceName.ChatModel.OLLAMA_SETUP);
        assertThat(descriptor.getInitialArguments())
                .containsEntry("connection", "ollama")
                .containsEntry("model", "test-model");

        // Python descriptors still select PythonResourceProvider.
        ResourceProvider pythonChatModelProvider = chatModelProviders.get("pythonChatModel");
        assertThat(pythonChatModelProvider).isInstanceOf(PythonResourceProvider.class);
        assertThat(pythonChatModelProvider.getName()).isEqualTo("pythonChatModel");
        assertThat(pythonChatModelProvider.getType()).isEqualTo(ResourceType.CHAT_MODEL);
    }

    @Test
    public void testAddResourceRegistersEmbeddingModelProvider() throws Exception {
        Agent agent = new Agent();
        ResourceDescriptor descriptor =
                PythonResourceDescriptor.Builder.newBuilder("test.module.EmbeddingClazz").build();
        agent.addResource("myEmbedding", ResourceType.EMBEDDING_MODEL, descriptor);

        AgentPlan plan = new AgentPlan(agent);

        Map<String, ResourceProvider> providers =
                plan.getResourceProviders().get(ResourceType.EMBEDDING_MODEL);
        assertThat(providers).isNotNull();
        assertThat(providers).containsKey("myEmbedding");

        ResourceProvider provider = providers.get("myEmbedding");
        // Explicit Python language selects the provider without loading the target class.
        assertThat(provider).isInstanceOf(PythonResourceProvider.class);
        assertThat(provider.getName()).isEqualTo("myEmbedding");
        assertThat(provider.getType()).isEqualTo(ResourceType.EMBEDDING_MODEL);
    }

    @Test
    public void testAddPythonResourceDescriptorUsesPythonResourceProvider() throws Exception {
        Agent agent = new Agent();
        ResourceDescriptor descriptor =
                PythonResourceDescriptor.Builder.newBuilder("test.module.EmbeddingClazz").build();
        agent.addResource("myEmbedding", ResourceType.EMBEDDING_MODEL, descriptor);

        AgentPlan plan = new AgentPlan(agent);

        ResourceProvider provider =
                plan.getResourceProviders().get(ResourceType.EMBEDDING_MODEL).get("myEmbedding");
        assertThat(provider).isInstanceOf(PythonResourceProvider.class);
        assertThat(((PythonResourceProvider) provider).getDescriptor().getClazz())
                .isEqualTo("EmbeddingClazz");
    }

    @Test
    public void testAddResourceRegistersVectorStoreJavaProvider() throws Exception {
        Agent agent = new Agent();
        // A non-Python-wrapper class triggers JavaResourceProvider — String is fine for this
        // structural check; we never call provide() here.
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(String.class.getName()).build();
        agent.addResource("myVectorStore", ResourceType.VECTOR_STORE, descriptor);

        AgentPlan plan = new AgentPlan(agent);

        ResourceProvider provider =
                plan.getResourceProviders().get(ResourceType.VECTOR_STORE).get("myVectorStore");
        assertThat(provider).isInstanceOf(JavaResourceProvider.class);
        assertThat(provider.getType()).isEqualTo(ResourceType.VECTOR_STORE);
    }

    @Test
    public void testAddResourceRejectsNonDescriptorForUnsupportedType() {
        Agent agent = new Agent();
        // SerializableResource for EMBEDDING_MODEL is illegal — only PROMPT / TOOL / SKILLS accept
        // non-descriptors. The new code path must reject it with a clear message instead of CCE.
        agent.addResource(
                "badEmbedding", ResourceType.EMBEDDING_MODEL, new TestTool("badEmbedding"));

        Assertions.assertThrows(IllegalStateException.class, () -> new AgentPlan(agent));
    }

    /** Test agent with descriptor-based Python resource. */
    public static class TestAgentWithDescriptorPythonResource extends Agent {
        @ChatModelSetup
        public static ResourceDescriptor pythonChatModelByDescriptor() {
            return PythonResourceDescriptor.Builder.newBuilder("test.module.TestClazz").build();
        }
    }

    @Test
    public void testPythonResourceDescriptorUsesPythonResourceProvider() throws Exception {
        AgentPlan plan = new AgentPlan(new TestAgentWithDescriptorPythonResource());

        ResourceProvider provider =
                plan.getResourceProviders()
                        .get(ResourceType.CHAT_MODEL)
                        .get("pythonChatModelByDescriptor");
        assertThat(provider).isInstanceOf(PythonResourceProvider.class);
        assertThat(((PythonResourceProvider) provider).getDescriptor().getClazz())
                .isEqualTo("TestClazz");
    }

    /** Test agent declaring Python media and rerank resources. */
    public static class TestAgentWithMediaAndRerank extends Agent {
        @MediaModelConnection
        public static ResourceDescriptor mediaModelConnection() {
            return PythonResourceDescriptor.Builder.newBuilder(
                            ResourceName.MediaModel.Python.DASHSCOPE_CONNECTION)
                    .build();
        }

        @MediaModelSetup
        public static ResourceDescriptor javaPoster() {
            return ResourceDescriptor.Builder.newBuilder("com.example.CustomImageSetup")
                    .addInitialArgument("connection", "mediaModelConnection")
                    .addInitialArgument("model", "qwen-image-3.0")
                    .build();
        }

        @MediaModelSetup
        public static ResourceDescriptor pythonNarrator() {
            return PythonResourceDescriptor.Builder.newBuilder(
                            ResourceName.MediaModel.Python.DASHSCOPE_SPEECH_SYNTHESIS_SETUP)
                    .addInitialArgument("connection", "mediaModelConnection")
                    .addInitialArgument("model", "cosyvoice-v3-plus")
                    .build();
        }

        @RerankModelConnection
        public static ResourceDescriptor rerankConnection() {
            return PythonResourceDescriptor.Builder.newBuilder(
                            ResourceName.RerankModel.Python.DASHSCOPE_CONNECTION)
                    .build();
        }

        @RerankModelSetup
        public static ResourceDescriptor ranker() {
            return PythonResourceDescriptor.Builder.newBuilder(
                            ResourceName.RerankModel.Python.DASHSCOPE_SETUP)
                    .addInitialArgument("connection", "rerankConnection")
                    .addInitialArgument("model", "qwen3-rerank")
                    .build();
        }
    }

    @Test
    public void testMediaAndRerankAnnotationsUsePythonResourceProvider() throws Exception {
        Agent agent = new TestAgentWithMediaAndRerank();
        agent.addResource(
                "addedVideo",
                ResourceType.MEDIA_MODEL,
                ResourceDescriptor.Builder.newBuilder("com.example.CustomVideoSetup")
                        .addInitialArgument("connection", "mediaModelConnection")
                        .addInitialArgument("model", "wan2.7-i2v")
                        .build());
        AgentPlan plan = new AgentPlan(agent);

        ResourceProvider media =
                plan.getResourceProviders()
                        .get(ResourceType.MEDIA_MODEL_CONNECTION)
                        .get("mediaModelConnection");
        assertThat(media).isInstanceOf(PythonResourceProvider.class);
        assertThat(((PythonResourceProvider) media).getDescriptor().getClazz())
                .isEqualTo("DashScopeMediaModelConnection");

        ResourceProvider javaPoster =
                plan.getResourceProviders().get(ResourceType.MEDIA_MODEL).get("javaPoster");
        assertThat(javaPoster).isInstanceOf(JavaResourceProvider.class);
        assertThat(((JavaResourceProvider) javaPoster).getDescriptor().getClazz())
                .isEqualTo("com.example.CustomImageSetup");

        ResourceProvider addedVideo =
                plan.getResourceProviders().get(ResourceType.MEDIA_MODEL).get("addedVideo");
        assertThat(addedVideo).isInstanceOf(JavaResourceProvider.class);

        ResourceProvider pythonNarrator =
                plan.getResourceProviders().get(ResourceType.MEDIA_MODEL).get("pythonNarrator");
        assertThat(pythonNarrator).isInstanceOf(PythonResourceProvider.class);
        assertThat(((PythonResourceProvider) pythonNarrator).getDescriptor().getClazz())
                .isEqualTo("DashScopeSpeechSynthesisModelSetup");

        ResourceProvider rerankConnection =
                plan.getResourceProviders()
                        .get(ResourceType.RERANK_MODEL_CONNECTION)
                        .get("rerankConnection");
        assertThat(rerankConnection).isInstanceOf(PythonResourceProvider.class);
        assertThat(((PythonResourceProvider) rerankConnection).getDescriptor().getClazz())
                .isEqualTo("DashScopeRerankModelConnection");

        ResourceProvider rerank =
                plan.getResourceProviders().get(ResourceType.RERANK_MODEL).get("ranker");
        assertThat(rerank).isInstanceOf(PythonResourceProvider.class);
        assertThat(((PythonResourceProvider) rerank).getDescriptor().getClazz())
                .isEqualTo("DashScopeRerankModelSetup");
    }

    private static ResourceDescriptor mcpServerDescriptor() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.MCP_SERVER)
                .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                .addInitialArgument("timeout", Duration.ofSeconds(30))
                .build();
    }

    /** Test agent with automatic and explicit MCP server language selection. */
    public static class AgentWithMCPServers extends Agent {
        @MCPServer
        public static ResourceDescriptor automatic() {
            return mcpServerDescriptor();
        }

        @MCPServer(lang = "PyThOn")
        public static ResourceDescriptor pythonServer() {
            return mcpServerDescriptor();
        }
    }

    @Test
    public void testMCPServerLanguageSelection() throws Exception {
        AgentPlan plan = new AgentPlan(new AgentWithMCPServers());
        Map<String, ResourceProvider> servers =
                plan.getResourceProviders().get(ResourceType.MCP_SERVER);
        assertThat(servers.get("pythonServer")).isInstanceOf(PythonResourceProvider.class);
        assertThat(servers.get("automatic"))
                .isInstanceOf(
                        Runtime.version().feature() >= 17
                                ? JavaResourceProvider.class
                                : PythonResourceProvider.class);
    }

    public static class AgentWithJavaMCPServer extends Agent {
        @MCPServer(lang = "JAVA")
        public static ResourceDescriptor javaServer() {
            return mcpServerDescriptor();
        }
    }

    @Test
    public void testExplicitJavaMCPServerRequiresJava17() throws Exception {
        Agent agent = new AgentWithJavaMCPServer();
        if (Runtime.version().feature() < 17) {
            assertThatThrownBy(() -> new AgentPlan(agent))
                    .isInstanceOf(UnsupportedOperationException.class);
        } else {
            AgentPlan plan = new AgentPlan(agent);
            assertThat(plan.getResourceProviders().get(ResourceType.MCP_SERVER).get("javaServer"))
                    .isInstanceOf(JavaResourceProvider.class);
        }
    }

    public static class AgentWithInvalidMCPServerLanguage extends Agent {
        @MCPServer(lang = "jvaa")
        public static ResourceDescriptor invalidServer() {
            throw new AssertionError("Invalid language must be rejected before invocation");
        }
    }

    @Test
    public void testRejectsInvalidMCPServerLanguage() {
        assertThatThrownBy(() -> new AgentPlan(new AgentWithInvalidMCPServerLanguage()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContainingAll("invalidServer", "jvaa", "auto", "java", "python");
    }

    @Test
    public void testYamlPythonMCPServerUsesPythonResourceProvider(@TempDir Path tmp)
            throws Exception {
        Path file = tmp.resolve("mcp.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    mcp_servers:\n"
                        + "      - name: yamlMcpServer\n"
                        + "        clazz: mcp\n"
                        + "        type: python\n"
                        + "        endpoint: http://127.0.0.1:8000/mcp\n");
        Agent agent = YamlLoader.buildAgents(file).getAgents().get("a");

        AgentPlan plan = new AgentPlan(agent);

        ResourceProvider provider =
                plan.getResourceProviders().get(ResourceType.MCP_SERVER).get("yamlMcpServer");
        assertThat(provider).isInstanceOf(PythonResourceProvider.class);
        assertThat(((PythonResourceProvider) provider).getDescriptor().getModule())
                .isEqualTo("flink_agentic_streams.integrations.mcp.mcp");
        assertThat(((PythonResourceProvider) provider).getDescriptor().getClazz())
                .isEqualTo("MCPServer");
    }

    @Test
    public void testYamlJavaMCPServerUsesJavaResourceProvider(@TempDir Path tmp) throws Exception {
        assumeTrue(
                Runtime.version().feature() >= 17, "the built-in Java MCP server requires JDK 17+");
        Path file = tmp.resolve("mcp-java.yaml");
        Files.writeString(
                file,
                "agents:\n"
                        + "  - name: a\n"
                        + "    mcp_servers:\n"
                        + "      - name: yamlJavaMcpServer\n"
                        + "        clazz: mcp\n"
                        + "        type: java\n"
                        + "        endpoint: http://127.0.0.1:8000/mcp\n");
        Agent agent = YamlLoader.buildAgents(file).getAgents().get("a");

        AgentPlan plan = new AgentPlan(agent);

        ResourceProvider provider =
                plan.getResourceProviders().get(ResourceType.MCP_SERVER).get("yamlJavaMcpServer");
        assertThat(provider).isInstanceOf(JavaResourceProvider.class);
        assertThat(((JavaResourceProvider) provider).getDescriptor().getClazz())
                .isEqualTo("org.apache.flink.agenticstreams.integrations.mcp.MCPServer");
    }

    /** Test agent declaring the built-in MCP server the way existing user code does. */
    public static class TestAgentWithPlaceholderMCPServer extends Agent {
        @MCPServer
        public static ResourceDescriptor testMcpServer() {
            return ResourceDescriptor.Builder.newBuilder(ResourceName.MCP_SERVER)
                    .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                    .build();
        }
    }

    @Test
    public void testAnnotationPlaceholderResolvesToBuiltInJavaMCPServer() throws Exception {
        assumeTrue(
                Runtime.version().feature() >= 17, "the built-in Java MCP server requires JDK 17+");
        AgentPlan plan = new AgentPlan(new TestAgentWithPlaceholderMCPServer());

        // The annotation defaults to lang = "auto", so the placeholder the declaration named is
        // resolved to the implementation the plan chose for this JDK.
        ResourceProvider provider =
                plan.getResourceProviders().get(ResourceType.MCP_SERVER).get("testMcpServer");
        assertThat(provider).isInstanceOf(JavaResourceProvider.class);
        assertThat(((JavaResourceProvider) provider).getDescriptor().getClazz())
                .isEqualTo("org.apache.flink.agenticstreams.integrations.mcp.MCPServer");
    }

    @Test
    public void testAddResourcePlaceholderMCPServerIsCarried() throws Exception {
        assumeTrue(
                Runtime.version().feature() >= 17, "the built-in Java MCP server requires JDK 17+");
        Agent agent = new Agent();
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(ResourceName.MCP_SERVER)
                        .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                        .build();
        agent.addResource("addedMcpServer", ResourceType.MCP_SERVER, descriptor);

        AgentPlan plan = new AgentPlan(agent);

        // A provider loads the class the descriptor names, so the plan resolves the placeholder
        // before it creates one.
        ResourceProvider provider =
                plan.getResourceProviders().get(ResourceType.MCP_SERVER).get("addedMcpServer");
        assertThat(provider).isInstanceOf(JavaResourceProvider.class);
        assertThat(((JavaResourceProvider) provider).getDescriptor().getClazz())
                .isEqualTo("org.apache.flink.agenticstreams.integrations.mcp.MCPServer");
    }

    @Test
    public void testAddResourcePlaceholderMCPServerKeepsTheJdkGuard() {
        assumeTrue(
                Runtime.version().feature() < 17,
                "the built-in Java MCP server guard only rejects below JDK 17");
        Agent agent = new Agent();
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(ResourceName.MCP_SERVER)
                        .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                        .build();
        agent.addResource("addedMcpServer", ResourceType.MCP_SERVER, descriptor);

        // The placeholder names the built-in server, so it carries the same JDK requirement as
        // a declaration that spelled the implementation out.
        assertThatThrownBy(() -> new AgentPlan(agent))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("Java version is less than 17");
    }
}
