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

package org.apache.flink.agenticstreams.runtime.subagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.TestingChatSetup;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.tools.AsyncTool;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.resource.ResourceContextImpl;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Covers how a setup declares its {@code AGENT} resources to a chat model. */
class BaseChatModelSetupSubagentTest {

    private static final String CUSTOM_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, Resource> store = new HashMap<>();

    /**
     * AGENT-type overrides, so one name can hold a tool and a sub-agent at the same time; an AGENT
     * lookup falls back to {@link #store} when there is no override.
     */
    private final Map<String, Resource> agentStore = new HashMap<>();

    private final StubConnection connection =
            new StubConnection(new ResourceDescriptor("X", Map.of()), null);

    private final ResourceContext resourceContext =
            new ResourceContextImpl(
                    (name, type) -> {
                        Resource resource =
                                type == ResourceType.AGENT
                                        ? agentStore.getOrDefault(name, store.get(name))
                                        : store.get(name);
                        if (resource == null) {
                            throw new IllegalArgumentException("No such resource: " + name);
                        }
                        return resource;
                    },
                    Thread.currentThread().getContextClassLoader(),
                    () -> null,
                    new AgentConfiguration()) {
                @Override
                public Tool getSubagentTool(String name) throws Exception {
                    return SubagentTool.of(name, getResource(name, ResourceType.AGENT), this);
                }

                @Override
                public String generateAvailableSkillsPrompt(List<String> skillNames) {
                    return "<available_skills>" + skillNames + "</available_skills>";
                }

                @Override
                public List<String> getSkillDirs(List<String> skillNames) {
                    return List.of();
                }
            };

    private static class StubChatSetup extends TestingChatSetup {
        StubChatSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
        }

