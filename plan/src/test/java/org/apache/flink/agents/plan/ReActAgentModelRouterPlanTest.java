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

import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.agents.ReActAgent;
import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.chat.model.routing.ModelRouter;
import org.apache.flink.agents.api.chat.model.routing.Strategies;
import org.apache.flink.agents.api.resource.PythonResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.skills.Skills;
import org.apache.flink.agents.api.subagent.InternalSubagentResourceDescriptorBuilder;
import org.apache.flink.agents.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.agents.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.JavaSerializableResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.PythonResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agents.plan.subagent.InternalSubagentPlans;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import pemja.core.object.PyObject;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Plan compilation tests for {@link ReActAgent} with {@link ModelRouter}. */
class ReActAgentModelRouterPlanTest {

    private static ResourceDescriptor chatModel(Map<String, Object> args) {
        return new ResourceDescriptor("com.example.FakeChatModelSetup", args);
    }

    private static ResourceDescriptor rulesRouter(String... candidates) {
        return ModelRouter.of(candidates)
                .strategy(Strategies.rules(Map.of()))
                .defaultModel(candidates[0])
                .build();
    }

    private static ResourceDescriptor childDescriptor(Agent child) {
        return new InternalSubagentResourceDescriptorBuilder().agent(child).build();
    }

    private static AgentPlan decodedChildPlan(AgentPlan parentPlan, String childName) {
        ResourceProvider provider =
                parentPlan.getResourceProviders().get(ResourceType.AGENT).get(childName);
        ResourceDescriptor desc = ((JavaResourceProvider) provider).getDescriptor();
        return InternalSubagentPlans.decode(desc);
    }

    private static ResourceDescriptor chatModelDescriptorOf(AgentPlan plan, String name) {
        ResourceProvider provider =
                plan.getResourceProviders().get(ResourceType.CHAT_MODEL).get(name);
        return ((JavaResourceProvider) provider).getDescriptor();
    }

    private static Skills skillsConfigOf(AgentPlan plan) throws Exception {
        Map<String, ResourceProvider> skillsMap =
                plan.getResourceProviders().get(ResourceType.SKILLS);
        if (skillsMap == null || !skillsMap.containsKey(Skills.SKILLS_CONFIG)) {
            return null;
        }
        JavaSerializableResourceProvider provider =
                (JavaSerializableResourceProvider) skillsMap.get(Skills.SKILLS_CONFIG);
        return (Skills) provider.provide(mock(ResourceContext.class));
    }

    @Test
    void augmentsCandidatesStripsBindingsAndIsolatesJudgeAndOriginals() throws Exception {
        ResourceDescriptor small = chatModel(Map.of("skills", List.of("existing")));
        ResourceDescriptor big = chatModel(Map.of("tools", List.of(Skills.BASH_TOOL)));
        ResourceDescriptor judge = chatModel(Map.of("model", "judge-1"));
        Skills reactSkills = Skills.fromLocalDir("/tmp/react-skills");

        ResourceDescriptor router =
                ModelRouter.of("small", "big")
                        .strategy(Strategies.llm("judge"))
                        .defaultModel("small")
                        .build();

        ReActAgent agent =
                ReActAgent.builder()
                        .modelRouter(router)
                        .skillNames(List.of("agent-skill"))
                        .skills(reactSkills)
                        .build();
        agent.addResource("small", ResourceType.CHAT_MODEL, small);
        agent.addResource("big", ResourceType.CHAT_MODEL, big);
        agent.addResource("judge", ResourceType.CHAT_MODEL, judge);

        AgentPlan plan = new AgentPlan(agent);

        // Compile-time binding key is stripped from Action.config, while raw agent stays intact.
        assertThat(plan.getActionConfig("startAction"))
                .containsEntry("use_model_router", true)
                .doesNotContainKey("_router_skill_bindings");
        assertThat(agent.getActions().get("startAction").f2).containsKey("_router_skill_bindings");

        // Candidates receive merged skills and skills_sources without mutating originals.
        ResourceDescriptor smallCompiled = chatModelDescriptorOf(plan, "small");
        assertThat(smallCompiled.<List<String>>getArgument("skills"))
                .containsExactly("existing", "agent-skill");
        assertThat(
                        BaseChatModelSetup.toSkillSourceSpecs(
                                smallCompiled.getArgument("skills_sources")))
                .isEqualTo(reactSkills.getSources());
        assertThat(small.<List<String>>getArgument("skills")).containsExactly("existing");
        assertThat((Object) small.getArgument("skills_sources")).isNull();

        ResourceDescriptor bigCompiled = chatModelDescriptorOf(plan, "big");
        assertThat(bigCompiled.<List<String>>getArgument("skills")).containsExactly("agent-skill");
        assertThat(BaseChatModelSetup.toSkillSourceSpecs(bigCompiled.getArgument("skills_sources")))
                .isEqualTo(reactSkills.getSources());

        // Judge model is untouched so validateJudge passes cleanly.
        ResourceDescriptor judgeCompiled = chatModelDescriptorOf(plan, "judge");
        assertThat((Object) judgeCompiled.getArgument("skills")).isNull();
        assertThat((Object) judgeCompiled.getArgument("skills_sources")).isNull();

        // addBuiltInTools saw bash on big and registered BashTool; load_skill is registered too.
        assertThat(plan.getResourceProviders().get(ResourceType.TOOL))
                .containsKeys(Skills.BASH_TOOL, Skills.LOAD_SKILL_TOOL);
    }

