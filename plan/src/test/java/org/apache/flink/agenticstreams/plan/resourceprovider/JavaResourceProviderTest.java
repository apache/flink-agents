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
package org.apache.flink.agenticstreams.plan.resourceprovider;

import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** Tests for {@link JavaResourceProvider}. */
class JavaResourceProviderTest {

    @Test
    void providePropagatesConstructorException() {
        JavaResourceProvider provider =
                new JavaResourceProvider(
                        "ollama",
                        ResourceType.CHAT_MODEL_CONNECTION,
                        new ResourceDescriptor(
                                RejectingResource.class.getName(), Collections.emptyMap()));

        assertThatThrownBy(() -> provider.provide(mock(ResourceContext.class)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("host: required option is missing");
    }

    /** Resource whose constructor rejects the declared configuration. */
    public static class RejectingResource extends Resource {

        public RejectingResource(ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
            throw new IllegalStateException("host: required option is missing");
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.CHAT_MODEL_CONNECTION;
        }
    }

    @Test
    void providePropagatesConstructorError() {
        JavaResourceProvider provider =
                new JavaResourceProvider(
                        "failing-error",
                        ResourceType.CHAT_MODEL_CONNECTION,
                        new ResourceDescriptor(
                                RejectingErrorResource.class.getName(), Collections.emptyMap()));

        assertThatThrownBy(() -> provider.provide(mock(ResourceContext.class)))
                .isInstanceOf(AssertionError.class)
                .hasMessage("fatal constructor failure");
    }

    @Test
    void provideReturnsCreatedResource() throws Exception {
        ResourceDescriptor descriptor =
                new ResourceDescriptor(AcceptingResource.class.getName(), Collections.emptyMap());
        JavaResourceProvider provider =
                new JavaResourceProvider(
                        "accepting", ResourceType.CHAT_MODEL_CONNECTION, descriptor);

        Resource resource = provider.provide(mock(ResourceContext.class));

        assertThat(resource).isInstanceOf(AcceptingResource.class);
        assertThat(provider.getDescriptor()).isSameAs(descriptor);
    }

    /** Resource whose constructor throws an error. */
    public static class RejectingErrorResource extends Resource {

        public RejectingErrorResource(
                ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
            throw new AssertionError("fatal constructor failure");
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.CHAT_MODEL_CONNECTION;
        }
    }

    /** Resource that accepts the declared configuration. */
    public static class AcceptingResource extends Resource {

        public AcceptingResource(ResourceDescriptor descriptor, ResourceContext resourceContext) {
            super(descriptor, resourceContext);
        }

        @Override
        public ResourceType getResourceType() {
            return ResourceType.CHAT_MODEL_CONNECTION;
        }
    }
}
