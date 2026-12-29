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

import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.SerializableResource;

/** Restores a fresh resource from the plan on each cache miss. */
public abstract class SerializableResourceProvider extends ResourceProvider {

    private final String module;
    private final String clazz;

    protected SerializableResourceProvider(
            String name, ResourceType type, String module, String clazz) {
        super(name, type);
        this.module = module;
        this.clazz = clazz;
    }

    /**
     * Get the module name of the resource.
     *
     * @return the module name
     */
    public String getModule() {
        return module;
    }

    /**
     * Get the class name of the resource.
     *
     * @return the class name
     */
    public String getClazz() {
        return clazz;
    }

    @Override
    public final SerializableResource provide(ResourceContext resourceContext) throws Exception {
        SerializableResource resource = deserializeResource();
        resource.setResourceContext(resourceContext);
        return resource;
    }

    protected abstract SerializableResource deserializeResource() throws Exception;
}
