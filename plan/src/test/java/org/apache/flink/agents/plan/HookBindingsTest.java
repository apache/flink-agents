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
import org.apache.flink.agents.api.function.Function;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.hooks.HookBinding;
import org.apache.flink.agents.api.hooks.HookContext;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.yaml.YamlLoader;
import org.apache.flink.agents.plan.subagent.InternalSubagentPlans;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HookBindingsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static class SearchAgent extends Agent {
        @org.apache.flink.agents.api.annotation.Hook
        public static HookContext check(HookContext ctx) {
            return ctx;
        }
    }

    private static AgentPlan restore(Agent agent) throws Exception {
        return MAPPER.readValue(MAPPER.writeValueAsBytes(new AgentPlan(agent)), AgentPlan.class);
    }

    private static Function hookImplementation(AgentPlan plan, String name) throws Exception {
        Hook hook =
                (Hook) plan.getResourceProviders().get(ResourceType.HOOK).get(name).provide(null);
        return hook.getFunc();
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
        Hook restored =
                (Hook)
                        plan.getResourceProviders()
                                .get(ResourceType.HOOK)
                                .get("audit")
                                .provide(null);
        assertThat(restored.getFunc()).isEqualTo(audit.getFunc());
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
                        Hook.fromMethod(SearchAgent.class.getMethod("check", HookContext.class))
                                .getFunc());
        Hook metrics = (Hook) shared.get(ResourceType.HOOK).get("metrics");
        assertThat(hookImplementation(localPlan, "metrics")).isEqualTo(metrics.getFunc());

        Agent yamlAgent = loaded.getAgents().get("local");
        Hook localHook = (Hook) yamlAgent.getResources().get(ResourceType.HOOK).get("check");
        yamlAgent.addResourcesIfAbsent(shared);
        assertThat(hookImplementation(restore(yamlAgent), "check")).isEqualTo(localHook.getFunc());
        assertThat(localHook.getFunc()).isNotEqualTo(sharedHook.getFunc());

        Agent consumer = new Agent();
        consumer.addResourcesIfAbsent(shared);
        assertThat(restore(consumer).getHookBindings()).isEmpty();
        consumer.addHooks(ResourceType.TOOL, "search", "custom", List.of("check"));
        AgentPlan sharedPlan = restore(consumer);
        assertThat(hookImplementation(sharedPlan, "check")).isEqualTo(sharedHook.getFunc());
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
        Hook check =
                (Hook)
                        plan.getResourceProviders()
                                .get(ResourceType.HOOK)
                                .get("check")
                                .provide(null);
        assertThat(check.getFunc())
                .isEqualTo(
                        Hook.fromMethod(SearchAgent.class.getMethod("check", HookContext.class))
                                .getFunc());
    }
}
