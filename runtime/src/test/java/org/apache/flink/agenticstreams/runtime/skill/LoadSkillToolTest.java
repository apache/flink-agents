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

import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.trace.ToolExecutionMetadataKeys;
import org.apache.flink.agenticstreams.runtime.resource.ResourceContextImpl;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoadSkillToolTest {

    private static ResourceContextImpl contextWithResources(
            BiFunction<String, ResourceType, Resource> getResource) {
        return new ResourceContextImpl(
                getResource,
                Thread.currentThread().getContextClassLoader(),
                () -> null,
                new org.apache.flink.agenticstreams.plan.AgentConfiguration());
    }

    private static ResourceContextImpl contextWithSkills() {
        Skills skills =
                Skills.fromLocalDir(
                        Path.of("src/test/resources/skills").toAbsolutePath().toString());
        Map<String, Resource> store = new HashMap<>();
        store.put(Skills.SKILLS_CONFIG, skills);
        return contextWithResources(
                (name, type) -> {
                    if (type == ResourceType.SKILLS) {
                        return store.get(name);
                    }
                    return null;
                });
    }

    private static LoadSkillTool tool(ResourceContextImpl ctx) {
        return new LoadSkillTool(
                new ResourceDescriptor(LoadSkillTool.class.getName(), Map.of()), ctx);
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
    void initializationFailuresReturnErrorResponsesOnRepeatedCalls() throws Exception {
        try (ResourceContextImpl ctx =
                contextWithResources((name, type) -> Skills.fromPackage("missing", "skills"))) {
            LoadSkillTool tool = tool(ctx);
            for (int attempt = 0; attempt < 2; attempt++) {
                ToolResponse response = tool.call(args("demo", null));
                assertTrue(response.isError());
                assertEquals(
                        "Failed to initialize skill manager: Failed to load skills from package:missing/skills",
                        response.getError());
            }
        }
    }

    @Test
    void initializationErrorResponseRedactsUrlCredentials() throws Exception {
        try (ResourceContextImpl ctx =
                contextWithResources(
                        (name, type) ->
                                new Skills(
                                        List.of(
                                                new SkillSourceSpec(
                                                        "url",
                                                        Map.of(
                                                                "url",
                                                                "https://user:password@example.com/skills.zip?token=secret#part")))))) {
            ToolResponse response = tool(ctx).call(args("demo", null));
            assertTrue(response.isError());
            assertEquals(
                    "Failed to initialize skill manager: Failed to load skills from url:https://example.com/skills.zip",
                    response.getError());
        }
    }

    @Test
    void unknownSkillReturnsAvailableList() {
        LoadSkillTool t = tool(contextWithSkills());
        ToolResponse resp = t.call(args("does-not-exist", null));
        assertTrue(resp.isError());
        String out = resp.getError();
        assertTrue(out.contains("not found"));
        assertTrue(out.contains("github"));
        assertTrue(out.contains("nano-banana-pro"));
    }

    @Test
    void defaultPathReturnsSkillContentEnvelope() {
        LoadSkillTool t = tool(contextWithSkills());
        ToolResponse resp = t.call(args("github", null));
        String out = resp.getText();
        assertTrue(out.startsWith("<skill_content name=\"github\">"));
        assertTrue(out.contains("# Skill: github"));
        assertTrue(out.contains("Base directory for this skill: "));
        assertTrue(out.contains("</skill_content>"));
    }

    @Test
    void resourcePathReturnsRawContent() {
        LoadSkillTool t = tool(contextWithSkills());
        ToolResponse resp = t.call(args("nano-banana-pro", "scripts/generate_image.py"));
        String out = resp.getText();
        // The script file should be returned verbatim (not wrapped in <skill_content>).
        assertTrue(!out.startsWith("<skill_content"));
        assertTrue(out.length() > 0);
    }

    @Test
    void executionMetadataDescribesRequestedSkillResource() {
        Map<String, Object> metadata =
                tool(contextWithSkills()).getToolExecutionMetadata(args("github", "README.md"));

        assertEquals("github", metadata.get(ToolExecutionMetadataKeys.SKILL_NAME));
        assertEquals(true, metadata.get(ToolExecutionMetadataKeys.SKILL_REGISTERED));
        assertEquals("README.md", metadata.get(ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH));
    }

    @Test
    void executionMetadataMarksUnknownSkillAsUnregistered() {
        Map<String, Object> metadata =
                tool(contextWithSkills()).getToolExecutionMetadata(args("does-not-exist", null));

        assertEquals("does-not-exist", metadata.get(ToolExecutionMetadataKeys.SKILL_NAME));
        assertEquals(false, metadata.get(ToolExecutionMetadataKeys.SKILL_REGISTERED));
    }

    @Test
    void executionMetadataNormalizesOmittedPathToSkillMd() {
        Map<String, Object> metadata =
                tool(contextWithSkills()).getToolExecutionMetadata(args("github", null));

        assertEquals("github", metadata.get(ToolExecutionMetadataKeys.SKILL_NAME));
        assertEquals("SKILL.md", metadata.get(ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH));
    }

    @Test
    void executionMetadataNormalizesExplicitNullPathToSkillMd() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("name", "github");
        parameters.put("path", null);

        Map<String, Object> metadata =
                tool(contextWithSkills()).getToolExecutionMetadata(new ToolParameters(parameters));

        assertEquals("github", metadata.get(ToolExecutionMetadataKeys.SKILL_NAME));
        assertEquals("SKILL.md", metadata.get(ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH));
    }

    @Test
    void explicitNullPathLoadsSkillContentEnvelope() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("name", "github");
        parameters.put("path", null);
        LoadSkillTool t = tool(contextWithSkills());

        ToolResponse resp = t.call(new ToolParameters(parameters));

        String out = resp.getText();
        assertTrue(out.startsWith("<skill_content name=\"github\">"));
    }

    @Test
    void missingResourceReportsAvailable() {
        LoadSkillTool t = tool(contextWithSkills());
        ToolResponse resp = t.call(args("nano-banana-pro", "no-such.txt"));
        assertTrue(resp.isError());
        String out = resp.getError();
        assertTrue(out.contains("Resource 'no-such.txt' not found"));
        assertTrue(out.contains("Available resources"));
    }

    @Test
    void noSkillsRegisteredReturnsFriendlyMessage() {
        // Empty resource context — no _skills_config registered.
        ResourceContextImpl ctx = contextWithResources((name, type) -> null);
        LoadSkillTool t = tool(ctx);
        ToolResponse resp = t.call(args("anything", null));
        assertTrue(resp.isError());
        assertEquals(
                "Skill manager not available. No skills have been registered.", resp.getError());
    }
}
