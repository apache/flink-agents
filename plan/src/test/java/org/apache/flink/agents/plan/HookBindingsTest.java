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

package org.apache.flink.agents.plan;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.ChatModelSetup;
import org.apache.flink.agents.api.hooks.ChatCallArguments;
import org.apache.flink.agents.api.hooks.ChatCallRequest;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.hooks.HookBinding;
import org.apache.flink.agents.api.hooks.HookContext;
import org.apache.flink.agents.api.hooks.ToolCallRequest;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.yaml.YamlLoader;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.hooks.FunctionHook;
import org.apache.flink.agents.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agents.plan.subagent.InternalSubagentPlans;
import org.apache.flink.agents.plan.tools.HookedTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class HookBindingsTest {

    @Test
    void modelHookNamesRejectYamlCoercionAndNull(@TempDir Path dir) throws Exception {
        for (String invalid : List.of("[42]", "null", "audit", "[' ']")) {
            Path path = dir.resolve("invalid.yaml");
            Files.writeString(
                    path,
                    "agents:\n  - name: agent\n    chat_model_setups:\n"
                            + "      - {name: model, clazz: ollama, pre_hooks: "
                            + invalid
                            + "}\n");
            assertThatThrownBy(() -> YamlLoader.buildAgents(path))
                    .rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Chat hooks must be a list of non-blank names");
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static class SearchAgent extends Agent {
        @org.apache.flink.agents.api.annotation.Hook
        public static HookContext check(HookContext ctx) {
            return ctx;
        }
    }

    public static class InvalidHooks {
        public static HookContext missingContext(HookContext ctx) {
            return null;
        }
    }

    @Test
    void functionHookRejectsMissingContextForBothBindings() throws Exception {
        FunctionHook hook =
                FunctionHook.fromMethod(
                        InvalidHooks.class.getMethod("missingContext", HookContext.class));
        ToolHookContext tool =
                new HookedTool.Context(
                        ToolCallRequest.of("search", new ToolParameters()), null, null);
        ChatHookContext chat =
                new HookedChatModelSetup.Context(
                        ChatCallRequest.of("model", ChatCallArguments.builder(List.of()).build()),
                        null,
                        null);

        assertThatThrownBy(() -> hook.forTool().apply(tool))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid hook result");
        assertThatThrownBy(() -> hook.forChat().apply(chat))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid chat context");
    }

    public interface SpecializedContext extends ToolHookContext {}

    public static SpecializedContext specialized(SpecializedContext ctx) {
        return ctx;
    }

    public static HookContext mismatchedReturnType(ToolHookContext ctx) {
        return ctx;
    }

    public static class ModelAgent extends Agent {
        @org.apache.flink.agents.api.annotation.Hook
        public static ChatHookContext audit(ChatHookContext context) {
            return context;
        }

        @ChatModelSetup(
                preHooks = {"audit"},
                postHooks = {"audit"})
        public static ResourceDescriptor model() {
            return new ResourceDescriptor("fixture", Map.of());
        }
    }

    @Test
    void modelDeclarationsAndYamlBindingsSurviveTransport(@TempDir Path dir) throws Exception {
        AgentPlan declared = restore(new ModelAgent());
        assertThat(declared.getHookBindings())
                .extracting(HookBinding::getHookPoint)
                .containsExactly("pre_chat", "post_chat");
        Path path = dir.resolve("model.yaml");
        Files.writeString(
                path,
                "agents:\n"
                        + "  - name: agent\n"
                        + "    hooks:\n"
                        + "      - {name: audit, function: 'example:audit'}\n"
                        + "    chat_model_setups:\n"
                        + "      - {name: model, clazz: ollama, pre_hooks: [audit], post_hooks:"
                        + " [audit]}\n"
                        + "      - {name: plain, clazz: ollama, pre_hooks: []}\n");
        AgentPlan yaml = restore(YamlLoader.buildAgents(path).getAgents().get("agent"));
        assertThat(yaml.getHookBindings())
                .extracting(HookBinding::getHookPoint)
                .containsExactly("pre_chat", "post_chat");
        PythonResourceProvider provider =
                (PythonResourceProvider)
                        yaml.getResourceProviders().get(ResourceType.CHAT_MODEL).get("model");
        assertThat(provider.getDescriptor().getInitialArguments())
                .doesNotContainKeys("pre_hooks", "post_hooks");
    }

    private static AgentPlan restore(Agent agent) throws Exception {
        return MAPPER.readValue(MAPPER.writeValueAsBytes(new AgentPlan(agent)), AgentPlan.class);
    }

    private static Function hookImplementation(AgentPlan plan, String name) throws Exception {
        FunctionHook hook =
                (FunctionHook)
                        plan.getResourceProviders().get(ResourceType.HOOK).get(name).provide(null);
        return hook.getFunction();
    }

    @Test
    void emptyHookListIsIgnoredButInvalidBindingsStillFail() {
        Agent agent = new Agent();
        assertThat(agent.addHooks(ResourceType.TOOL, "search", "custom", List.of()))
                .isSameAs(agent);
        assertThat(agent.getHookBindings()).isEmpty();
        assertThatThrownBy(() -> agent.addHooks(ResourceType.TOOL, " ", "custom", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> agent.addHooks(ResourceType.TOOL, "search", "custom", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> agent.addHooks(ResourceType.TOOL, "search", "custom", List.of(" ")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void decoratedAndProgrammaticBindingsSurviveTransport() throws Exception {
        Agent agent =
                new SearchAgent().addHooks(ResourceType.TOOL, "search", "custom", List.of("check"));
        Hook audit = Hook.fromMethod(SearchAgent.class.getMethod("check", HookContext.class));
        agent.addResource("audit", ResourceType.HOOK, audit)
                .addHooks(ResourceType.TOOL, "search", "custom", List.of("audit"));
        Agent child = new Agent().addHooks(ResourceType.TOOL, "search", "custom", List.of("check"));
        agent.addResource("child", ResourceType.AGENT, child);
        AgentPlan plan = restore(agent);
        AgentPlan childPlan =
                InternalSubagentPlans.plan(
                                plan.getResourceProviders().get(ResourceType.AGENT).get("child"))
                        .orElseThrow();
        assertThat(childPlan.getHookBindings())
                .extracting(HookBinding::getHooks)
                .containsExactly(List.of("check"));
        assertThat(plan.getHookBindings())
                .extracting(HookBinding::getHooks)
                .containsExactly(List.of("check"), List.of("audit"));
        assertThat(hookImplementation(plan, "audit"))
                .isEqualTo(
                        new JavaFunction(
                                SearchAgent.class, "check", new Class<?>[] {HookContext.class}));
    }

    @Test
    void rejectsInvalidHookSignatureWhenBuildingPlan() throws Exception {
        Hook invalid =
                Hook.fromMethod(
                        getClass().getMethod("mismatchedReturnType", ToolHookContext.class));
        Agent agent = new Agent().addResource("invalid", ResourceType.HOOK, invalid);
        assertThatThrownBy(() -> new AgentPlan(agent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("same HookContext type");
    }

    @Test
    void rejectsNarrowerContextOnlyWhenBindingToTool() throws Exception {
        FunctionHook hook =
                FunctionHook.fromMethod(
                        getClass().getMethod("specialized", SpecializedContext.class));
        assertThatThrownBy(hook::forTool)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Incompatible tool hook");
    }

    @Test
    void targetReferenceSurvivesTransportAndUnknownHookFails() throws Exception {
        Agent agent =
                new SearchAgent().addHooks(ResourceType.TOOL, "remote", "custom", List.of("check"));
        assertThat(restore(agent).getHookBindings())
                .extracting(HookBinding::getTargetName)
                .contains("remote");
        agent.addHooks(ResourceType.TOOL, "remote", "custom", List.of("typo"));
        assertThatThrownBy(() -> new AgentPlan(agent)).hasMessageContaining("Unknown hook 'typo'");
    }

    @Test
    void sharedHookResolvesOnlyWhereTheAgentHasNoLocalDeclaration(@TempDir Path dir)
            throws Exception {
        Path path = dir.resolve("shared.yaml");
        Files.writeString(
                path,
                "hooks:\n  - {name: check, type: python, function: 'example:audit'}\n"
                        + "  - {name: metrics, type: python, function: 'example:metrics'}\n"
                        + "agents:\n  - name: local\n    hooks:\n"
                        + "      - {name: check, type: python, function: 'custom:audit'}\n");
        var loaded = YamlLoader.buildAgents(path);
        var shared = loaded.getSharedResources();
        Hook sharedHook = (Hook) shared.get(ResourceType.HOOK).get("check");
        Agent local = new SearchAgent();
        local.addHooks(ResourceType.TOOL, "search", "custom", List.of("check"));
        local.addResourcesIfAbsent(shared);
        AgentPlan localPlan = restore(local);
        assertThat(hookImplementation(localPlan, "check"))
                .isEqualTo(
                        new JavaFunction(
                                SearchAgent.class, "check", new Class<?>[] {HookContext.class}));
        assertThat(hookImplementation(localPlan, "metrics"))
                .isEqualTo(new PythonFunction("example", "metrics"));

        Agent yamlAgent = loaded.getAgents().get("local");
        Hook localHook = (Hook) yamlAgent.getResources().get(ResourceType.HOOK).get("check");
        yamlAgent.addResourcesIfAbsent(shared);
        assertThat(hookImplementation(restore(yamlAgent), "check"))
                .isEqualTo(new PythonFunction("custom", "audit"));
        assertThat(localHook.getFunc()).isNotEqualTo(sharedHook.getFunc());

        Agent consumer = new Agent();
        consumer.addResourcesIfAbsent(shared);
        assertThat(restore(consumer).getHookBindings()).isEmpty();
        consumer.addHooks(ResourceType.TOOL, "search", "custom", List.of("check"));
        AgentPlan sharedPlan = restore(consumer);
        assertThat(hookImplementation(sharedPlan, "check"))
                .isEqualTo(new PythonFunction("example", "audit"));
        assertThat(sharedPlan.getHookBindings())
                .extracting(HookBinding::getHooks)
                .containsExactly(List.of("check"));

        Agent duplicate = new SearchAgent().addResource("check", ResourceType.HOOK, sharedHook);
        duplicate.addResourcesIfAbsent(shared);
        assertThatThrownBy(() -> restore(duplicate))
                .hasMessageContaining("Duplicate hook name: check");
    }

    @Test
    void yamlHookResourcesSurviveTransport(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("agent.yaml");
        Files.writeString(
                path,
                "agents:\n  - name: test\n"
                        + "    hooks:\n"
                        + "      - {name: audit, type: python, function: 'example:audit'}\n"
                        + "      - {name: check, type: java, function: '"
                        + SearchAgent.class.getName()
                        + ":check', parameter_types: ["
                        + HookContext.class.getName()
                        + "]}\n");
        AgentPlan plan = restore(YamlLoader.buildAgents(path).getAgents().get("test"));
        assertThat(plan.getResourceProviders().get(ResourceType.HOOK))
                .containsKeys("audit", "check");
        FunctionHook check =
                (FunctionHook)
                        plan.getResourceProviders()
                                .get(ResourceType.HOOK)
                                .get("check")
                                .provide(null);
        ToolHookContext context =
                new HookedTool.Context(
                        ToolCallRequest.of("search", new ToolParameters()), null, null);
        assertThat(check.forTool().apply(context)).isSameAs(context);
        assertThat(check.getFunction())
                .isEqualTo(
                        new JavaFunction(
                                SearchAgent.class, "check", new Class<?>[] {HookContext.class}));
    }
}
