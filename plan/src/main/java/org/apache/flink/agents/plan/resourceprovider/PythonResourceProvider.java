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

import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.skills.SkillSourceSpec;
import org.apache.flink.agents.plan.resource.python.PythonChatModelConnection;
import org.apache.flink.agents.plan.resource.python.PythonChatModelSetup;
import org.apache.flink.agents.plan.resource.python.PythonCollectionManageableVectorStore;
import org.apache.flink.agents.plan.resource.python.PythonDecisionModelConnection;
import org.apache.flink.agents.plan.resource.python.PythonDecisionModelSetup;
import org.apache.flink.agents.plan.resource.python.PythonEmbeddingModelConnection;
import org.apache.flink.agents.plan.resource.python.PythonEmbeddingModelSetup;
import org.apache.flink.agents.plan.resource.python.PythonMCPServer;
import org.apache.flink.agents.plan.resource.python.PythonMediaModelConnection;
import org.apache.flink.agents.plan.resource.python.PythonMediaModelSetup;
import org.apache.flink.agents.plan.resource.python.PythonRerankModelConnection;
import org.apache.flink.agents.plan.resource.python.PythonRerankModelSetup;
import org.apache.flink.agents.plan.resource.python.PythonResourceAdapter;
import org.apache.flink.util.ExceptionUtils;
import pemja.core.object.PyObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.apache.flink.util.Preconditions.checkState;

/**
 * Python Resource provider that carries resource metadata to create Resource objects at runtime.
 *
 * <p>This provider is used for creating Python-based resources by carrying the necessary module,
 * class, and initialization arguments.
 */
public class PythonResourceProvider extends ResourceProvider {
    private final ResourceDescriptor descriptor;

    @FunctionalInterface
    private interface WrapperFactory {
        Resource create(
                PythonResourceAdapter adapter,
                PyObject pyResource,
                ResourceDescriptor descriptor,
                ResourceContext resourceContext)
                throws Exception;
    }

    // Lazy holder so constructing or deserializing PythonResourceProvider without Pemja on the
    // classpath does not resolve method-reference signatures referencing PyObject.
    private static final class WrapperFactories {
        private static final Map<ResourceType, WrapperFactory> BY_TYPE =
                Map.ofEntries(
                        Map.entry(ResourceType.CHAT_MODEL, PythonChatModelSetup::new),
                        Map.entry(
                                ResourceType.CHAT_MODEL_CONNECTION, PythonChatModelConnection::new),
                        Map.entry(ResourceType.DECISION_MODEL, PythonDecisionModelSetup::new),
                        Map.entry(
                                ResourceType.DECISION_MODEL_CONNECTION,
                                PythonDecisionModelConnection::new),
                        Map.entry(ResourceType.EMBEDDING_MODEL, PythonEmbeddingModelSetup::new),
                        Map.entry(
                                ResourceType.EMBEDDING_MODEL_CONNECTION,
                                PythonEmbeddingModelConnection::new),
                        Map.entry(
                                ResourceType.VECTOR_STORE,
                                PythonCollectionManageableVectorStore::new),
                        Map.entry(ResourceType.MCP_SERVER, PythonMCPServer::new),
                        Map.entry(ResourceType.MEDIA_MODEL, PythonMediaModelSetup::create),
                        Map.entry(
                                ResourceType.MEDIA_MODEL_CONNECTION,
                                PythonMediaModelConnection::new),
                        Map.entry(
                                ResourceType.RERANK_MODEL_CONNECTION,
                                PythonRerankModelConnection::new),
                        Map.entry(ResourceType.RERANK_MODEL, PythonRerankModelSetup::new));
    }

    protected PythonResourceAdapter pythonResourceAdapter;

    public PythonResourceProvider(String name, ResourceType type, ResourceDescriptor descriptor) {
        super(name, type);
        if (!"python".equals(descriptor.getLanguage())) {
            throw new IllegalArgumentException(
                    "PythonResourceProvider requires a Python descriptor.");
        }
        this.descriptor = descriptor;
    }

    public void setPythonResourceAdapter(PythonResourceAdapter pythonResourceAdapter) {
        this.pythonResourceAdapter = pythonResourceAdapter;
    }

    public ResourceDescriptor getDescriptor() {
        return descriptor;
    }

    @Override
    public Resource provide(ResourceContext resourceContext) throws Exception {
        if (getType() == ResourceType.TOOL) {
            return JavaResourceProvider.provideBuiltInTool(getName(), descriptor, resourceContext);
        }
        checkState(pythonResourceAdapter != null, "PythonResourceAdapter is not set");

        WrapperFactory factory = WrapperFactories.BY_TYPE.get(getType());
        if (factory == null) {
            throw new UnsupportedOperationException(
                    "Unsupported python resource type: " + getType());
        }

        HashMap<String, Object> kwargs = new HashMap<>(descriptor.getInitialArguments());
        normalizeSkillSourcesForPemja(kwargs);
        String pyModule = descriptor.getModule();
        String pyClazz = descriptor.getClazz();

        PyObject pyResource =
                pythonResourceAdapter.initPythonResource(
                        pyModule, pyClazz, kwargs, resourceContext);
        try {
            return factory.create(pythonResourceAdapter, pyResource, descriptor, resourceContext);
        } catch (Throwable constructionFailure) {
            try {
                pyResource.close();
            } catch (Throwable closeFailure) {
                constructionFailure.addSuppressed(closeFailure);
            }
            ExceptionUtils.rethrowException(constructionFailure);
            throw new AssertionError("Unreachable after rethrowing resource construction failure");
        }
    }

    private static void normalizeSkillSourcesForPemja(Map<String, Object> kwargs) {
        Object rawSources = kwargs.get("skills_sources");
        if (!(rawSources instanceof List)) {
            return;
        }
        List<?> sourceList = (List<?>) rawSources;
        boolean hasSpec = false;
        for (Object item : sourceList) {
            if (item instanceof SkillSourceSpec) {
                hasSpec = true;
                break;
            }
        }
        if (!hasSpec) {
            return;
        }
        List<Object> flattened = new ArrayList<>(sourceList.size());
        for (Object item : sourceList) {
            if (item instanceof SkillSourceSpec) {
                SkillSourceSpec spec = (SkillSourceSpec) item;
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("scheme", spec.getScheme());
                entry.put("params", new LinkedHashMap<>(spec.getParams()));
                flattened.add(entry);
            } else {
                flattened.add(item);
            }
        }
        kwargs.put("skills_sources", flattened);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }

        if (o == null || getClass() != o.getClass()) {
            return false;
        }

        PythonResourceProvider that = (PythonResourceProvider) o;
        return Objects.equals(this.getName(), that.getName())
                && Objects.equals(this.getType(), that.getType())
                && Objects.equals(this.getDescriptor(), that.getDescriptor());
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.getName(), this.getType(), this.getDescriptor());
    }
}