    @Test
    void validateJudgeRejectsSkillsSourcesOnJudgeModel() {
        Agent agent = new Agent();
        agent.addResource("small", ResourceType.CHAT_MODEL, chatModel(Map.of()));
        agent.addResource(
                "judge",
                ResourceType.CHAT_MODEL,
                chatModel(
                        Map.of(
                                "skills_sources",
                                Skills.fromLocalDir("/tmp/judge-skills").getSources())));
        agent.addResource(
                "router",
                ResourceType.MODEL_ROUTER,
                ModelRouter.of("small").strategy(Strategies.llm("judge")).build());

        assertThatThrownBy(() -> new AgentPlan(agent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("skills_sources");
    }

    @Test
    void rootSkillsDoNotLeakToSubAgentAndRootOnlyLocalizationHonorsShadowing() throws Exception {
        Skills rootSkills = Skills.fromLocalDir("/tmp/root-skills");
        Skills childSkills = Skills.fromLocalDir("/tmp/child-skills");

        // Child localizes 'shared' from <root> (skill-bearing) and 'plain' from <root>,
        // ignores 'midOnly' on intermediate parent (root-only runtime inheritance),
        // and respects local MODEL_ROUTER shadowing on 'shadowed'.
        ReActAgent child =
                ReActAgent.builder()
                        .modelRouter(rulesRouter("shared", "plain", "midOnly", "shadowed"))
                        .skills(childSkills)
                        .build();
        child.addResource("shadowed", ResourceType.MODEL_ROUTER, rulesRouter("shared"));

        Agent mid = new Agent();
        mid.addResource("midOnly", ResourceType.CHAT_MODEL, chatModel(Map.of("model", "mid")));
        mid.addResource("child", ResourceType.AGENT, childDescriptor(child));

        ReActAgent root =
                ReActAgent.builder()
                        .modelRouter(rulesRouter("shared"))
                        .skillNames(List.of("root-only-skill"))
                        .skills(rootSkills)
                        .build();
        root.addResource(
                "shared",
                ResourceType.CHAT_MODEL,
                chatModel(
                        Map.of(
                                "skills",
                                List.of("root-declared"),
                                "tools",
                                List.of(Skills.BASH_TOOL))));
        root.addResource("plain", ResourceType.CHAT_MODEL, chatModel(Map.of("model", "plain")));
        root.addResource(
                "shadowed", ResourceType.CHAT_MODEL, chatModel(Map.of("model", "root-shadow")));
        root.addResource("mid", ResourceType.AGENT, childDescriptor(mid));

        AgentPlan rootPlan = new AgentPlan(root);

        // Root's own candidate gets root-only-skill.
        assertThat(chatModelDescriptorOf(rootPlan, "shared").<List<String>>getArgument("skills"))
                .containsExactly("root-declared", "root-only-skill");

        AgentPlan midPlan = decodedChildPlan(rootPlan, "mid");
        AgentPlan childPlan = decodedChildPlan(midPlan, "child");

        // Child localized 'shared' from unaugmented <root> (no root-only-skill leak!).
        ResourceDescriptor childShared = chatModelDescriptorOf(childPlan, "shared");
        assertThat(childShared.<List<String>>getArgument("skills"))
                .containsExactly("root-declared");
        assertThat(BaseChatModelSetup.toSkillSourceSpecs(childShared.getArgument("skills_sources")))
                .isEqualTo(childSkills.getSources());

        // Child did NOT localize 'midOnly' (root-only lookup) or 'shadowed' (local router shadows
        // root).
        assertThat(childPlan.getResourceProviders().get(ResourceType.CHAT_MODEL))
                .containsKeys("shared", "plain")
                .doesNotContainKeys("midOnly", "shadowed");

        // Case 1(a): child has own Skills and localized skill-bearing 'shared' from <root>,
        // so <root> skills are prepended ahead of child skills.
        assertThat(skillsConfigOf(childPlan).getSources())
                .containsExactly(rootSkills.getSources().get(0), childSkills.getSources().get(0));

        // Localized 'shared' declares bash -> child plan registers BashTool too.
        assertThat(childPlan.getResourceProviders().get(ResourceType.TOOL))
                .containsKeys(Skills.BASH_TOOL, Skills.LOAD_SKILL_TOOL);
    }

    @Test
    void childSkillsMergeCases1PlainCase1BAndCase3() throws Exception {
        Skills rootSkills = Skills.fromLocalDir("/tmp/root-s");
        Skills childSkills = Skills.fromLocalDir("/tmp/child-s");

        // Case 1 plain: child has only Skills (no explicit skillNames) and localizes plain
        // candidate.
        ReActAgent childPlain =
                ReActAgent.builder().modelRouter(rulesRouter("plain")).skills(childSkills).build();
        // Case 1(b): child has BOTH explicit skillNames and Skills and localizes plain candidate.
        ReActAgent childBoth =
                ReActAgent.builder()
                        .modelRouter(rulesRouter("plain"))
                        .skillNames(List.of("from-root"))
                        .skills(childSkills)
                        .build();
        // Case 3: child has NO own Skills and localizes plain candidate via skillNames.
        ReActAgent childCase3 =
                ReActAgent.builder()
                        .modelRouter(rulesRouter("plain"))
                        .skillNames(List.of("from-root"))
                        .build();

        Agent root = new Agent();
        root.addResource("root_skills", ResourceType.SKILLS, rootSkills);
        root.addResource("plain", ResourceType.CHAT_MODEL, chatModel(Map.of("model", "p")));
        root.addResource("c_plain", ResourceType.AGENT, childDescriptor(childPlain));
        root.addResource("c_both", ResourceType.AGENT, childDescriptor(childBoth));
        root.addResource("c_case3", ResourceType.AGENT, childDescriptor(childCase3));

        AgentPlan rootPlan = new AgentPlan(root);

        // Case 1 plain: child _skills_config shadows <root> (does NOT merge rootSkills).
        assertThat(skillsConfigOf(decodedChildPlan(rootPlan, "c_plain")).getSources())
                .isEqualTo(childSkills.getSources());
        // Case 1(b): <root> skills prepended ahead of childSkills.
        assertThat(skillsConfigOf(decodedChildPlan(rootPlan, "c_both")).getSources())
                .containsExactly(rootSkills.getSources().get(0), childSkills.getSources().get(0));
        // Case 3: no synthetic _skills_config in child (inherits <root>._skills_config at runtime).
        assertThat(skillsConfigOf(decodedChildPlan(rootPlan, "c_case3"))).isNull();
    }

    @Test
    void pythonResourceProviderFlattensSkillSourceSpecForPemja() throws Exception {
        Skills skills = Skills.fromLocalDir("/tmp/pemja-skills");
        PythonResourceDescriptor descriptor =
                PythonResourceDescriptor.Builder.newBuilder("flink_agents.fake.FakeChatModel")
                        .addInitialArgument("skills_sources", skills.getSources())
                        .build();

        PythonResourceProvider provider =
                new PythonResourceProvider("py_model", ResourceType.CHAT_MODEL, descriptor);
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PyObject pyObj = mock(PyObject.class);
        when(adapter.initPythonResource(any(), any(), any(), any())).thenReturn(pyObj);
        provider.setPythonResourceAdapter(adapter);

        provider.provide(mock(ResourceContext.class));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> kwargsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(adapter)
                .initPythonResource(
                        eq("flink_agents.fake"),
                        eq("FakeChatModel"),
                        kwargsCaptor.capture(),
                        any());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> flattened =
                (List<Map<String, Object>>) kwargsCaptor.getValue().get("skills_sources");
        assertThat(flattened).hasSize(1);
        assertThat(flattened.get(0))
                .containsEntry("scheme", "local")
                .containsEntry("params", Map.of("path", "/tmp/pemja-skills"));
    }
}
