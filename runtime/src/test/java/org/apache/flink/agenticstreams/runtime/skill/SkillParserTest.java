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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillParserTest {

    @Test
    void parseMarkdownSplitsFrontmatterFromBody() {
        String md =
                "---\n"
                        + "name: my-skill\n"
                        + "description: Does X\n"
                        + "---\n"
                        + "# Body\n"
                        + "Some markdown.\n";
        SkillParser.ParsedMarkdown parsed = SkillParser.parseMarkdown(md);
        assertEquals("my-skill", parsed.metadata.get("name"));
        assertEquals("Does X", parsed.metadata.get("description"));
        assertTrue(parsed.content.startsWith("# Body"));
    }

    @Test
    void parseMarkdownNoFrontmatterReturnsRawContent() {
        String md = "# Just a body\nNo frontmatter.";
        SkillParser.ParsedMarkdown parsed = SkillParser.parseMarkdown(md);
        assertTrue(parsed.metadata.isEmpty());
        assertEquals(md, parsed.content);
    }

    @Test
    void parseMarkdownHandlesCrlfLineEndings() {
        String md = "---\r\nname: x\r\ndescription: y\r\n---\r\n\r\n    Body\r\n";
        SkillParser.ParsedMarkdown parsed = SkillParser.parseMarkdown(md);
        assertEquals("x", parsed.metadata.get("name"));
        assertEquals("    Body\r\n", parsed.content);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Use --- here", "\"Use --- here\""})
    void parseSkillPreservesInlineDashes(String description) {
        String md = "---\nname: x\ndescription: " + description + "\n---\n# Body\n";
        AgentSkill skill = SkillParser.parseSkill(md);
        assertEquals("Use --- here", skill.getDescription());
        assertEquals("# Body\n", skill.getContent());
    }

    @Test
    void parseMarkdownOnlyClosesOnStandaloneDashes() {
        String md =
                "---\nname: x\ndescription: |\n  First\n  ---\n  Last\n"
                        + "note: \"one\n---extra\ntwo\"\n--- \t\n# Body\n---\n";
        SkillParser.ParsedMarkdown parsed = SkillParser.parseMarkdown(md);
        assertEquals("First\n---\nLast\n", parsed.metadata.get("description"));
        assertEquals("one ---extra two", parsed.metadata.get("note"));
        assertEquals("# Body\n---\n", parsed.content);
    }

    @Test
    void parseMarkdownLeavesUnclosedFrontmatterIntact() {
        String md = "---\nname: x\n---extra\nBody";
        SkillParser.ParsedMarkdown parsed = SkillParser.parseMarkdown(md);
        assertTrue(parsed.metadata.isEmpty());
        assertEquals(md, parsed.content);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "# comment\n"})
    void parseMarkdownAllowsEmptyMetadata(String frontmatter) {
        String body = "# One\n---\n# Two\n";
        String md = "---\n" + frontmatter + "---\n" + body;
        SkillParser.ParsedMarkdown parsed = SkillParser.parseMarkdown(md);
        assertTrue(parsed.metadata.isEmpty());
        assertEquals(body, parsed.content);
        IllegalArgumentException ex =
                assertThrows(IllegalArgumentException.class, () -> SkillParser.parseSkill(md));
        assertTrue(ex.getMessage().contains("name"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"- a\n- b", "just a scalar", "42"})
    void parseMarkdownRejectsNonMappingMetadata(String frontmatter) {
        String md = "---\n" + frontmatter + "\n---\nBody";
        IllegalArgumentException ex =
                assertThrows(IllegalArgumentException.class, () -> SkillParser.parseMarkdown(md));
        assertTrue(ex.getMessage().contains("YAML mapping"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "name: 123\ndescription: y",
                "name: x\ndescription: true",
                "name: '   '\ndescription: y",
                "name: x\ndescription: '\u3000'"
            })
    void parseSkillRejectsInvalidRequiredFields(String metadata) {
        String md = "---\n" + metadata + "\n---\nBody";
        assertThrows(IllegalArgumentException.class, () -> SkillParser.parseSkill(md));
    }

    @Test
    void parseSkillRequiresName() {
        String md = "---\ndescription: y\n---\nBody\n";
        IllegalArgumentException ex =
                assertThrows(IllegalArgumentException.class, () -> SkillParser.parseSkill(md));
        assertTrue(ex.getMessage().contains("name"));
    }

    @Test
    void parseSkillRequiresDescription() {
        String md = "---\nname: x\n---\nBody\n";
        IllegalArgumentException ex =
                assertThrows(IllegalArgumentException.class, () -> SkillParser.parseSkill(md));
        assertTrue(ex.getMessage().contains("description"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "\n", "\n  \t "})
    void parseSkillRequiresBody(String suffix) {
        String md = "---\nname: x\ndescription: y\n---" + suffix;
        IllegalArgumentException ex =
                assertThrows(IllegalArgumentException.class, () -> SkillParser.parseSkill(md));
        assertTrue(ex.getMessage().contains("markdown content"));
    }

    @Test
    void parseSkillSurfacesYamlSyntaxError() {
        String md = "---\nname: x\n  bad-indent: : :\n---\nBody\n";
        IllegalArgumentException ex =
                assertThrows(IllegalArgumentException.class, () -> SkillParser.parseSkill(md));
        assertTrue(ex.getMessage().startsWith("Invalid YAML frontmatter syntax"));
    }

    @Test
    void parseSkillTrimsNameAndDescription() {
        String md =
                "---\nname: \"  trimmed-name  \"\ndescription: \"  trimmed desc  \"\n---\nBody\n";
        AgentSkill skill = SkillParser.parseSkill(md);
        assertEquals("trimmed-name", skill.getName());
        assertEquals("trimmed desc", skill.getDescription());
    }

    @Test
    void parseSkillCarriesOptionalFields() {
        String md =
                "---\n"
                        + "name: test\n"
                        + "description: Does X\n"
                        + "license: Apache-2.0\n"
                        + "compatibility: macOS, Linux\n"
                        + "metadata:\n"
                        + "  author: alice\n"
                        + "  version: \"1.2\"\n"
                        + "---\n"
                        + "# Body\n";
        AgentSkill skill = SkillParser.parseSkill(md);
        assertEquals("Apache-2.0", skill.getLicense());
        assertEquals("macOS, Linux", skill.getCompatibility());
        assertNotNull(skill.getMetadata());
        assertEquals("alice", skill.getMetadata().get("author"));
        assertEquals("1.2", skill.getMetadata().get("version"));
    }
}
