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

import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.TestResourceContexts;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.JavaSerializableResourceProvider;
import org.apache.flink.agenticstreams.plan.resourceprovider.ResourceProvider;
import org.apache.flink.agenticstreams.plan.tools.bash.BashTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentPlanDeclareSkillsTest {

    public static class SingleSkillsAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills mySkills() {
            return Skills.fromLocalDir("/tmp/skill-a", "/tmp/skill-b");
        }
    }

    public static class MultiSkillsAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills first() {
            return Skills.fromLocalDir("/tmp/skill-a", "/tmp/skill-b");
        }

        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills second() {
            return Skills.fromLocalDir("/tmp/skill-b", "/tmp/skill-c");
        }
    }

    public static class MultiSkillsUrlAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills first() {
            return Skills.fromUrl("https://a.example/x.zip", "https://b.example/x.zip");
        }

        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills second() {
            return Skills.fromUrl("https://b.example/x.zip", "https://c.example/x.zip");
        }
    }

    public static class MultiSkillsClasspathAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills first() {
            return Skills.fromClasspath("skills-a", "skills-b");
        }

        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills second() {
            return Skills.fromClasspath("skills-b", "skills-c");
        }
    }

    public static class MixedSchemeAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills locals() {
            return Skills.fromLocalDir("/tmp/skill-a");
        }

        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills urls() {
            return Skills.fromUrl("https://a.example/x.zip");
        }

        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills classpaths() {
            return Skills.fromClasspath("skills-a");
        }
    }

    public static class NoSkillsAgent extends Agent {}

    public static class CustomBashAgent extends SingleSkillsAgent {
        @org.apache.flink.agenticstreams.api.annotation.Tool(description = "Custom bash tool")
        public static String bash() {
            return "custom";
        }
    }

    @Test
    void singleSkillsRegistersConfigAndBuiltInTools() throws Exception {
        AgentPlan plan = new AgentPlan(new SingleSkillsAgent());
        Map<ResourceType, Map<String, ResourceProvider>> providers = plan.getResourceProviders();

        // Skills config under reserved name
        assertNotNull(providers.get(ResourceType.SKILLS));
        ResourceProvider configProvider =
                providers.get(ResourceType.SKILLS).get(Skills.SKILLS_CONFIG);
        assertNotNull(configProvider);
        assertTrue(configProvider instanceof JavaSerializableResourceProvider);

        // Skills register load_skill without implicitly registering bash.
        Map<String, ResourceProvider> tools = providers.get(ResourceType.TOOL);
        assertNotNull(tools);
        assertTrue(tools.get(Skills.LOAD_SKILL_TOOL) instanceof JavaResourceProvider);
        assertEquals(
                ResourceName.Tool.LOAD_SKILL,
                ((JavaResourceProvider) tools.get(Skills.LOAD_SKILL_TOOL))
                        .getDescriptor()
                        .getClazz());
        assertNull(tools.get(BashTool.TOOL_NAME));
    }

    @Test
    void multipleSkillsMethodsMergeLocalPathsWithDeduplication() throws Exception {
        Skills merged = mergedSkillsOf(new MultiSkillsAgent());
        assertEquals(
                java.util.Set.of(
                        new SkillSourceSpec("local", Map.of("path", "/tmp/skill-a")),
                        new SkillSourceSpec("local", Map.of("path", "/tmp/skill-b")),
                        new SkillSourceSpec("local", Map.of("path", "/tmp/skill-c"))),
                java.util.Set.copyOf(merged.getSources()));
    }

    @Test
    void multipleSkillsMethodsMergeUrlsWithDeduplication() throws Exception {
        Skills merged = mergedSkillsOf(new MultiSkillsUrlAgent());
        assertEquals(
                java.util.Set.of(
                        new SkillSourceSpec("url", Map.of("url", "https://a.example/x.zip")),
                        new SkillSourceSpec("url", Map.of("url", "https://b.example/x.zip")),
                        new SkillSourceSpec("url", Map.of("url", "https://c.example/x.zip"))),
                java.util.Set.copyOf(merged.getSources()));
    }

    @Test
    void multipleSkillsMethodsMergeClasspathResourcesWithDeduplication() throws Exception {
        Skills merged = mergedSkillsOf(new MultiSkillsClasspathAgent());
        assertEquals(
                java.util.Set.of(
                        new SkillSourceSpec("classpath", Map.of("resource", "skills-a")),
                        new SkillSourceSpec("classpath", Map.of("resource", "skills-b")),
                        new SkillSourceSpec("classpath", Map.of("resource", "skills-c"))),
                java.util.Set.copyOf(merged.getSources()));
    }

    @Test
    void threeSchemeMixMergesInLexicalKeyOrder() throws Exception {
        // MixedSchemeAgent's @Skills methods are classpaths/locals/urls — merging by sorted
        // method name fixes the source order regardless of getDeclaredMethods()'s whims.
        Skills merged = mergedSkillsOf(new MixedSchemeAgent());
        assertEquals(
                java.util.List.of(
                        new SkillSourceSpec("classpath", Map.of("resource", "skills-a")),
                        new SkillSourceSpec("local", Map.of("path", "/tmp/skill-a")),
                        new SkillSourceSpec("url", Map.of("url", "https://a.example/x.zip"))),
                merged.getSources());
    }

    @Test
    void noSkillsLeavesNoConfigProvider() throws Exception {
        AgentPlan plan = new AgentPlan(new NoSkillsAgent());
        Map<String, ResourceProvider> skillsMap =
                plan.getResourceProviders().getOrDefault(ResourceType.SKILLS, Map.of());
        assertNull(skillsMap.get(Skills.SKILLS_CONFIG));
        Map<String, ResourceProvider> tools =
                plan.getResourceProviders().getOrDefault(ResourceType.TOOL, Map.of());
        assertNull(tools.get(Skills.LOAD_SKILL_TOOL));
        assertNull(tools.get(BashTool.TOOL_NAME));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelDeclarationRegistersBashWithoutInstantiatingModel(boolean python) throws Exception {
        for (Agent agent :
                List.of(new NoSkillsAgent(), new SingleSkillsAgent(), new CustomBashAgent())) {
            agent.addResource(
                    "model",
                    ResourceType.CHAT_MODEL,
                    python
                            ? new PythonResourceDescriptor(
                                    "unavailable",
                                    "Model",
                                    Map.of("tools", List.of(BashTool.TOOL_NAME)))
                            : new ResourceDescriptor(
                                    "unavailable.Model",
                                    Map.of("tools", List.of(BashTool.TOOL_NAME))));
            ResourceProvider provider =
                    new AgentPlan(agent)
                            .getResourceProviders()
                            .get(ResourceType.TOOL)
                            .get(BashTool.TOOL_NAME);
            if (agent instanceof CustomBashAgent) {
                assertTrue(provider instanceof JavaSerializableResourceProvider);
            } else {
                assertEquals(
                        ResourceName.Tool.BASH,
                        ((JavaResourceProvider) provider).getDescriptor().getClazz());
            }
        }
    }

    @Test
    void explicitBashRegistrationIsPreserved() throws Exception {
        ResourceProvider provider =
                new AgentPlan(new CustomBashAgent())
                        .getResourceProviders()
                        .get(ResourceType.TOOL)
                        .get(BashTool.TOOL_NAME);
        assertTrue(provider instanceof JavaSerializableResourceProvider);
    }

    @Test
    void programmaticSkillsAddResourceParticipates() throws Exception {
        Agent agent = new NoSkillsAgent();
        agent.addResource("more", ResourceType.SKILLS, Skills.fromLocalDir("/tmp/skill-d"));
        Skills merged = mergedSkillsOf(agent);
        assertEquals(
                List.of(new SkillSourceSpec("local", Map.of("path", "/tmp/skill-d"))),
                merged.getSources());
    }

    @Test
    void annotationSkillsAreSortedByNameBeforeAgentAddResourceSources() throws Exception {
        // Agent with @Skills methods declared as zSkills, aSkills, mSkills (declaration order
        // is non-deterministic across JDKs). The merged sources must appear in sorted-method-name
        // order (aSkills, mSkills, zSkills) before agent.addResource sources.
        Agent agent = new AnnotationOrderAgent();
        agent.addResource("extra", ResourceType.SKILLS, Skills.fromLocalDir("/tmp/skill-extra"));
        Skills merged = mergedSkillsOf(agent);
        assertEquals(
                List.of(
                        new SkillSourceSpec("local", Map.of("path", "/tmp/m-skill-a")),
                        new SkillSourceSpec("local", Map.of("path", "/tmp/m-skill-b")),
                        new SkillSourceSpec("local", Map.of("path", "/tmp/z-skill-a")),
                        new SkillSourceSpec("local", Map.of("path", "/tmp/skill-extra"))),
                merged.getSources());
    }

    @Test
    void agentLevelSkillsOverrideEnvironmentLevelBySourceOrder() throws Exception {
        // Environment skills come before agent skills in the merged sources list so that
        // agent-level sources win on duplicate skill names (SkillManager last-write-wins).
        Agent agent = new NoSkillsAgent();
        // Simulate environment-level skills via addResourcesIfAbsent.
        Map<ResourceType, Map<String, Object>> envResources = new HashMap<>();
        Map<String, Object> envSkills = new LinkedHashMap<>();
        envSkills.put("env-skills", Skills.fromLocalDir("/tmp/env-skill"));
        envResources.put(ResourceType.SKILLS, envSkills);
        agent.addResourcesIfAbsent(envResources);
        // Agent-level skills added afterwards.
        agent.addResource(
                "agent-skills", ResourceType.SKILLS, Skills.fromLocalDir("/tmp/agent-skill"));
        Skills merged = mergedSkillsOf(agent);
        assertEquals(
                List.of(
                        new SkillSourceSpec("local", Map.of("path", "/tmp/env-skill")),
                        new SkillSourceSpec("local", Map.of("path", "/tmp/agent-skill"))),
                merged.getSources());
    }

    @Test
    void agentLevelSkillsWinOnSameNameCollision() throws Exception {
        // addResourcesIfAbsent merges environment resources without overwriting an agent-level
        // entry registered under the same name, so the agent's sources survive the merge.
        Agent agent = new NoSkillsAgent();
        agent.addResource("skills", ResourceType.SKILLS, Skills.fromLocalDir("/tmp/agent-skill"));
        Map<ResourceType, Map<String, Object>> envResources = new HashMap<>();
        Map<String, Object> envSkills = new LinkedHashMap<>();
        envSkills.put("skills", Skills.fromLocalDir("/tmp/env-skill"));
        envResources.put(ResourceType.SKILLS, envSkills);
        agent.addResourcesIfAbsent(envResources);

        Skills merged = mergedSkillsOf(agent);
        assertEquals(
                List.of(new SkillSourceSpec("local", Map.of("path", "/tmp/agent-skill"))),
                merged.getSources());
    }

    @Test
    void environmentEntriesKeepTheirOrderWhenTheAgentOverridesOneOfThem() throws Exception {
        // The agent wins on duplicates, and its entry has to stay last: overwriting the
        // environment entry in place would leave the agent's source early in the flattened order,
        // so the environment's "a" declaration would end up last and win instead.
        Agent agent = new NoSkillsAgent();
        agent.addResource("z", ResourceType.SKILLS, Skills.fromLocalDir("/tmp/z-agent"));
        Map<ResourceType, Map<String, Object>> envResources = new HashMap<>();
        Map<String, Object> envSkills = new LinkedHashMap<>();
        envSkills.put("z", Skills.fromLocalDir("/tmp/z-env"));
        envSkills.put("a", Skills.fromLocalDir("/tmp/a-env"));
        envResources.put(ResourceType.SKILLS, envSkills);

        agent.addResourcesIfAbsent(envResources);

        Skills merged = mergedSkillsOf(agent);
        assertEquals(
                List.of(
                        new SkillSourceSpec("local", Map.of("path", "/tmp/a-env")),
                        new SkillSourceSpec("local", Map.of("path", "/tmp/z-agent"))),
                merged.getSources());
    }

    @Test
    void agentAddResourceSkillsOverrideAnnotationSkillsByNameAndMoveLast() throws Exception {
        // @Skills methods are seeded first, sorted by method name. A programmatic SKILLS resource
        // reusing one of those names has to move behind the remaining annotation entries, because
        // the flattened source order decides which declaration wins.
        Agent agent = new AnnotationCollisionAgent();
        agent.addResource("alpha", ResourceType.SKILLS, Skills.fromLocalDir("/tmp/prog-alpha"));

        Skills merged = mergedSkillsOf(agent);
        assertEquals(
                List.of(
                        new SkillSourceSpec("local", Map.of("path", "/tmp/ann-beta")),
                        new SkillSourceSpec("local", Map.of("path", "/tmp/prog-alpha"))),
                merged.getSources());
    }

    public static class AnnotationCollisionAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills alpha() {
            return Skills.fromLocalDir("/tmp/ann-alpha");
        }

        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills beta() {
            return Skills.fromLocalDir("/tmp/ann-beta");
        }
    }

    public static class AnnotationOrderAgent extends Agent {
        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills zSkills() {
            return Skills.fromLocalDir("/tmp/z-skill-a");
        }

        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills aSkills() {
            return Skills.fromLocalDir("/tmp/m-skill-a");
        }

        @org.apache.flink.agenticstreams.api.annotation.Skills
        public static Skills mSkills() {
            return Skills.fromLocalDir("/tmp/m-skill-b");
        }
    }

    private static Skills mergedSkillsOf(Agent agent) throws Exception {
        AgentPlan plan = new AgentPlan(agent);
        ResourceProvider configProvider =
                plan.getResourceProviders().get(ResourceType.SKILLS).get(Skills.SKILLS_CONFIG);
        return (Skills)
                ((JavaSerializableResourceProvider) configProvider)
                        .provide(TestResourceContexts.fromGetResource((n, t) -> null));
    }
}