        @Override
        public Map<String, Object> getParameters() {
            return new HashMap<>();
        }
    }

    private static class StubConnection extends BaseChatModelConnection {
        List<ChatMessage> capturedMessages;
        List<Tool> capturedTools;

        StubConnection(ResourceDescriptor d, ResourceContext c) {
            super(d, c);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
            this.capturedMessages = new ArrayList<>(messages);
            this.capturedTools = new ArrayList<>(tools);
            return new ChatResult(ChatMessage.assistant(List.of(new TextBlock("ok"))));
        }
    }

    private static class StubTool extends Tool {
        StubTool(String name) {
            super(new ToolMetadata(name, "stub", "{}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return ToolResponse.text("");
        }
    }

    /** Metadata-carrying sub-agent double: declaring it is all these tests exercise. */
    private static class StubSubagentSetup extends SubagentSetup {

        private static final long serialVersionUID = 1L;

        StubSubagentSetup(String description) {
            this(description, null);
        }

        StubSubagentSetup(String description, String inputSchema) {
            this(metadataDescriptor(StubSubagentSetup.class, description, inputSchema), null);
        }

        StubSubagentSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
        }

        /**
         * Builds the metadata-only descriptor naming {@code concreteClass}, so a subclass that adds
         * no configuration of its own still carries a descriptor naming its own concrete type.
         */
        static ResourceDescriptor metadataDescriptor(
                Class<?> concreteClass, String description, String inputSchema) {
            ResourceDescriptor.Builder builder =
                    ResourceDescriptor.Builder.newBuilder(concreteClass.getName())
                            .addInitialArgument(FIELD_DESCRIPTION, description);
            if (inputSchema != null) {
                builder.addInitialArgument(FIELD_INPUT_SCHEMA, inputSchema);
            }
            return builder.build();
        }
    }

    /** Types its arguments, so the schema it is declared with is derived rather than written. */
    private static class TypedStubSubagentSetup extends StubSubagentSetup {

        private static final long serialVersionUID = 1L;

        TypedStubSubagentSetup(String description) {
            super(metadataDescriptor(TypedStubSubagentSetup.class, description, null), null);
        }

        @Override
        public Class<?> getInputType() {
            return Review.class;
        }
    }

    /** The arguments of {@link TypedStubSubagentSetup}. */
    public static class Review {
        private String path;

        public String getPath() {
            return path;
        }
    }

    private StubChatSetup setupWith(Map<String, Object> extraArgs) {
        store.put("conn", connection);
        Map<String, Object> args = new HashMap<>();
        args.put("connection", "conn");
        args.putAll(extraArgs);
        return new StubChatSetup(new ResourceDescriptor("X", args), resourceContext);
    }

    @Test
    void toolLookupUsesTheSameScopedFactoryAsModelBinding() throws Exception {
        try (ResourceCache parent = new ResourceCache(Map.of());
                ResourceCache child =
                        new ResourceCache(
                                Map.of(), Thread.currentThread().getContextClassLoader(), parent)) {
            parent.put(
                    "reviewer",
                    ResourceType.AGENT,
                    new StubSubagentSetup("Parent reviewer.", CUSTOM_SCHEMA));
            child.put(
                    "reviewer",
                    ResourceType.AGENT,
                    new StubSubagentSetup("Child reviewer.", CUSTOM_SCHEMA));
            StubTool ordinary = new StubTool("reviewer");
            child.put("reviewer", ResourceType.TOOL, ordinary);

            Tool resolved = (Tool) child.getResource("_subagent_reviewer", ResourceType.TOOL);
            Tool bound = child.getResourceContext().getSubagentTool("reviewer");

            assertThat(resolved).isInstanceOf(AsyncTool.class);
            assertThat(resolved.getResourceContext()).isSameAs(child.getResourceContext());
            assertThat(resolved.getDescription()).isEqualTo("Child reviewer. This is subagent.");
            assertThat(bound.getDescription()).isEqualTo(resolved.getDescription());
            assertThat(child.getResource("reviewer", ResourceType.TOOL)).isSameAs(ordinary);
            assertThat(child.hasResource("_subagent_reviewer", ResourceType.TOOL)).isTrue();
        }
    }

    @Test
    void toolLookupCanUseAnInheritedSubagent() throws Exception {
        try (ResourceCache parent = new ResourceCache(Map.of());
                ResourceCache child =
                        new ResourceCache(
                                Map.of(), Thread.currentThread().getContextClassLoader(), parent)) {
            parent.put(
                    "reviewer",
                    ResourceType.AGENT,
                    new StubSubagentSetup("Parent reviewer.", CUSTOM_SCHEMA));

            Tool tool = (Tool) child.getResource("_subagent_reviewer", ResourceType.TOOL);

            assertThat(tool.getDescription()).isEqualTo("Parent reviewer. This is subagent.");
            assertThat(tool.getResourceContext()).isSameAs(child.getResourceContext());
            assertThat(child.hasResource("_subagent_reviewer", ResourceType.TOOL)).isTrue();
        }
    }

    @Test
    void declaredSubagentsReachTheModelAsCallablesAfterTheTools() throws Exception {
        store.put("lookup", new StubTool("lookup"));
        store.put("reviewer", new StubSubagentSetup("Reviews a file.", CUSTOM_SCHEMA));
        StubChatSetup setup =
                setupWith(Map.of("tools", List.of("lookup"), "subagents", List.of("reviewer")));

        setup.open();
        setup.chat(ChatRequest.builder().messages(new ArrayList<>()).build());

        assertThat(connection.capturedTools).hasSize(2);
        assertThat(connection.capturedTools.get(0).getMetadata().getName()).isEqualTo("lookup");
        ToolMetadata delegated = connection.capturedTools.get(1).getMetadata();
        assertThat(delegated.getName()).isEqualTo("_subagent_reviewer");
        assertThat(delegated.getDescription()).isEqualTo("Reviews a file. This is subagent.");
        assertThat(delegated.getInputSchema()).isEqualTo(CUSTOM_SCHEMA);
    }

    @Test
    void anUndescribedSubagentIsStillDelegable() throws Exception {
        store.put("reviewer", new StubSubagentSetup("", CUSTOM_SCHEMA));
        StubChatSetup setup = setupWith(Map.of("subagents", List.of("reviewer")));

        setup.open();

        assertThat(setup.getTools().get(0).getMetadata().getName()).isEqualTo("_subagent_reviewer");
        assertThat(setup.getToolNames()).containsExactly("_subagent_reviewer");
        assertThat(setup.getTools().get(0).getMetadata().getDescription())
                .isEqualTo("Delegate a standalone task to sub-agent reviewer This is subagent.");
        assertThat(setup.getTools().get(0).getMetadata().getInputSchema()).isEqualTo(CUSTOM_SCHEMA);
    }

    @Test
    void aSubagentThatTypesItsArgumentsIsDeclaredWithTheDerivedSchema() throws Exception {
        store.put("reviewer", new TypedStubSubagentSetup("Reviews a file."));
        StubChatSetup setup = setupWith(Map.of("subagents", List.of("reviewer")));

        setup.open();

        String declared = setup.getTools().get(0).getMetadata().getInputSchema();
        JsonNode schema = MAPPER.readTree(declared);
        assertThat(schema.path("type").asText()).isEqualTo("object");
        assertThat(schema.path("properties").path("path").path("type").asText())
                .isEqualTo("string");
    }

    /**
     * A sub-agent that states no shape for its arguments leaves the model nothing to build a call
     * from, so it is rejected at setup time rather than declared as a callable it could only
     * misuse.
     */
    @Test
    void aSubagentThatStatesNoInputShapeIsRejectedAtSetup() {
        store.put("reviewer", new StubSubagentSetup("Reviews a file."));
        StubChatSetup setup = setupWith(Map.of("subagents", List.of("reviewer")));

        assertThatThrownBy(setup::open)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("declares neither an input schema nor an input type");
    }

    /** A shapeless sub-agent fails the whole setup: a usable sibling does not excuse it. */
    @Test
    void aSubagentWithoutAnInputShapeFailsTheWholeSetup() {
        store.put("opaque", new StubSubagentSetup("Reviews a file."));
        store.put("coder", new StubSubagentSetup("Writes a patch.", CUSTOM_SCHEMA));
        StubChatSetup setup = setupWith(Map.of("subagents", List.of("opaque", "coder")));

        assertThatThrownBy(setup::open)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Sub-agent opaque");
    }

    /** The reserved prefix keeps the two namespaces apart, so one name may serve both. */
    @Test
    void aToolAndASubagentMayShareAName() throws Exception {
        store.put("reviewer", new StubTool("reviewer"));
        agentStore.put("reviewer", new StubSubagentSetup("Reviews a file.", CUSTOM_SCHEMA));
        StubChatSetup setup =
                setupWith(Map.of("tools", List.of("reviewer"), "subagents", List.of("reviewer")));

        setup.open();

        assertThat(setup.getTools()).hasSize(2);
        assertThat(setup.getTools().get(0).getMetadata().getName()).isEqualTo("reviewer");
        assertThat(setup.getTools().get(1).getMetadata().getName()).isEqualTo("_subagent_reviewer");
    }

    @Test
    void aRepeatedToolNameIsRejected() {
        store.put("lookup", new StubTool("lookup"));
        StubChatSetup setup = setupWith(Map.of("tools", List.of("lookup", "lookup")));

        assertThatThrownBy(setup::open)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate callable name: lookup");
    }

    @Test
    void aRepeatedSubagentNameIsRejected() {
        store.put("reviewer", new StubSubagentSetup("Reviews a file.", CUSTOM_SCHEMA));
        StubChatSetup setup = setupWith(Map.of("subagents", List.of("reviewer", "reviewer")));

        assertThatThrownBy(setup::open)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Duplicate callable name: _subagent_reviewer");
    }

    /**
     * A sub-agent owned by the other language resolves to a bridge handle with no schema on it, so
     * declaring it must fail loudly rather than leave the model with a callable it cannot call.
     */
    @Test
    void aSubagentWithoutASetupIsRejected() {
        store.put("reviewer", new StubTool("reviewer"));
        StubChatSetup setup = setupWith(Map.of("subagents", List.of("reviewer")));

        assertThatThrownBy(setup::open)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must resolve to a SubagentSetup");
    }

    @Test
    void toolNamesIncludeSubagentsWithoutChangingConfiguredTools() throws Exception {
        store.put("lookup", new StubTool("lookup"));
        store.put("reviewer", new StubSubagentSetup("Reviews a file.", CUSTOM_SCHEMA));
        List<String> configuredTools = List.of("lookup");
        StubChatSetup setup =
                setupWith(Map.of("tools", configuredTools, "subagents", List.of("reviewer")));

        setup.open();

        assertThat(setup.getTools()).hasSize(2);
        assertThat(setup.getToolNames()).containsExactly("lookup", "_subagent_reviewer");
        assertThat(configuredTools).containsExactly("lookup");
    }

    /** Delegation is offered through the callables alone: no listing message is injected. */
    @Test
    void declaredSubagentsInjectNoListingMessage() throws Exception {
        store.put("reviewer", new StubSubagentSetup("Reviews a file.", CUSTOM_SCHEMA));
        store.put("coder", new StubSubagentSetup("Writes a patch.", CUSTOM_SCHEMA));
        StubChatSetup setup = setupWith(Map.of("subagents", List.of("reviewer", "coder")));
        setup.open();

        setup.chat(
                ChatRequest.builder()
                        .messages(
                                new ArrayList<>(
                                        List.of(
                                                new ChatMessage(
                                                        MessageRole.SYSTEM, "You are helpful."),
                                                new ChatMessage(MessageRole.USER, "review it"))))
                        .build());

        assertThat(connection.capturedMessages).hasSize(2);
        assertThat(connection.capturedMessages.get(0).getText()).isEqualTo("You are helpful.");
        assertThat(connection.capturedTools).hasSize(2);
    }

    @Test
    void onlyTheSkillListingIsInjectedWhenSubagentsAreDeclared() throws Exception {
        store.put("reviewer", new StubSubagentSetup("Reviews a file.", CUSTOM_SCHEMA));
        store.put("load_skill", new StubTool("load_skill"));
        store.put("bash", new StubTool("bash"));
        StubChatSetup setup =
                setupWith(
                        Map.of(
                                "subagents", List.of("reviewer"),
                                "skills", List.of("github")));
        setup.open();

        setup.chat(
                ChatRequest.builder()
                        .messages(
                                new ArrayList<>(
                                        List.of(new ChatMessage(MessageRole.USER, "review it"))))
                        .build());

        assertThat(connection.capturedMessages).hasSize(2);
        assertThat(connection.capturedMessages.get(0).getText()).startsWith("<available_skills>");
        assertThat(connection.capturedMessages.get(1).getText()).isEqualTo("review it");
    }

    @Test
    void aSetupWithoutSubagentsInjectsNothing() throws Exception {
        StubChatSetup setup = setupWith(Map.of());
        setup.open();

        setup.chat(
                ChatRequest.builder()
                        .messages(new ArrayList<>(List.of(new ChatMessage(MessageRole.USER, "hi"))))
                        .build());

        assertThat(connection.capturedMessages).hasSize(1);
        assertThat(connection.capturedTools).isEmpty();
    }
}
