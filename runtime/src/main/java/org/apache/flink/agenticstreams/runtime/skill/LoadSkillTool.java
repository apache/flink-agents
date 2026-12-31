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

import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolExecutionMetadataProvider;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.api.trace.ToolExecutionMetadataKeys;
import org.apache.flink.agenticstreams.runtime.resource.ResourceContextImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Built-in tool that returns the body of a SKILL.md (default) or a specific bundled resource.
 *
 * <p>Mirrors the Python {@code flink_agentic_streams.runtime.skill.skill_tools.LoadSkillTool}.
 * Auto-loaded by {@code AgentPlan.addSkills} when an agent declares any {@code @Skills} method.
 */
public class LoadSkillTool extends Tool implements ToolExecutionMetadataProvider {

    private static final Logger LOG = LoggerFactory.getLogger(LoadSkillTool.class);

    private static final String DESCRIPTION =
            "Load a skill's content or a specific resource. Use this to access skill instructions and resources.";

    private static final String INPUT_SCHEMA =
            "{\"type\":\"object\","
                    + "\"properties\":{"
                    + "\"name\":{\"type\":\"string\","
                    + "\"description\":\"The name of the skill to load (e.g., 'pdf-processing').\"},"
                    + "\"path\":{\"type\":\"string\","
                    + "\"description\":\"Optional path to a specific resource within the skill. If not provided, returns the full SKILL.md content.\","
                    + "\"default\":\"SKILL.md\"}},"
                    + "\"required\":[\"name\"]}";

    public LoadSkillTool(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(new ToolMetadata("load_skill", DESCRIPTION, INPUT_SCHEMA));
        this.resourceContext = resourceContext;
    }

    @Override
    public void open() throws Exception {
        // Resolve skills on the action thread before a worker can call this tool.
        resolveSkillManager();
    }

    @Override
    public ToolType getToolType() {
        return ToolType.FUNCTION;
    }

    @Override
    public Map<String, Object> getToolExecutionMetadata(ToolParameters parameters) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (parameters.hasParameter("name")) {
            String skillName = String.valueOf(parameters.getParameter("name"));
            metadata.put(ToolExecutionMetadataKeys.SKILL_NAME, skillName);
            metadata.put(ToolExecutionMetadataKeys.SKILL_REGISTERED, isRegisteredSkill(skillName));
        }
        metadata.put(
                ToolExecutionMetadataKeys.SKILL_RESOURCE_PATH, normalizeResourcePath(parameters));
        return metadata;
    }

    @Override
    public ToolResponse call(ToolParameters parameters) {
        String name = parameters.getParameter("name", String.class);
        String path = normalizeResourcePath(parameters);

        SkillManager manager;
        try {
            manager = resolveSkillManager();
        } catch (Exception e) {
            LOG.warn("Failed to initialize skill manager", e);
            return ToolResponse.error("Failed to initialize skill manager: " + e.getMessage());
        }
        if (manager == null) {
            return ToolResponse.error(
                    "Skill manager not available. No skills have been registered.");
        }

        AgentSkill skill;
        try {
            skill = manager.getSkill(name);
        } catch (IllegalArgumentException e) {
            List<String> available = manager.getAllSkillNames();
            String availableStr =
                    available.isEmpty() ? "No skills available." : String.join(", ", available);
            return ToolResponse.error(
                    "Skill '" + name + "' not found. Available skills: " + availableStr);
        }

        if (path == null || "SKILL.md".equals(path)) {
            Path skillDir = manager.getSkillDir(name);
            if (skillDir != null) {
                StringBuilder files = new StringBuilder();
                for (String rel : skill.getResourcePaths()) {
                    files.append("<file>")
                            .append(skillDir.resolve(rel))
                            .append("</file>")
                            .append('\n');
                }
                String filesSection = files.length() == 0 ? "" : files.toString().stripTrailing();
                return ToolResponse.text(
                        "<skill_content name=\""
                                + name
                                + "\">\n"
                                + "# Skill: "
                                + name
                                + "\n\n"
                                + skill.getContent().strip()
                                + "\n\n"
                                + "Base directory for this skill: "
                                + skillDir
                                + "\n"
                                + "Relative paths in this skill are relative to this base directory.\n"
                                + "<skill_files>\n"
                                + filesSection
                                + "\n</skill_files>\n"
                                + "</skill_content>");
            }
            return ToolResponse.text(skill.getContent());
        }

        String content = skill.getResource(path);
        if (content == null) {
            return ToolResponse.error(
                    "Resource '"
                            + path
                            + "' not found in skill '"
                            + name
                            + "', Available resources: "
                            + skill.getResourcePaths());
        }
        return ToolResponse.text(content);
    }

    private SkillManager resolveSkillManager() throws Exception {
        if (resourceContext instanceof ResourceContextImpl) {
            return ((ResourceContextImpl) resourceContext).getSkillManager();
        }
        return null;
    }

    private boolean isRegisteredSkill(String skillName) {
        try {
            SkillManager manager = resolveSkillManager();
            return manager != null && manager.getAllSkillNames().contains(skillName);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String normalizeResourcePath(ToolParameters parameters) {
        if (parameters == null || !parameters.hasParameter("path")) {
            return "SKILL.md";
        }
        String path = parameters.getParameter("path", String.class);
        return path == null ? "SKILL.md" : path;
    }
}
