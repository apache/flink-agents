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

package org.apache.flink.agenticstreams.runtime.skill;

import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.trace.ToolExecutionMetadataKeys;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoadSkillToolTest {

    private ResourceCache cache;

    @AfterEach
    void closeCache() throws Exception {
        if (cache != null) {
            cache.close();
        }
    }

    private LoadSkillTool openTool(Agent agent) throws Exception {
        cache = new ResourceCache(new AgentPlan(agent).getResourceProviders());
        return (LoadSkillTool) cache.getResource(Skills.LOAD_SKILL_TOOL, ResourceType.TOOL);
    }

    private LoadSkillTool toolWithSkills() throws Exception {
        Skills skills =
                Skills.fromLocalDir(
                        Path.of("src/test/resources/skills").toAbsolutePath().toString());
        return openTool(new Agent().addResource("local", ResourceType.SKILLS, skills));
    }

    private static ToolParameters args(String name, String path) {
        Map<String, Object> m = new HashMap<>();
        m.put("name", name);
        if (path != null) {
            m.put("path", path);
        }
        return new ToolParameters(m);
    }

    @Test
    void workerCanCallLoadSkillDirectlyAfterLookup() throws Exception {
        Tool tool = toolWithSkills();
        ToolResponse response =
                CompletableFuture.supplyAsync(() -> tool.call(args("github", null)))
                        .get(5, TimeUnit.SECONDS);
        assertFalse(response.isError(), response.getError());
        assertTrue(response.getText().contains("# Skill: github"));
    }

    @Test
    void openingLoadSkillReportsInvalidSourceWithoutCredentials() {
        String url = "https://user:password@example.com/skills.zip?token=secret#part";
        Skills skills = new Skills(List.of(new SkillSourceSpec("url", Map.of("url", url))));
        Agent agent = new Agent().addResource("remote", ResourceType.SKILLS, skills);
        IllegalStateException error =
                assertThrows(IllegalStateException.class, () -> openTool(agent));
        assertEquals(
                "Failed to load skills from url:https://example.com/skills.zip",
                error.getMessage());
    }

    @Test
    void unknownSkillReturnsAvailableList() throws Exception {
        LoadSkillTool t = toolWithSkills();
        ToolResponse resp = t.call(args("does-not-exist", null));
        assertTrue(resp.isError());
        String out = resp.getError();
        assertTrue(out.contains("not found"));
        assertTrue(out.contains("github"));
        assertTrue(out.contains("nano-banana-pro"));
    }

    @Test
    void defaultPathReturnsSkillContentEnvelope() throws Exception {
        LoadSkillTool t = toolWithSkills();
        ToolResponse resp = t.call(args("github", null));
        String out = resp.getText();
        assertTrue(out.startsWith("<skill_content name=\"github\">"));
        assertTrue(out.contains("# Skill: github"));
        assertTrue(out.contains("Base directory for this skill: "));
        assertTrue(out.contains("</skill_content>"));
    }

    @Test
    void resourcePathReturnsRawContent() throws Exception {
        LoadSkillTool t = toolWithSkills();
        ToolResponse resp = t.call(args("nano-banana-pro", "scripts/generate_image.py"));
        String out = resp.getText();
        // The script file should be returned verbatim (not wrapped in <skill_content>).
        assertTrue(!out.startsWith("<skill_content"));
        assertTrue(out.length() > 0);
    }

    @Test
    void executionMetadataDescribesRequestedSkillResource() throws Exception {
        Map<String, Object> metadata =
                toolWithSkills().getToolExecutionMetadata(args("github", "README.md"));

        assertEquals("github", metadata.get(ToolExecutionMetadataKeys.SKILL_NAME));
        assertEquals(true, metadata.get(ToolExecutionMetadataKeys.SKILL_REGISTERED));
        assertEquals("README.md", metadata.get(ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH));
    }

    @Test
    void executionMetadataMarksUnknownSkillAsUnregistered() throws Exception {
        Map<String, Object> metadata =
                toolWithSkills().getToolExecutionMetadata(args("does-not-exist", null));

        assertEquals("does-not-exist", metadata.get(ToolExecutionMetadataKeys.SKILL_NAME));
        assertEquals(false, metadata.get(ToolExecutionMetadataKeys.SKILL_REGISTERED));
    }

    @Test
    void executionMetadataNormalizesOmittedPathToSkillMd() throws Exception {
        Map<String, Object> metadata =
                toolWithSkills().getToolExecutionMetadata(args("github", null));

        assertEquals("github", metadata.get(ToolExecutionMetadataKeys.SKILL_NAME));
        assertEquals("SKILL.md", metadata.get(ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH));
    }

    @Test
    void executionMetadataNormalizesExplicitNullPathToSkillMd() throws Exception {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("name", "github");
        parameters.put("path", null);

        Map<String, Object> metadata =
                toolWithSkills().getToolExecutionMetadata(new ToolParameters(parameters));

        assertEquals("github", metadata.get(ToolExecutionMetadataKeys.SKILL_NAME));
        assertEquals("SKILL.md", metadata.get(ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH));
    }

    @Test
    void explicitNullPathLoadsSkillContentEnvelope() throws Exception {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("name", "github");
        parameters.put("path", null);
        LoadSkillTool t = toolWithSkills();

        ToolResponse resp = t.call(new ToolParameters(parameters));

        String out = resp.getText();
        assertTrue(out.startsWith("<skill_content name=\"github\">"));
    }

    @Test
    void missingResourceReportsAvailable() throws Exception {
        LoadSkillTool t = toolWithSkills();
        ToolResponse resp = t.call(args("nano-banana-pro", "no-such.txt"));
        assertTrue(resp.isError());
        String out = resp.getError();
        assertTrue(out.contains("Resource 'no-such.txt' not found"));
        assertTrue(out.contains("Available resources"));
    }

    @Test
    void noSkillsRegisteredReturnsFriendlyMessage() throws Exception {
        Agent agent =
                new Agent()
                        .addResource(
                                Skills.LOAD_SKILL_TOOL,
                                ResourceType.TOOL,
                                new ResourceDescriptor(ResourceName.Tool.LOAD_SKILL, Map.of()));
        ToolResponse resp = openTool(agent).call(args("anything", null));
        assertTrue(resp.isError());
        assertEquals(
                "Skill manager not available. No skills have been registered.", resp.getError());
    }
}
