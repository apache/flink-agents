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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.ChatModelSetup;
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.ChatHookPoint;
import org.apache.flink.agenticstreams.api.hooks.Hook;
import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.hooks.HookContext;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.yaml.YamlLoader;
import org.apache.flink.agenticstreams.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agenticstreams.plan.subagent.InternalSubagentPlans;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.PatternSyntaxException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

public class HookBindingsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static class SearchAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Hook
        public static HookContext check(HookContext ctx) {
            return ctx;
        }
    }

    public interface SpecializedContext extends ToolHookContext {}

    public static SpecializedContext specialized(SpecializedContext ctx) {
        return ctx;
    }

    public static HookContext mismatchedReturnType(ToolHookContext ctx) {
        return ctx;
    }

    public static class ModelAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Hook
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
        Agent agent = new ModelAgent();
        agent.addHooks(
                HookTarget.chatModelsMatching("m.*"), ChatHookPoint.PRE_CHAT, List.of("audit"));
        assertModelBindings(restore(agent));
        Path path = dir.resolve("model.yaml");
        Files.writeString(
                path,
                "agents:\n"
                        + "  - name: agent\n"
                        + "    hooks:\n"
                        + "      - {name: audit, function: 'example:audit'}\n"
                        + "    chat_model_setups:\n"
                        + "      - {name: model, clazz: ollama, connection: server,"
                        + " pre_hooks: [audit], post_hooks: [audit]}\n"
                        + "      - {name: plain, clazz: ollama, pre_hooks: []}\n"
                        + "    hook_bindings:\n"
                        + "      - target: {chat_models_matching: 'm.*'}\n"
                        + "        hook_point: pre_chat\n"
                        + "        hooks: [audit]\n");
        AgentPlan yaml = restore(YamlLoader.buildAgents(path).getAgents().get("agent"));
        assertModelBindings(yaml);
        PythonResourceProvider provider =
                (PythonResourceProvider)
                        yaml.getResourceProviders().get(ResourceType.CHAT_MODEL).get("model");
        assertThat(provider.getDescriptor().getInitialArguments())
                .containsEntry("connection", "server")
                .doesNotContainKeys("pre_hooks", "post_hooks");
    }

    private static void assertModelBindings(AgentPlan plan) {
        List<HookBinding> bindings = plan.getHookBindings();
        assertThat(bindings)
                .extracting(HookBinding::getHookPoint)
                .containsExactly(
                        ChatHookPoint.PRE_CHAT, ChatHookPoint.POST_CHAT, ChatHookPoint.PRE_CHAT);
        assertThat(bindings)
                .allSatisfy(
                        binding -> {
                            assertThat(binding.getHooks()).containsExactly("audit");
                            assertThat(binding.getTarget().targetType())
                                    .isEqualTo(ResourceType.CHAT_MODEL);
                            assertThat(binding.getTarget().matches("model", null)).isTrue();
                        });
        assertThat(bindings.get(0).getTarget().getNames()).containsExactly("model");
        assertThat(bindings.get(2).getTarget().matches("more", null)).isTrue();
        assertThat(bindings.get(2).getTarget().matches("plain", null)).isFalse();
    }

    private static AgentPlan restore(Agent agent) throws Exception {
        return MAPPER.readValue(MAPPER.writeValueAsBytes(new AgentPlan(agent)), AgentPlan.class);
    }

    private static org.apache.flink.agenticstreams.plan.hooks.Hook planHook(
            AgentPlan plan, String name) throws Exception {
        return (org.apache.flink.agenticstreams.plan.hooks.Hook)
                plan.getResourceProviders().get(ResourceType.HOOK).get(name).provide(null);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"resource_type\":\"chat_model\",\"mcp_server\":\"git\"}",
                "{\"resource_type\":\"tool\",\"pattern\":\" \"}",
                "{\"resource_type\":\"tool\",\"names\":[]}",
                "{\"resource_type\":\"tool\",\"names\":[\"a\"],\"pattern\":\"a.*\"}",
                "{\"resource_type\":\"tool\",\"names\":[\"a\"],\"mcp_server\":\"git\"}"
            })
    void rejectsInvalidPlanTargets(String json) {
        assertThatThrownBy(() -> MAPPER.readValue(json, HookTarget.class))
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validatesPatternsAtDeclaration() {
        assertThatThrownBy(() -> HookTarget.chatModelsMatching("["))
                .isInstanceOf(PatternSyntaxException.class);
        assertThatThrownBy(() -> HookTarget.toolsMatching("["))
                .isInstanceOf(PatternSyntaxException.class);
        assertThatThrownBy(() -> HookTarget.mcpTools("git", "["))
                .isInstanceOf(PatternSyntaxException.class);
    }

    @Test
    void preservesPythonPatternUntilMatching() throws Exception {
        String json =
                "{\"resource_type\":\"tool\",\"pattern\":\"(?P<name>search)\",\"mcp_server\":\"git\"}";
        HookTarget target = MAPPER.readValue(json, HookTarget.class);
        assertThat(MAPPER.readTree(MAPPER.writeValueAsBytes(target)))
                .isEqualTo(MAPPER.readTree(json));
        assertThat(target.matches("search", "other")).isFalse();
        assertThatThrownBy(() -> target.matches("search", "git"))
                .isInstanceOf(PatternSyntaxException.class);
    }

    @Test
    void namedTargetsRejectNull() {
        assertThatThrownBy(() -> HookTarget.chatModels(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HookTarget.tools(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void emptyHookListIsIgnoredButInvalidBindingsStillFail() {
        Agent agent = new Agent();
        HookTarget target = HookTarget.tools(List.of("search"));
        assertThat(agent.addHooks(target, "custom", List.of())).isSameAs(agent);
        assertThat(agent.getHookBindings()).isEmpty();
        assertThatThrownBy(() -> HookTarget.tools(List.of(" ")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> agent.addHooks(target, " ", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> agent.addHooks(target, "custom", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> agent.addHooks(target, "custom", List.of(" ")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void decoratedAndProgrammaticBindingsSurviveTransport() throws Exception {
        Agent agent =
                new SearchAgent()
                        .addHooks(HookTarget.tools(List.of("search")), "custom", List.of("check"));
        Hook audit = Hook.fromMethod(SearchAgent.class.getMethod("check", HookContext.class));
        agent.addResource("audit", ResourceType.HOOK, audit)
                .addHooks(HookTarget.tools(List.of("search")), "custom", List.of("audit"));
        Agent child =
                new Agent()
                        .addHooks(HookTarget.tools(List.of("search")), "custom", List.of("check"));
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
        assertThat(planHook(plan, "audit").getFunction())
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
        var hook =
                org.apache.flink.agenticstreams.plan.hooks.Hook.fromMethod(
                        getClass().getMethod("specialized", SpecializedContext.class));
        assertThatThrownBy(hook::forTool)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Incompatible tool hook");
    }

    @Test
    void targetReferenceSurvivesTransportAndUnknownHookFails() throws Exception {
        Agent agent =
                new SearchAgent()
                        .addHooks(HookTarget.tools(List.of("remote")), "custom", List.of("check"));
        assertThat(restore(agent).getHookBindings())
                .flatExtracting(binding -> binding.getTarget().getNames())
                .contains("remote");
        agent.addHooks(HookTarget.tools(List.of("remote")), "custom", List.of("typo"));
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
        local.addHooks(HookTarget.tools(List.of("search")), "custom", List.of("check"));
        local.addResourcesIfAbsent(shared);
        AgentPlan localPlan = restore(local);
        assertThat(planHook(localPlan, "check").getFunction())
                .isEqualTo(
                        new JavaFunction(
                                SearchAgent.class, "check", new Class<?>[] {HookContext.class}));
        assertThat(planHook(localPlan, "metrics").getFunction())
                .isEqualTo(new PythonFunction("example", "metrics"));

        Agent yamlAgent = loaded.getAgents().get("local");
        Hook localHook = (Hook) yamlAgent.getResources().get(ResourceType.HOOK).get("check");
        yamlAgent.addResourcesIfAbsent(shared);
        assertThat(planHook(restore(yamlAgent), "check").getFunction())
                .isEqualTo(new PythonFunction("custom", "audit"));
        assertThat(localHook.getFunc()).isNotEqualTo(sharedHook.getFunc());

        Agent consumer = new Agent();
        consumer.addResourcesIfAbsent(shared);
        assertThat(restore(consumer).getHookBindings()).isEmpty();
        consumer.addHooks(HookTarget.tools(List.of("search")), "custom", List.of("check"));
        AgentPlan sharedPlan = restore(consumer);
        assertThat(planHook(sharedPlan, "check").getFunction())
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
        var check = planHook(plan, "check");
        ToolHookContext context = mock(ToolHookContext.class);
        assertThat(check.call(context)).isSameAs(context);
        assertThat(check.getFunction())
                .isEqualTo(
                        new JavaFunction(
                                SearchAgent.class, "check", new Class<?>[] {HookContext.class}));
    }
}
