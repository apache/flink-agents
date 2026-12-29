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
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.plan.tools.VectorStoreSearchTool;
import org.apache.flink.agenticstreams.plan.tools.bash.BashTool;
import org.apache.flink.util.ExceptionUtils;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Map;

/** Java Resource provider that carries resource instance to be used at runtime. */
public class JavaResourceProvider extends ResourceProvider {
    // LoadSkillTool lives in runtime, so plan only references its class name.
    private static final Map<String, String> BUILT_IN_TOOLS =
            Map.of(
                    ResourceName.Tool.BASH, BashTool.class.getName(),
                    ResourceName.Tool.LOAD_SKILL,
                            "org.apache.flink.agenticstreams.runtime.skill.LoadSkillTool",
                    ResourceName.Tool.VECTOR_STORE_SEARCH, VectorStoreSearchTool.class.getName());

    private final ResourceDescriptor descriptor;

    public JavaResourceProvider(String name, ResourceType type, ResourceDescriptor descriptor) {
        super(name, type);
        if (!"java".equals(descriptor.getLanguage())) {
            throw new IllegalArgumentException("JavaResourceProvider requires a Java descriptor.");
        }
        this.descriptor = descriptor;
    }

    @Override
    public Resource provide(ResourceContext resourceContext) throws Exception {
        if (getType() == ResourceType.TOOL && BUILT_IN_TOOLS.containsKey(descriptor.getClazz())) {
            return provideBuiltInTool(getName(), descriptor, resourceContext);
        }
        return instantiate(descriptor, resourceContext);
    }

    static Resource provideBuiltInTool(
            String name, ResourceDescriptor descriptor, ResourceContext resourceContext)
            throws Exception {
        String module = descriptor.getModule();
        String key =
                module.isEmpty() ? descriptor.getClazz() : module + "." + descriptor.getClazz();
        String implementation = BUILT_IN_TOOLS.get(key);
        if (implementation == null) {
            throw new UnsupportedOperationException(
                    String.format(
                            "Cannot load Python tool '%s' in Java. No built-in Java tool matches"
                                    + " '%s'. For custom logic, register a FunctionTool.",
                            name, key));
        }
        return instantiate(
                new ResourceDescriptor(implementation, descriptor.getInitialArguments()),
                resourceContext);
    }

    private static Resource instantiate(
            ResourceDescriptor descriptor, ResourceContext resourceContext) throws Exception {
        Class<?> clazz =
                Class.forName(
                        descriptor.getClazz(),
                        true,
                        Thread.currentThread().getContextClassLoader());
        Constructor<?> constructor =
                clazz.getConstructor(ResourceDescriptor.class, ResourceContext.class);
        try {
            return (Resource) constructor.newInstance(descriptor, resourceContext);
        } catch (InvocationTargetException e) {
            ExceptionUtils.rethrowException(e.getCause());
            throw new AssertionError("Unreachable after rethrowing resource construction failure");
        }
    }

    public ResourceDescriptor getDescriptor() {
        return descriptor;
    }
}
