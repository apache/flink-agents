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

package org.apache.flink.agenticstreams.api.resource;

import org.apache.flink.agenticstreams.api.skills.SkillSourceSpec;
import org.apache.flink.agenticstreams.api.tools.Tool;

import java.util.Collections;
import java.util.List;
import java.util.function.BiFunction;

/** Resource context factories for tests that only need resource lookup. */
public final class TestResourceContexts {
    private TestResourceContexts() {}

    /**
     * Create a {@link ResourceContext} backed by the given resource lookup function. The skill
     * methods return empty defaults; subagent tool lookup is unsupported.
     */
    public static ResourceContext fromGetResource(
            BiFunction<String, ResourceType, Resource> getResource) {
        return new ResourceContext() {
            @Override
            public Resource getResource(String name, ResourceType type) {
                return getResource.apply(name, type);
            }

            @Override
            public Tool getSubagentTool(String subagentName) {
                throw new UnsupportedOperationException(
                        "Subagent tools are not supported by this context.");
            }

            @Override
            public String generateAvailableSkillsPrompt(List<String> skillNames) {
                return "";
            }

            @Override
            public List<String> getSkillDirs(List<String> skillNames) {
                return Collections.emptyList();
            }

            @Override
            public List<String> resolveSkillNamesForSources(List<SkillSourceSpec> sources) {
                return Collections.emptyList();
            }
        };
    }
}
