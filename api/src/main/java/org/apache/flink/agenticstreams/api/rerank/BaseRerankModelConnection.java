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

package org.apache.flink.agenticstreams.api.rerank;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * A rerank model connection that shares connection settings and an SDK client across setups.
 *
 * <p>Declared {@link BaseRerankModelSetup} instances reference a connection by resource name and
 * resolve it on {@code open()}. The setup shares this connection's lifetime and must not be used
 * after the connection closes.
 */
@Experimental(since = ApiVersions.V1_0_0)
public abstract class BaseRerankModelConnection extends Resource {
    protected BaseRerankModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.RERANK_MODEL_CONNECTION;
    }
    /**
     * Rank documents with the specified model, effective parameters and optional request timeout.
     */
    public abstract RerankResult rerank(
            String model,
            DataContentBlock query,
            List<? extends DataContentBlock> documents,
            @Nullable Map<String, Object> modelParameters,
            @Nullable Duration timeout);
}
