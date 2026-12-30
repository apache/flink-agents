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

package org.apache.flink.agenticstreams.api.chat.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BaseChatModelSetupSkillsTest {

    /** Name of the plan layer's built-in bash tool, which this module can't reference. */
    private static final String BASH_TOOL = "bash";

    /** Stub chat model setup that exposes a configurable parameters map. */
    private static class StubChatSetup extends TestingChatSetup {
        public StubChatSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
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
        public StubTool(String name) {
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

    @Test
    void openInjectsSkillToolsAndDiscoveryPrompt() throws Exception {
        Map<String, Resource> store = new HashMap<>();
        StubConnection connection = new StubConnection(new ResourceDescriptor("X", Map.of()), null);
        Tool loadSkillTool = new StubTool(Skills.LOAD_SKILL_TOOL);
        Tool bashTool = new StubTool(BASH_TOOL);
        store.put("conn", connection);
        store.put(Skills.LOAD_SKILL_TOOL, loadSkillTool);
        store.put(BASH_TOOL, bashTool);
        ResourceContext ctx =
                new ResourceContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) {
                        return store.get(name);
                    }

                    @Override
                    public Tool getSubagentTool(String subagentName) {
                        throw new UnsupportedOperationException(
                                "Subagent tools are not used in this test.");
                    }

                    @Override
                    public String generateAvailableSkillsPrompt(List<String> skillNames) {
                        return "<available_skills>\n<skill>\n<name>"
                                + skillNames.get(0)
                                + "</name>\n</skill>\n</available_skills>";
                    }

                    @Override
                    public List<String> getSkillDirs(List<String> skillNames) {
                        return List.of();
                    }
                };

        Map<String, Object> args = new HashMap<>();
        args.put("connection", "conn");
        args.put("skills", Arrays.asList("github"));
        List<String> configuredTools = List.of("lookup");
        store.put("lookup", new StubTool("lookup"));
        args.put("tools", configuredTools);
        ResourceDescriptor descriptor = new ResourceDescriptor("X", args);

        StubChatSetup setup = new StubChatSetup(descriptor, ctx);
        setup.open();

        assertNotNull(setup.getSkillDiscoveryPrompt());
        assertTrue(setup.getSkillDiscoveryPrompt().contains("<available_skills>"));
        assertTrue(setup.getToolNames().contains(Skills.LOAD_SKILL_TOOL));
        assertEquals(List.of("lookup", Skills.LOAD_SKILL_TOOL), setup.getToolNames());
        assertEquals(List.of("lookup"), configuredTools);
    }

    @Test
    void chatInjectsSkillPromptAfterFirstSystemMessage() throws Exception {
        Map<String, Resource> store = new HashMap<>();
        StubConnection connection = new StubConnection(new ResourceDescriptor("X", Map.of()), null);
        store.put("conn", connection);
        store.put(Skills.LOAD_SKILL_TOOL, new StubTool(Skills.LOAD_SKILL_TOOL));
        store.put(BASH_TOOL, new StubTool(BASH_TOOL));
        ResourceContext ctx =
                new ResourceContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) {
                        return store.get(name);
                    }

                    @Override
                    public Tool getSubagentTool(String subagentName) {
                        throw new UnsupportedOperationException(
                                "Subagent tools are not used in this test.");
                    }

                    @Override
                    public String generateAvailableSkillsPrompt(List<String> skillNames) {
                        return "<available_skills>marker</available_skills>";
                    }

                    @Override
                    public List<String> getSkillDirs(List<String> skillNames) {
                        return List.of();
                    }
                };
        Map<String, Object> args = new HashMap<>();
        args.put("connection", "conn");
        args.put("skills", Arrays.asList("github"));
        StubChatSetup setup = new StubChatSetup(new ResourceDescriptor("X", args), ctx);
        setup.open();

        List<ChatMessage> input =
                Arrays.asList(
                        new ChatMessage(MessageRole.SYSTEM, "you are an agent"),
                        new ChatMessage(MessageRole.USER, "hi"));
        setup.chat(ChatRequest.builder().messages(input).build());

        // Expected: SYSTEM, SYSTEM(skill_prompt), USER
        assertEquals(3, connection.capturedMessages.size());
        assertEquals(MessageRole.SYSTEM, connection.capturedMessages.get(0).getRole());
        assertEquals("you are an agent", connection.capturedMessages.get(0).getText());
        assertEquals(MessageRole.SYSTEM, connection.capturedMessages.get(1).getRole());
        assertTrue(connection.capturedMessages.get(1).getText().contains("<available_skills>"));
        assertEquals(MessageRole.USER, connection.capturedMessages.get(2).getRole());
    }

    @Test
    void openResolvesSkillsSourcesMarkerAfterJsonRoundTrip() throws Exception {
        // The skills_sources marker is declared as a List<SkillSourceSpec> but travels inside
        // ResourceDescriptor's Map<String, Object>. An AgentPlan Java-serialization round trip
        // re-reads the descriptor through Jackson, erasing the element type into plain maps, so
        // the read point must re-type the marker instead of blindly casting the list.
        ObjectMapper mapper = new ObjectMapper();
        List<SkillSourceSpec> declared =
                List.of(new SkillSourceSpec("local", Map.of("path", "/tmp/skills")));
        Object roundTripped = mapper.readValue(mapper.writeValueAsString(declared), Object.class);

        Map<String, Resource> store = new HashMap<>();
        StubConnection connection = new StubConnection(new ResourceDescriptor("X", Map.of()), null);
        store.put("conn", connection);
        store.put(Skills.LOAD_SKILL_TOOL, new StubTool(Skills.LOAD_SKILL_TOOL));
        store.put(BASH_TOOL, new StubTool(BASH_TOOL));

        List<SkillSourceSpec> resolvedFrom = new ArrayList<>();
        ResourceContext ctx =
                new ResourceContext() {
                    @Override
                    public Resource getResource(String name, ResourceType type) {
                        return store.get(name);
                    }

                    @Override
                    public Tool getSubagentTool(String subagentName) {
                        throw new UnsupportedOperationException(
                                "Subagent tools are not used in this test.");
                    }

                    @Override
                    public String generateAvailableSkillsPrompt(List<String> skillNames) {
                        return "<available_skills>marker</available_skills>";
                    }

                    @Override
                    public List<String> getSkillDirs(List<String> skillNames) {
                        return List.of();
                    }

                    @Override
                    public List<String> resolveSkillNamesForSources(List<SkillSourceSpec> sources) {
                        // Iterate with the declared element type, exactly as
                        // SkillManager.getSkillNamesForSources does, so an untyped marker
                        // surfaces as the same ClassCastException production would see.
                        for (SkillSourceSpec source : sources) {
                            resolvedFrom.add(source);
                        }
                        return List.of("math-calculator");
                    }
                };

        Map<String, Object> args = new HashMap<>();
        args.put("connection", "conn");
        args.put("skills", List.of("explicit-skill"));
        args.put("skills_sources", roundTripped);

        StubChatSetup setup = new StubChatSetup(new ResourceDescriptor("X", args), ctx);
        setup.open();

        // The marker reached the resolver as real SkillSourceSpec entries, not maps.
        assertEquals(
                List.of(new SkillSourceSpec("local", Map.of("path", "/tmp/skills"))), resolvedFrom);
        // Explicit names come first, resolved names are appended.
        assertEquals(List.of("explicit-skill", "math-calculator"), setup.getSkills());
    }
}
