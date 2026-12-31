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

package org.apache.flink.agenticstreams.api.resource;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;

import javax.annotation.Nullable;

/** Base class for resources used by agents during action execution. */
@Stable(since = ApiVersions.V1_0_0)
public abstract class Resource {
    /** The resource context bound by the framework, or null if not yet bound. */
    @Nullable protected ResourceContext resourceContext;

    /** The metric group bound to this resource, injected by RunnerContext.getResource(). */
    @Nullable private transient FlinkAgentsMetricGroup metricGroup;

    protected Resource(ResourceDescriptor descriptor, @Nullable ResourceContext resourceContext) {
        this.resourceContext = resourceContext;
    }

    protected Resource() {}

    /**
     * Get the type of the resource.
     *
     * @return the resource type
     */
    @JsonIgnore
    public abstract ResourceType getResourceType();

    /**
     * Get the {@link ResourceContext} bound to this resource.
     *
     * @return the bound resource context, or {@code null} if not bound
     */
    @JsonIgnore
    @Nullable
    public ResourceContext getResourceContext() {
        return resourceContext;
    }

    /**
     * Set the metric group for this resource.
     *
     * @param metricGroup the metric group to bind
     */
    @Internal
    public void setMetricGroup(FlinkAgentsMetricGroup metricGroup) {
        this.metricGroup = metricGroup;
    }

    /**
     * Get the bound metric group.
     *
     * @return the bound metric group, or null if not set
     */
    @Nullable
    protected FlinkAgentsMetricGroup getMetricGroup() {
        return metricGroup;
    }

    /** Initializes the resource before first use. The action metric group may not yet be bound. */
    public void open() throws Exception {}

    /** Close the resource. */
    public void close() throws Exception {}
}
