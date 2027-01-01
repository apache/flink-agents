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

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parser that splits a {@code SKILL.md} file into YAML frontmatter and markdown body, then
 * constructs an {@link AgentSkill}.
 *
 * <p>Mirrors the Python {@code flink_agentic_streams.runtime.skill.skill_parser}.
 */
public final class SkillParser {

    // Consume whole delimiter lines and any following blank lines, preserving body indentation.
    private static final Pattern DELIMITER =
            Pattern.compile(
                    "(?:\\A|(?<=[\\r\\n]))---[ \\t]*(?:\\r\\n?|\\n|\\z)"
                            + "(?:[ \\t]*(?:\\r\\n?|\\n))*+");

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private SkillParser() {}

    /** Result of splitting a markdown file. */
    public static final class ParsedMarkdown {
        public final Map<String, Object> metadata;
        public final String content;

        public ParsedMarkdown(Map<String, Object> metadata, String content) {
            this.metadata = metadata == null ? Collections.emptyMap() : metadata;
            this.content = content == null ? "" : content;
        }
    }

    /** Split the markdown into YAML frontmatter and the remaining body. */
    public static ParsedMarkdown parseMarkdown(String markdown) {
        if (markdown == null || markdown.isEmpty()) {
            return new ParsedMarkdown(Collections.emptyMap(), "");
        }
        Matcher delimiter = DELIMITER.matcher(markdown);
        if (!delimiter.lookingAt()) {
            return new ParsedMarkdown(Collections.emptyMap(), markdown);
        }
        int start = delimiter.end();
        if (!delimiter.find()) {
            return new ParsedMarkdown(Collections.emptyMap(), markdown);
        }
        String yaml = markdown.substring(start, delimiter.start()).trim();
        String body = markdown.substring(delimiter.end());
        if (yaml.isEmpty()) {
            return new ParsedMarkdown(Collections.emptyMap(), body);
        }
        try (JsonParser parser = YAML.createParser(yaml)) {
            JsonToken first = parser.nextToken();
            if (first == null || first == JsonToken.VALUE_NULL) {
                return new ParsedMarkdown(Collections.emptyMap(), body);
            }
            if (first != JsonToken.START_OBJECT) {
                throw new IllegalArgumentException(
                        "Invalid YAML frontmatter syntax: expected a YAML mapping.");
            }
            Map<String, Object> metadata =
                    YAML.readValue(parser, new TypeReference<Map<String, Object>>() {});
            return new ParsedMarkdown(metadata, body);
        } catch (IOException e) {
            throw new IllegalArgumentException(
                    "Invalid YAML frontmatter syntax: " + e.getMessage(), e);
        }
    }

    /** Parse a SKILL.md content into an {@link AgentSkill}. */
    public static AgentSkill parseSkill(String skillMdContent) {
        ParsedMarkdown parsed = parseMarkdown(skillMdContent);
        Map<String, Object> metadata = parsed.metadata;

        Object name = metadata.get("name");
        if (!(name instanceof String) || ((String) name).isBlank()) {
            throw new IllegalArgumentException(
                    "The SKILL.md must have a YAML frontmatter including 'name' field.");
        }
        Object description = metadata.get("description");
        if (!(description instanceof String) || ((String) description).isBlank()) {
            throw new IllegalArgumentException(
                    "The SKILL.md must have a YAML frontmatter including 'description' field.");
        }
        if (parsed.content.isBlank()) {
            throw new IllegalArgumentException(
                    "The SKILL.md must have a markdown content after YAML frontmatter.");
        }

        Object license = metadata.get("license");
        Object compatibility = metadata.get("compatibility");
        Object inner = metadata.get("metadata");
        Map<String, String> innerMetadata = null;
        if (inner instanceof Map) {
            innerMetadata = new HashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) inner).entrySet()) {
                innerMetadata.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }

        return new AgentSkill(
                ((String) name).strip(),
                ((String) description).strip(),
                parsed.content,
                license == null ? null : license.toString(),
                compatibility == null ? null : compatibility.toString(),
                innerMetadata);
    }
}
