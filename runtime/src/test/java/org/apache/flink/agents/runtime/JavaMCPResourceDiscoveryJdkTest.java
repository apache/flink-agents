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
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.flink.agents.runtime;

import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceName;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.plan.resourceprovider.JavaResourceProvider;
import org.apache.flink.agents.plan.resourceprovider.ResourceProvider;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agents.api.resource.ResourceType.MCP_SERVER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Tests the JDK 17+ execution guard without depending on the bundled MCP class. */
class JavaMCPResourceDiscoveryJdkTest {

    private static final String BUILT_IN_JAVA_MCP_SERVER_CLASS = ResourceName.McpServer.MCP_SERVER;

    private static ResourceCache cache(JavaResourceProvider provider) {
        Map<ResourceType, Map<String, ResourceProvider>> providers = new HashMap<>();
        Map<String, ResourceProvider> servers = new HashMap<>();
        servers.put(provider.getName(), provider);
        providers.put(MCP_SERVER, servers);
        return new ResourceCache(providers);
    }

    @Test
    void bundledJavaMCPRequiresJava17BeforeClassLoading() {
        assumeTrue(
                Runtime.version().feature() < 17,
                "the built-in Java MCP server guard only rejects below JDK 17");
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(BUILT_IN_JAVA_MCP_SERVER_CLASS)
                        .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                        .build();
        ResourceCache cache = cache(new JavaResourceProvider("bundled", MCP_SERVER, descriptor));

        // Below 17 the guard must fail before the built-in class is loaded, even when the
        // Python-built plan named the built-in implementation. No endpoint is contacted.
        assertThatThrownBy(() -> cache.initializeResourceScope(null))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage(
                        "The built-in Java MCP server 'bundled' requires JDK 17+."
                                + " Run this job on JDK 17+ or declare a Python MCP server.");
    }

    @Test
    void guardAllowsBundledJavaMCPOnJava17() throws Exception {
        assumeTrue(
                Runtime.version().feature() >= 17,
                "the built-in Java MCP server guard only rejects below JDK 17");
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(BUILT_IN_JAVA_MCP_SERVER_CLASS)
                        .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                        .build();
        // Stub the provide step: the guard only inspects the descriptor, so a provider that
        // returns a loadable server verifies that discovery proceeds on JDK 17+ without
        // contacting a real endpoint.
        ResourceCache cache =
                cache(
                        new JavaResourceProvider("bundled", MCP_SERVER, descriptor) {
                            @Override
                            public Resource provide(ResourceContext resourceContext) {
                                return new LoadableServer(descriptor, resourceContext);
                            }
                        });

        cache.initializeResourceScope(null);

        // The server passed the guard and is cached; no tool or prompt was advertised.
        assertThat(cache.hasResource("bundled", MCP_SERVER)).isTrue();
    }

    @Test
    void customJavaMCPIsNotBlockedBeforeClassLoading() {
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder("com.example.CustomMCPServer")
                        .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                        .build();
        ResourceCache cache = cache(new JavaResourceProvider("custom", MCP_SERVER, descriptor));

        // The guard must not reject a custom implementation before its own class is loaded.
        assertThatThrownBy(() -> cache.initializeResourceScope(null))
                .isExactlyInstanceOf(ClassNotFoundException.class)
                .hasMessageContaining("com.example.CustomMCPServer");
    }

    /** A Resource subtype that can load without the Java 17 MCP module. */
    public static class LoadableServer extends Resource {
        public LoadableServer(ResourceDescriptor descriptor, ResourceContext context) {
            super(descriptor, context);
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.MCP_SERVER;
        }

        /** Advertises nothing, so discovery completes without contacting any endpoint. */
        public Iterable<Resource> listTools() {
            return List.of();
        }

        public boolean supportsPrompts() {
            return false;
        }
    }
}
