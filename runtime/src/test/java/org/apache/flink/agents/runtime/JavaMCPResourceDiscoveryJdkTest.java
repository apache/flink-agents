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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests the JDK 17+ execution guard without depending on the bundled MCP class. */
class JavaMCPResourceDiscoveryJdkTest {

    private static ResourceCache cache(JavaResourceProvider provider) {
        Map<ResourceType, Map<String, ResourceProvider>> providers = new HashMap<>();
        Map<String, ResourceProvider> servers = new HashMap<>();
        servers.put("bundled", provider);
        providers.put(ResourceType.MCP_SERVER, servers);
        return new ResourceCache(providers);
    }

    @Test
    void bundledJavaMCPRequiresJava17BeforeClassLoading() {
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder(ResourceName.JAVA_MCP_SERVER)
                        .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                        .build();
        ResourceCache cache =
                cache(
                        new JavaResourceProvider(
                                "bundled", ResourceType.MCP_SERVER, descriptor));

        // On JDK 17+ discovery may proceed to connect; below 17 it must fail before class
        // loading, even when the Python-built plan named the bundled implementation.
        assertThatThrownBy(
                        () ->
                                JavaMCPResourceDiscovery.discoverJavaMCPResources(
                                        cache.getProviders(), cache))
                .isInstanceOf(
                        Runtime.version().feature() < 17
                                ? UnsupportedOperationException.class
                                : IllegalStateException.class)
                .hasMessage(
                        Runtime.version().feature() < 17
                                ? "MCP server 'bundled' uses the bundled Java MCP implementation,"
                                        + " which requires JDK 17+. Run this job on JDK 17+ or"
                                        + " declare a Python MCP server."
                                : "Failed to discover tools and prompts from MCP server 'bundled'"
                                        + " at operator startup. Check that the server is"
                                        + " reachable and that its timeout and retry settings fit"
                                        + " your deployment.");
    }

    @Test
    void customJavaMCPIsNotBlockedBeforeClassLoading() {
        ResourceDescriptor descriptor =
                ResourceDescriptor.Builder.newBuilder("com.example.CustomMCPServer")
                        .addInitialArgument("endpoint", "http://127.0.0.1:8000/mcp")
                        .build();
        ResourceCache cache =
                cache(
                        new JavaResourceProvider(
                                "custom", ResourceType.MCP_SERVER, descriptor));

        // The guard must not reject a custom implementation before its own class is loaded.
        assertThatThrownBy(
                        () ->
                                JavaMCPResourceDiscovery.discoverJavaMCPResources(
                                        cache.getProviders(), cache))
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
    }
}
