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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.chat.messages.DataContentBlock;
import org.apache.flink.agents.api.media.AsyncJobPolling;
import org.apache.flink.agents.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agents.api.rerank.BaseRerankModelConnection;
import org.apache.flink.agents.api.rerank.RerankResult;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import pemja.core.object.PyObject;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;

/**
 * Python-based implementation of {@link BaseRerankModelConnection} that wraps a Python rerank model
 * connection object, managing its lifecycle and metric group across Pemja.
 */
public final class PythonRerankModelConnection extends BaseRerankModelConnection
        implements PythonResourceWrapper {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String RERANK = "python_java_utils.call_rerank_model";

    private final PythonResourceAdapter adapter;
    private final PyObject resource;
    private volatile boolean closed;

    public PythonRerankModelConnection(
            PythonResourceAdapter adapter,
            PyObject resource,
            ResourceDescriptor descriptor,
            ResourceContext resourceContext) {
        super(descriptor, resourceContext);
        this.adapter = adapter;
        this.resource = resource;
    }

    @Override
    public void open() {
        adapter.callMethod(resource, "open", Map.of());
    }

    @Override
    public RerankResult rerank(
            String model,
            DataContentBlock query,
            List<? extends DataContentBlock> documents,
            @Nullable Map<String, Object> modelParameters,
            @Nullable Duration timeout) {
        if (closed) {
            throw new IllegalStateException("Rerank connection is closed");
        }
        return invokeRerank(
                adapter,
                resource,
                Objects.requireNonNull(model, "model"),
                query,
                documents,
                modelParameters,
                timeout);
    }

    static RerankResult invokeRerank(
            PythonResourceAdapter adapter,
            PyObject resource,
            @Nullable String model,
            DataContentBlock query,
            List<? extends DataContentBlock> documents,
            @Nullable Map<String, Object> modelParameters,
            @Nullable Duration timeout) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(documents, "documents");
        if (timeout != null) {
            AsyncJobPolling.validatePositiveDuration(timeout, "timeout");
        }
        final String queryJson;
        final String documentsJson;
        final String modelParametersJson;
        try {
            queryJson = MAPPER.writeValueAsString(query);
            documentsJson = MAPPER.writeValueAsString(documents);
            modelParametersJson =
                    MAPPER.writeValueAsString(modelParameters == null ? Map.of() : modelParameters);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(
                    "Rerank request must contain JSON-compatible values", e);
        }
        Double timeoutSeconds =
                timeout == null ? null : timeout.getSeconds() + timeout.getNano() / 1_000_000_000.0;
        Object value =
                adapter.invoke(
                        RERANK,
                        resource,
                        queryJson,
                        documentsJson,
                        modelParametersJson,
                        timeoutSeconds,
                        model);
        if (!(value instanceof Map)) {
            throw new IllegalStateException("Invalid RerankModel invocation outcome from Python");
        }
        Map<?, ?> outcome = (Map<?, ?>) value;
        if ("INTERRUPTED".equals(outcome.get("status"))
                || "CANCELLED".equals(outcome.get("status"))) {
            Object message = outcome.get("message");
            if (!(message instanceof String)) {
                throw new IllegalStateException(
                        "Invalid RerankModel cancellation message from Python");
            }
            CancellationException cancellation = new CancellationException((String) message);
            if ("INTERRUPTED".equals(outcome.get("status"))) {
                cancellation.initCause(new InterruptedException(cancellation.getMessage()));
            }
            throw cancellation;
        }
        if (!"SUCCESS".equals(outcome.get("status"))) {
            throw new IllegalStateException("Invalid RerankModel invocation status from Python");
        }
        Object payload = outcome.get("result");
        if (!(payload instanceof String)) {
            throw new IllegalStateException("Invalid RerankModel invocation payload from Python");
        }
        try {
            return MAPPER.readValue((String) payload, RerankResult.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid RerankModel result from Python", e);
        }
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
}
