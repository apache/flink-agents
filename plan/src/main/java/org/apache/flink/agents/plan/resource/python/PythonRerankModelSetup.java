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

package org.apache.flink.agents.plan.resource.python;

import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.rerank.BaseRerankModelSetup;
import org.apache.flink.agents.api.rerank.RerankResult;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import pemja.core.object.PyObject;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Java access to a Python rerank setup. The Python setup resolves its connection on open. */
public final class PythonRerankModelSetup extends BaseRerankModelSetup
        implements PythonResourceWrapper {
    private final PythonResourceAdapter adapter;
    private final PyObject resource;
    private volatile boolean closed;

    public PythonRerankModelSetup(
            PythonResourceAdapter adapter,
            PyObject resource,
            ResourceDescriptor descriptor,
            ResourceContext resourceContext) {
        super(effectiveDescriptor(adapter, resource, descriptor), resourceContext);
        this.adapter = adapter;
        this.resource = resource;
    }

    private static ResourceDescriptor effectiveDescriptor(
            PythonResourceAdapter adapter, PyObject resource, ResourceDescriptor descriptor) {
        // The Python provider may default or normalize either name at construction time.
        Object metadata = adapter.invoke("python_java_utils.inspect_rerank_model", resource);
        if (!(metadata instanceof Map)) {
            throw new IllegalStateException("Invalid rerank setup metadata from Python");
        }
        Map<?, ?> names = (Map<?, ?>) metadata;
        Map<String, Object> arguments = new HashMap<>();
        if (descriptor.getInitialArguments() != null) {
            arguments.putAll(descriptor.getInitialArguments());
        }
        arguments.put("connection", names.get("connection"));
        arguments.put("model", names.get("model"));
        return ResourceDescriptor.fromJson(
                descriptor.getLanguage(), descriptor.getModule(), descriptor.getClazz(), arguments);
    }

    @Override
    public void open() {
        adapter.callMethod(resource, "open", Map.of());
    }

    @Override
    public RerankResult rerank(
            DataContentBlock query,
            List<? extends DataContentBlock> documents,
            @Nullable Map<String, Object> modelParameters,
            @Nullable Duration timeout) {
        checkNotClosed();
        return PythonRerankModelConnection.invokeRerank(
                adapter, resource, null, query, documents, modelParameters, timeout);
    }

    @Override
    public Object getPythonResource() {
        return resource;
    }

    @Override
    public PythonResourceAdapter getPythonResourceAdapter() {
        return adapter;
    }

    @Override
    public void setMetricGroup(FlinkAgentsMetricGroup metricGroup) {
        super.setMetricGroup(metricGroup);
        setPythonResourceMetricGroup(metricGroup);
    }

    @Override
    public void close() throws Exception {
        if (closed) {
            return;
        }
        closed = true;
        try (resource) {
            adapter.callMethod(resource, "close", Map.of());
        }
    }

    private void checkNotClosed() {
        if (closed) {
            throw new IllegalStateException("Rerank model is closed");
        }
    }
}
