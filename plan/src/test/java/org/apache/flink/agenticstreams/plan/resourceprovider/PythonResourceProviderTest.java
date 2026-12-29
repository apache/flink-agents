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

import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStore;
import org.apache.flink.agenticstreams.api.vectorstores.CollectionManageableVectorStore;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import pemja.core.object.PyObject;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PythonResourceProviderTest {

    @ParameterizedTest
    @EnumSource(
            value = ResourceType.class,
            names = {
                "CHAT_MODEL",
                "CHAT_MODEL_CONNECTION",
                "EMBEDDING_MODEL",
                "EMBEDDING_MODEL_CONNECTION",
                "MEDIA_MODEL_CONNECTION",
                "RERANK_MODEL_CONNECTION",
                "RERANK_MODEL",
                "MCP_SERVER"
            })
    void providedResourceOwnsAndClosesPythonHandleOnce(ResourceType type) throws Exception {
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PyObject pythonResource = mock(PyObject.class);
        ResourceDescriptor descriptor =
                type == ResourceType.MCP_SERVER
                        ? new PythonResourceDescriptor(
                                "custom.mcp", "CustomMCPServer", Map.of("endpoint", "http://mcp"))
                        : new PythonResourceDescriptor(
                                "example.module", "ExampleModel", argumentsFor(type));
        PythonResourceProvider provider = new PythonResourceProvider("model", type, descriptor);
        provider.setPythonResourceAdapter(adapter);
        ResourceContext context = mock(ResourceContext.class);
        when(adapter.getResource("model", type.getValue())).thenReturn(pythonResource);

        if (type == ResourceType.RERANK_MODEL) {
            when(adapter.invoke("python_java_utils.inspect_rerank_model", pythonResource))
                    .thenReturn(Map.of("connection", "test", "model", "ranker"));
        }
        Resource resource = provider.provide(context);

        verify(adapter).getResource("model", type.getValue());
        assertClosesPythonHandleOnce(resource, adapter, pythonResource);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void vectorStoreWrapperReflectsCollectionManagementSupport(boolean manageable)
            throws Exception {
        var adapter = mock(PythonResourceAdapter.class);
        var store = mock(PyObject.class);
        var context = mock(ResourceContext.class);
        var provider =
                new PythonResourceProvider(
                        "docs",
                        ResourceType.VECTOR_STORE,
                        new PythonResourceDescriptor("example", "Store", Map.of()));
        provider.setPythonResourceAdapter(adapter);
        when(adapter.getResource("docs", ResourceType.VECTOR_STORE.getValue())).thenReturn(store);
        when(adapter.invoke("python_java_utils.supports_collection_management", store))
                .thenReturn(manageable);

        Resource resource = provider.provide(context);
        assertThat(resource).isInstanceOf(BaseVectorStore.class);
        assertThat(resource instanceof CollectionManageableVectorStore).isEqualTo(manageable);
        assertClosesPythonHandleOnce(resource, adapter, store);
    }

    private static void assertClosesPythonHandleOnce(
            Resource resource, PythonResourceAdapter adapter, PyObject pythonResource)
            throws Exception {
        verify(pythonResource, never()).close();
        resource.close();
        resource.close();
        verify(adapter, never()).callMethod(pythonResource, "close", Map.of());
        verify(pythonResource).close();
    }

    private static Map<String, Object> argumentsFor(ResourceType type) {
        switch (type) {
            case CHAT_MODEL:
            case EMBEDDING_MODEL:
                return Map.of("connection", "test");
            default:
                return Map.of();
        }
    }

    @Test
    void unsupportedToolIdentifiesTheRegistrationAndMissingMapping() {
        PythonResourceProvider provider =
                new PythonResourceProvider(
                        "lookup",
                        ResourceType.TOOL,
                        new PythonResourceDescriptor("example", "SearchTool", Map.of()));

        Throwable failure = catchThrowable(() -> provider.provide(mock(ResourceContext.class)));

        assertThat(failure)
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("Cannot load Python tool 'lookup' in Java")
                .hasMessageContaining("No built-in Java tool matches 'example.SearchTool'")
                .hasMessageContaining("FunctionTool");
    }

    @Test
    void closesPythonHandleWhenWrapperConstructionFails() throws Exception {
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PyObject pythonResource = mock(PyObject.class);
        PythonResourceProvider provider = createProviderWithInvalidWrapperArgument(adapter);
        ResourceContext context = mock(ResourceContext.class);
        when(adapter.getResource(provider.getName(), provider.getType().getValue()))
                .thenReturn(pythonResource);

        Throwable failure = catchThrowable(() -> provider.provide(context));

        assertThat(failure)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("structured_output_strategy: expected one of [AUTO, NATIVE, PROMPT]");
        verify(pythonResource).close();
    }

    @Test
    void preservesWrapperConstructionFailureWhenPythonHandleCloseFails() throws Exception {
        PythonResourceAdapter adapter = mock(PythonResourceAdapter.class);
        PyObject pythonResource = mock(PyObject.class);
        RuntimeException closeFailure = new RuntimeException("close failed");
        PythonResourceProvider provider = createProviderWithInvalidWrapperArgument(adapter);
        ResourceContext context = mock(ResourceContext.class);
        when(adapter.getResource(provider.getName(), provider.getType().getValue()))
                .thenReturn(pythonResource);
        doThrow(closeFailure).when(pythonResource).close();

        Throwable failure = catchThrowable(() -> provider.provide(context));

        assertThat(failure)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("structured_output_strategy: expected one of [AUTO, NATIVE, PROMPT]");
        assertThat(failure.getSuppressed()).containsExactly(closeFailure);
        verify(pythonResource).close();
    }

    private static PythonResourceProvider createProviderWithInvalidWrapperArgument(
            PythonResourceAdapter adapter) {
        ResourceDescriptor descriptor =
                new PythonResourceDescriptor(
                        "example.module",
                        "ExampleModel",
                        Map.of("connection", "test", "structured_output_strategy", "invalid"));
        PythonResourceProvider provider =
                new PythonResourceProvider("model", ResourceType.CHAT_MODEL, descriptor);
        provider.setPythonResourceAdapter(adapter);
        return provider;
    }
}
