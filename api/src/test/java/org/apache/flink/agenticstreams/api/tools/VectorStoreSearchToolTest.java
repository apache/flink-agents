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

package org.apache.flink.agenticstreams.api.tools;

import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests the public vector search tool descriptor builder. */
class VectorStoreSearchToolTest {
    private static VectorStoreSearchTool.Builder baseBuilder() {
        return VectorStoreSearchTool.builder()
                .name("search_docs")
                .description("Search the docs.")
                .vectorStore("knowledge_base");
    }

    @Test
    void buildsDescriptorWithDefaultLimit() {
        ResourceDescriptor descriptor = baseBuilder().build();
        assertThat(descriptor.getClazz()).isEqualTo(ResourceName.Tool.VECTOR_STORE_SEARCH);
        assertThat(descriptor.getInitialArguments())
                .isEqualTo(
                        Map.of(
                                "name",
                                "search_docs",
                                "description",
                                "Search the docs.",
                                "vector_store",
                                "knowledge_base",
                                "max_results",
                                3));
    }

    @Test
    void rejectsInvalidArguments() {
        assertThatThrownBy(() -> baseBuilder().name(null).build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("name");
        assertThatThrownBy(() -> baseBuilder().description(null).build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("description");
        assertThatThrownBy(() -> baseBuilder().vectorStore(null).build())
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("vectorStore");
        assertThatThrownBy(() -> baseBuilder().maxResults(0).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxResults");
        assertThatThrownBy(() -> baseBuilder().maxResults(-1).build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
