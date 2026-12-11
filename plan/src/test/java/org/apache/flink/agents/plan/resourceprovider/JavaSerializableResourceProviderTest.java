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
package org.apache.flink.agents.plan.resourceprovider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.flink.agents.api.function.PythonFunction;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.prompt.Prompt;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.resource.SerializableResource;
import org.apache.flink.agents.api.skills.Skills;
import org.apache.flink.agents.api.tools.VectorStoreSearchTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Tests for {@link JavaSerializableResourceProvider}. */
class JavaSerializableResourceProviderTest {

    static Stream<SerializableResource> resources() {
        return Stream.of(
                Prompt.fromText("Hello {name}"),
                Skills.fromLocalDir("skills"),
                new Hook(PythonFunction.of("example", "identity")),
                VectorStoreSearchTool.builder()
                        .name("search")
                        .description("Search documents")
                        .vectorStore("documents")
                        .build());
    }

    @ParameterizedTest
    @MethodSource("resources")
    void resourceJsonExcludesRuntimePropertiesAndRestoresConfiguration(
            SerializableResource resource) throws Exception {
        resource.setResourceContext(mock(ResourceContext.class));
        JavaSerializableResourceProvider registered =
                JavaSerializableResourceProvider.createResourceProvider(
                        "resource", resource.getResourceType(), resource);
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode payload = (ObjectNode) mapper.readTree(registered.getSerializedResource());
        assertThat(payload.has("resourceType")).isFalse();
        assertThat(payload.has("resourceContext")).isFalse();

        // Older payloads may contain these properties; the current context must win.
        ObjectNode legacyPayload = payload.deepCopy();
        legacyPayload.put("resourceType", resource.getResourceType().name());
        legacyPayload.putObject("resourceContext").put("obsolete", true);
        for (ObjectNode input : new ObjectNode[] {payload, legacyPayload}) {
            JavaSerializableResourceProvider restored =
                    new JavaSerializableResourceProvider(
                            registered.getName(),
                            registered.getType(),
                            registered.getModule(),
                            registered.getClazz(),
                            mapper.writeValueAsString(input));
            ResourceContext context = mock(ResourceContext.class);

            Resource provided = restored.provide(context);

            assertThat(provided).isExactlyInstanceOf(resource.getClass());
            assertThat(provided.getResourceType()).isEqualTo(registered.getType());
            assertThat(provided.getResourceContext()).isSameAs(context);
            assertThat(mapper.readTree(mapper.writeValueAsString(provided))).isEqualTo(payload);
        }
    }

    @Test
    void provideBindsResourceContextToRegisteredInstance() throws Exception {
        Prompt prompt = Prompt.fromText("Hello {name}");
        JavaSerializableResourceProvider provider =
                JavaSerializableResourceProvider.createResourceProvider(
                        "greeting", ResourceType.PROMPT, prompt);
        ResourceContext context = mock(ResourceContext.class);

        Resource provided = provider.provide(context);

        assertThat(provided).isSameAs(prompt);
        assertThat(provided.getResourceContext()).isSameAs(context);
    }
}
