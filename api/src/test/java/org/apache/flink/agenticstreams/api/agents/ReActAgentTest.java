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

package org.apache.flink.agenticstreams.api.agents;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ReActAgentTest {
    @Test
    void builderConfiguresBudgetAndOptionalArgumentsWithoutAmbiguousNulls() {
        var budget = ReActLoopBudget.builder().maxTurns(2).build();
        var agent =
                ReActAgent.builder(chatModelDescriptor())
                        .prompt(Prompt.fromText("Task: {input}"))
                        .outputSchema(WithCount.class)
                        .skillNames(null)
                        .skills(null)
                        .budget(budget)
                        .build();
        assertThat(agent.getActions().get("startAction").f2)
                .containsEntry("budget", budget)
                .containsEntry("has_user_prompt", true)
                .containsEntry("output_schema", WithCount.class);
        assertThat(
                        ReActAgent.builder(chatModelDescriptor())
                                .build()
                                .getActions()
                                .get("startAction")
                                .f2)
                .isEmpty();
        assertThatThrownBy(() -> ReActAgent.builder(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("chatModel");
    }

    @Test
    void builderCombinesSkillNamesAndSourcesWithoutChangingTheDescriptor() {
        var model = descriptor(Map.of("skills", List.of("a")));
        var names = new ArrayList<>(List.of("b"));
        var skills = Skills.fromLocalDir("/tmp/builder-skills");
        var builder = ReActAgent.builder(model).skillNames(names).skills(skills);
        names.add("not-copied");
        var agent = builder.build();
        var configured =
                (ResourceDescriptor)
                        agent.getResources()
                                .get(ResourceType.CHAT_MODEL)
                                .get("_default_chat_model");
        assertThat(configured.getInitialArguments().get("skills")).isEqualTo(List.of("a", "b"));
        assertThat(model.getInitialArguments().get("skills")).isEqualTo(List.of("a"));
        assertThat(configured.getInitialArguments().get("skills_sources"))
                .isEqualTo(skills.getSources());
        assertThat(agent.getResources().get(ResourceType.SKILLS).get("_react_agent_skills"))
                .isSameAs(skills);
    }

    @Test
    public void testOutputSchemaSerialization() throws JsonProcessingException {
        ObjectMapper mapper = new ObjectMapper();
        RowTypeInfo typeInfo =
                new RowTypeInfo(
                        new TypeInformation[] {
                            BasicTypeInfo.INT_TYPE_INFO, BasicTypeInfo.STRING_TYPE_INFO
                        },
                        new String[] {"a", "b"});
        OutputSchema schema = new OutputSchema(typeInfo);
        String json = mapper.writeValueAsString(schema);
        OutputSchema deserialized = mapper.readValue(json, OutputSchema.class);
        Assertions.assertEquals(typeInfo, deserialized.getSchema());
    }

    @Test
    void reusingBuilderDoesNotChangeAnExistingAgent() {
        var budget = ReActLoopBudget.builder().maxTurns(2).build();
        var builder =
                ReActAgent.builder(chatModelDescriptor())
                        .prompt(Prompt.fromText("First: {input}"))
                        .outputSchema(WithCount.class)
                        .skillNames(List.of("first"))
                        .budget(budget);
        var first = builder.build();
        var second =
                builder.prompt(null)
                        .outputSchema(null)
                        .skillNames(List.of("second"))
                        .budget(null)
                        .build();

        assertThat(first.getActions().get("startAction").f2)
                .containsEntry("budget", budget)
                .containsEntry("has_user_prompt", true)
                .containsEntry("output_schema", WithCount.class);
        assertThat(second.getActions().get("startAction").f2).isEmpty();
        assertThat(chatModelOf(first).<List<String>>getArgument("skills")).containsExactly("first");
        assertThat(chatModelOf(second).<List<String>>getArgument("skills"))
                .containsExactly("second");
    }

    @Test
    @DisplayName("An agent built on a schema Jackson cannot render reports it with the cause kept")
    public void testAgentRejectsSchemaThatCannotRender() {
        assertThatThrownBy(() -> agentWithSchema(FieldLess.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("FieldLess")
                .hasMessageContaining("cannot be rendered as a JSON Schema")
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("An agent built on a self-referential schema reports the self-reference")
    public void testAgentRejectsSelfReferentialSchema() {
        assertThatThrownBy(() -> agentWithSchema(SelfReferential.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SelfReferential")
                .hasMessageContaining("self-referential")
                .hasCauseInstanceOf(StackOverflowError.class);
    }

    @Test
    @DisplayName("Keep members with no properties in the rendered schema")
    public void testAgentAcceptsSchemaWithFieldLessMember() {
        assertThat(OutputSchemaRenderer.render(WithCallback.class))
                .contains("\"count\":{\"type\":\"integer\"}")
                .contains("\"callback\":{\"type\":\"object\",\"properties\":{}}");
    }

    @Test
    @DisplayName("An output schema of neither supported kind reports the type it received")
    public void testUnsupportedOutputSchemaTypeReportsTheType() {
        assertThatThrownBy(() -> agentWithSchema("not-a-schema"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("java.lang.String")
                .hasMessageContaining("must be a RowTypeInfo or a Pojo class");
    }

    @Test
    @DisplayName("Constructor skills alone become the chat model's skills")
    public void testConstructorOnlySkills() {
        ResourceDescriptor chatModel = descriptor(Map.of("model", "qwen3:8b"));

        ResourceDescriptor actual = chatModelOf(agentWithSkills(chatModel, List.of("a", "b")));

        assertThat(actual.<List<String>>getArgument("skills")).containsExactly("a", "b");
        assertThat(actual.<String>getArgument("model")).isEqualTo("qwen3:8b");
    }

    @Test
    @DisplayName("Without builder skills the descriptor is used exactly as given")
    public void testDescriptorOnlySkills() {
        ResourceDescriptor chatModel = descriptor(Map.of("skills", List.of("a")));

        assertThat(chatModelOf(agentWithSkills(chatModel, null))).isSameAs(chatModel);
        assertThat(chatModelOf(ReActAgent.builder(chatModel).build())).isSameAs(chatModel);
    }

    @Test
    @DisplayName("An empty skills list adds nothing, so skills stay disabled")
    public void testEmptyConstructorSkillsAddNothing() {
        ResourceDescriptor chatModel = descriptor(Map.of("model", "qwen3:8b"));

        ResourceDescriptor actual = chatModelOf(agentWithSkills(chatModel, List.of()));

        assertThat(actual).isSameAs(chatModel);
        assertThat(actual.getInitialArguments()).doesNotContainKey("skills");
    }

    @Test
    @DisplayName("Descriptor skills come first, then builder skills, each name kept once")
    public void testCombinedSkillsAreOrderedAndDeduplicated() {
        ResourceDescriptor chatModel = descriptor(Map.of("skills", List.of("a", "b")));

        ResourceDescriptor actual =
                chatModelOf(agentWithSkills(chatModel, List.of("b", "c", "a", "c")));

        assertThat(actual.<List<String>>getArgument("skills")).containsExactly("a", "b", "c");
        assertThat(chatModel.<List<String>>getArgument("skills")).containsExactly("a", "b");
    }

    @Test
    @DisplayName("Agents sharing one descriptor each get only their own builder skills")
    public void testDescriptorSharedAcrossAgentsStaysIndependent() {
        // Writable collections, as a caller typically builds them, so a merge done in place would
        // show up as one agent's skills leaking into the other instead of an immutable-write error.
        ResourceDescriptor chatModel =
                new ResourceDescriptor(
                        "com.example.ChatModel",
                        new HashMap<>(Map.of("skills", new ArrayList<>(List.of("shared")))));

        ResourceDescriptor first = chatModelOf(agentWithSkills(chatModel, List.of("a")));
        ResourceDescriptor second = chatModelOf(agentWithSkills(chatModel, List.of("b")));

        assertThat(first.<List<String>>getArgument("skills")).containsExactly("shared", "a");
        assertThat(second.<List<String>>getArgument("skills")).containsExactly("shared", "b");
        assertThat(chatModel.<List<String>>getArgument("skills")).containsExactly("shared");
    }

    @Test
    @DisplayName("Constructor skills leave the descriptor's command policy untouched")
    public void testConstructorSkillsKeepAllowedCommands() {
        ResourceDescriptor chatModel =
                descriptor(
                        Map.of(
                                "skills", List.of("a"),
                                "allowed_commands", List.of("echo", "bc"),
                                "allowed_script_dirs", List.of("/opt/scripts")));

        ResourceDescriptor actual = chatModelOf(agentWithSkills(chatModel, List.of("b")));

        assertThat(actual.<List<String>>getArgument("allowed_commands"))
                .containsExactly("echo", "bc");
        assertThat(actual.<List<String>>getArgument("allowed_script_dirs"))
                .containsExactly("/opt/scripts");
    }

    @Test
    @DisplayName("Constructor skills on a Python chat model keep it a Python declaration")
    public void testConstructorSkillsKeepDescriptorLanguage() {
        ResourceDescriptor chatModel =
                PythonResourceDescriptor.Builder.newBuilder("my_module.MyChatModel")
                        .addInitialArgument("skills", List.of("a"))
                        .build();

        ResourceDescriptor actual = chatModelOf(agentWithSkills(chatModel, List.of("b")));

        assertThat(actual)
                .isInstanceOf(PythonResourceDescriptor.class)
                .extracting(ResourceDescriptor::getModule, ResourceDescriptor::getClazz)
                .containsExactly("my_module", "MyChatModel");
        assertThat(actual.<List<String>>getArgument("skills")).containsExactly("a", "b");
    }

    // --- startAction input dispatch ---

    @Test
    @DisplayName("A primitive input without a prompt becomes the user message")
    public void testPrimitiveInputWithoutPromptBecomesUserMessage() {
        RunnerContext ctx = mock(RunnerContext.class);

        ReActAgent.startAction(new InputEvent(42), ctx);

        assertThat(soleUserMessage(ctx).getText()).isEqualTo("42");
    }

    @Test
    @DisplayName("A string input without a prompt becomes the user message")
    public void testStringInputWithoutPromptBecomesUserMessage() {
        RunnerContext ctx = mock(RunnerContext.class);

        ReActAgent.startAction(new InputEvent("analyze this review"), ctx);

        assertThat(soleUserMessage(ctx).getText()).isEqualTo("analyze this review");
    }

    @Test
    @DisplayName("A string input with a prompt fills the {input} placeholder")
    public void testStringInputWithPromptFillsInputPlaceholder() throws Exception {
        RunnerContext ctx = contextWithPrompt(Prompt.fromText("Task: {input}"));

        ReActAgent.startAction(new InputEvent("analyze this review"), ctx);

        assertThat(soleUserMessage(ctx).getText()).isEqualTo("Task: analyze this review");
    }

    @Test
    @DisplayName("A map input without a prompt reports that a prompt is required")
    public void testMapInputWithoutPromptReportsPromptRequirement() {
        RunnerContext ctx = mock(RunnerContext.class);

        assertThatThrownBy(
                        () ->
                                ReActAgent.startAction(
                                        new InputEvent(Map.of("task", "analyze this review")), ctx))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("not primitive types");
    }

    @Test
    @DisplayName("A map input with a prompt uses the keys as placeholders")
    public void testMapInputWithPromptUsesKeysAsPlaceholders() throws Exception {
        RunnerContext ctx = contextWithPrompt(Prompt.fromText("Task: {task}"));

        ReActAgent.startAction(new InputEvent(Map.of("task", "analyze this review")), ctx);

        assertThat(soleUserMessage(ctx).getText()).isEqualTo("Task: analyze this review");
    }

    @Test
    @DisplayName("A Row input with a prompt uses the field names as placeholders")
    public void testRowInputWithPromptUsesFieldNamesAsPlaceholders() throws Exception {
        RunnerContext ctx = contextWithPrompt(Prompt.fromText("Task: {task}"));
        Row row = Row.withNames();
        row.setField("task", "analyze this review");

        ReActAgent.startAction(new InputEvent(row), ctx);

        assertThat(soleUserMessage(ctx).getText()).isEqualTo("Task: analyze this review");
    }

    @Test
    @DisplayName("A Pojo with a non-String field fills placeholders with its stringified value")
    public void testPojoWithNonStringFieldFillsPlaceholdersWithStringifiedValue() throws Exception {
        RunnerContext ctx = contextWithPrompt(Prompt.fromText("Task: {count}"));
        WithCount input = new WithCount();
        input.count = 5;

        ReActAgent.startAction(new InputEvent(input), ctx);

        assertThat(soleUserMessage(ctx).getText()).isEqualTo("Task: 5");
    }

    @Test
    @DisplayName("An input of an unsupported kind reports the accepted kinds")
    public void testInputOfUnsupportedKindReportsAcceptedKinds() throws Exception {
        RunnerContext ctx = contextWithPrompt(Prompt.fromText("Task: {input}"));

        assertThatThrownBy(() -> ReActAgent.startAction(new InputEvent(new FieldLess()), ctx))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Row, Map or Pojo")
                .hasMessageContaining("FieldLess");
    }

    // --- built-in prompt scoping ---

    @Test
    @DisplayName("A configured agent declares its built-in prompts in the start action config")
    public void testConfiguredAgentDeclaresBuiltInPromptsInActionConfig() {
        ReActAgent agent =
                ReActAgent.builder(chatModelDescriptor())
                        .prompt(Prompt.fromText("Task: {input}"))
                        .outputSchema(WithCount.class)
                        .build();

        Map<String, Object> config = agent.getActions().get("startAction").f2;
        assertThat(config).containsEntry("has_user_prompt", true);
        assertThat(config).containsEntry("output_schema", WithCount.class);
    }

    @Test
    @DisplayName("A bare agent declares no built-in prompt in the start action config")
    public void testBareAgentDeclaresNoBuiltInPrompt() {
        Map<String, Object> config = bareAgent().getActions().get("startAction").f2;

        assertThat(config).doesNotContainKeys("has_user_prompt", "output_schema");
    }

    @Test
    @DisplayName("A prompt reachable but not declared by this agent is not looked up")
    public void testUndeclaredPromptsAreNotLookedUp() throws Exception {
        // As a sub-agent, a lookup missing locally falls back to the root agent's resources, so
        // a parent ReActAgent's prompts are reachable under the same names.
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getResource("_default_user_prompt", ResourceType.PROMPT))
                .thenReturn(Prompt.fromText("PARENT ONLY: {input}"));

        ReActAgent.startAction(new InputEvent("review the diff"), ctx);

        assertThat(soleUserMessage(ctx).getText()).isEqualTo("review the diff");
        verify(ctx, never()).getResource(anyString(), any());
    }

    @Test
    void startForwardsSchemaWithoutLookingUpTheModelOrAddingInstructions() throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getActionConfigValue("output_schema")).thenReturn(WithCount.class);

        ReActAgent.startAction(new InputEvent("review the diff"), ctx);

        assertThat(soleUserMessage(ctx).getText()).isEqualTo("review the diff");
        assertThat(soleRequest(ctx).getOutputSchema()).isEqualTo(WithCount.class);
        verify(ctx, never()).getResource(anyString(), any());
    }

    @Test
    @DisplayName("A declared prompt that cannot be resolved is reported, not dropped")
    public void testDeclaredPromptThatCannotBeResolvedIsReported() throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getActionConfigValue("has_user_prompt")).thenReturn(true);
        when(ctx.getResource("_default_user_prompt", ResourceType.PROMPT))
                .thenThrow(new IllegalArgumentException("Resource not found"));

        assertThatThrownBy(() -> ReActAgent.startAction(new InputEvent("review the diff"), ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("_default_user_prompt")
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    // --- single-input map ---

    @Test
    @DisplayName("A single-input map without a prompt passes the value through")
    public void testSingleInputMapWithoutPromptBecomesUserMessage() {
        RunnerContext ctx = mock(RunnerContext.class);

        ReActAgent.startAction(new InputEvent(Map.of("input", "analyze this review")), ctx);

        assertThat(soleUserMessage(ctx).getText()).isEqualTo("analyze this review");
    }

    @Test
    @DisplayName("A multi-key map without a prompt still reports that a prompt is required")
    public void testMultiKeyMapWithoutPromptStillReportsPromptRequirement() {
        RunnerContext ctx = mock(RunnerContext.class);

        assertThatThrownBy(
                        () ->
                                ReActAgent.startAction(
                                        new InputEvent(Map.of("input", "x", "other", "y")), ctx))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("not primitive types");
    }

    private static ReActAgent bareAgent() {
        return ReActAgent.builder(chatModelDescriptor()).build();
    }

    private static ResourceDescriptor chatModelDescriptor() {
        return ResourceDescriptor.Builder.newBuilder("com.example.ChatModel").build();
    }

    private static RunnerContext contextWithPrompt(Prompt prompt) throws Exception {
        RunnerContext ctx = mock(RunnerContext.class);
        when(ctx.getActionConfigValue("has_user_prompt")).thenReturn(true);
        when(ctx.getResource("_default_user_prompt", ResourceType.PROMPT)).thenReturn(prompt);
        return ctx;
    }

    private static ChatRequestEvent soleRequest(RunnerContext ctx) {
        ArgumentCaptor<Event> captor = ArgumentCaptor.forClass(Event.class);
        verify(ctx).sendEvent(captor.capture());
        return (ChatRequestEvent) captor.getValue();
    }

    private static ChatMessage soleUserMessage(RunnerContext ctx) {
        ChatRequestEvent request = soleRequest(ctx);
        assertThat(request.getMessages()).hasSize(1);
        ChatMessage message = request.getMessages().get(0);
        assertThat(message.getRole()).isEqualTo(MessageRole.USER);
        return message;
    }

    private static ReActAgent agentWithSchema(Object outputSchema) {
        return ReActAgent.builder(chatModelDescriptor()).outputSchema(outputSchema).build();
    }

    private static ReActAgent agentWithSkills(
            ResourceDescriptor chatModel, @Nullable List<String> skills) {
        return ReActAgent.builder(chatModel).skillNames(skills).build();
    }

    /** An immutable argument map, so any write to the caller's descriptor fails the test. */
    private static ResourceDescriptor descriptor(Map<String, Object> arguments) {
        return new ResourceDescriptor("com.example.ChatModel", arguments);
    }

    private static ResourceDescriptor chatModelOf(ReActAgent agent) {
        return (ResourceDescriptor)
                agent.getResources().get(ResourceType.CHAT_MODEL).get("_default_chat_model");
    }

    @Test
    @DisplayName("Skill source specs are registered as a marker on the chat model descriptor")
    public void testSkillsObjectRegistersSourcesMarker() {
        ResourceDescriptor chatModel = descriptor(Map.of("model", "qwen3:8b"));
        Skills skills = Skills.fromLocalDir("/tmp/skill-a", "/tmp/skill-b");

        ReActAgent agent = ReActAgent.builder(chatModel).skills(skills).build();
        ResourceDescriptor actual = chatModelOf(agent);

        @SuppressWarnings("unchecked")
        List<SkillSourceSpec> sources = actual.getArgument("skills_sources");
        assertThat(sources).isNotNull();
        assertThat(sources).hasSize(2);
        assertThat(sources.get(0).getScheme()).isEqualTo("local");
        assertThat(sources.get(0).getParams()).containsEntry("path", "/tmp/skill-a");
        // The original descriptor is not modified.
        assertThat((Object) chatModel.getArgument("skills_sources")).isNull();
        // The Skills object is registered as a resource.
        assertThat(agent.getResources().get(ResourceType.SKILLS))
                .containsKey("_react_agent_skills");
    }

    @Test
    @DisplayName("Null Skills object adds nothing")
    public void testNullSkillsObjectIsNoOp() {
        ResourceDescriptor chatModel = descriptor(Map.of("model", "qwen3:8b"));

        ReActAgent agent = ReActAgent.builder(chatModel).skills(null).build();
        ResourceDescriptor actual = chatModelOf(agent);

        assertThat(actual).isSameAs(chatModel);
        assertThat((Object) actual.getArgument("skills_sources")).isNull();
        assertThat((Object) actual.getArgument("skills")).isNull();
    }

    @Test
    @DisplayName("Empty Skills object adds nothing")
    public void testEmptySkillsObjectIsNoOp() {
        ResourceDescriptor chatModel = descriptor(Map.of("model", "qwen3:8b"));
        Skills empty = new Skills(List.of());

        ReActAgent agent = ReActAgent.builder(chatModel).skills(empty).build();
        ResourceDescriptor actual = chatModelOf(agent);

        assertThat(actual).isSameAs(chatModel);
        assertThat((Object) actual.getArgument("skills_sources")).isNull();
    }

    @Test
    @DisplayName("Skills object and descriptor skills coexist — merge happens at runtime")
    public void testSkillsObjectAndDescriptorSkillsCoexist() {
        ResourceDescriptor chatModel =
                descriptor(Map.of("skills", List.of("a", "b"), "model", "qwen3:8b"));
        Skills skills = Skills.fromLocalDir("/tmp/skill-c");

        ReActAgent agent = ReActAgent.builder(chatModel).skills(skills).build();
        ResourceDescriptor actual = chatModelOf(agent);

        // Explicit skills are preserved on the descriptor.
        assertThat(actual.<List<String>>getArgument("skills")).containsExactly("a", "b");
        // The skills_sources marker is present for runtime resolution.
        @SuppressWarnings("unchecked")
        List<SkillSourceSpec> sources = actual.getArgument("skills_sources");
        assertThat(sources).hasSize(1);
        // The original descriptor is not modified.
        assertThat((Object) chatModel.getArgument("skills_sources")).isNull();
    }

    @Test
    @DisplayName("Skills builder keeps the descriptor language")
    public void testSkillsObjectKeepsDescriptorLanguage() {
        ResourceDescriptor chatModel =
                PythonResourceDescriptor.Builder.newBuilder("my_module.MyChatModel")
                        .addInitialArgument("skills", List.of("a"))
                        .build();
        Skills skills = Skills.fromLocalDir("/tmp/skill-b");

        ReActAgent agent = ReActAgent.builder(chatModel).skills(skills).build();
        ResourceDescriptor actual = chatModelOf(agent);

        assertThat(actual)
                .isInstanceOf(PythonResourceDescriptor.class)
                .extracting(ResourceDescriptor::getModule, ResourceDescriptor::getClazz)
                .containsExactly("my_module", "MyChatModel");
        @SuppressWarnings("unchecked")
        List<SkillSourceSpec> sources = actual.getArgument("skills_sources");
        assertThat(sources).hasSize(1);
    }

    /** A class with no members at all, which Jackson refuses to render rather than rendering. */
    public static class FieldLess {}

    /** A member whose type carries no serializable state, so it renders to an empty object. */
    public static class WithCallback {
        public int count;
        public Function<String, String> callback;
    }

    /** A member that renders to a concrete type. */
    public static class WithCount {
        public int count;
    }

    /** A class reachable from itself, which the generator recurses on until the stack is gone. */
    public static class SelfReferential {
        public String name;
        public SelfReferential next;
    }
}
