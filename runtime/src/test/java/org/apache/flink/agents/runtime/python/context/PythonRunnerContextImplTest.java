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

package org.apache.flink.agents.runtime.python.context;

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.runtime.ResourceCache;
import org.apache.flink.agents.runtime.context.RunnerContextImpl;
import org.apache.flink.agents.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agents.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.api.common.serialization.SerializerConfigImpl;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.runtime.metrics.groups.UnregisteredMetricGroups;
import org.junit.jupiter.api.Test;

import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** Tests for {@link PythonRunnerContextImpl}. */
class PythonRunnerContextImplTest {

    @Test
    void getActiveScopeJavaResourceAdapterResolvesChildOverridesAndInheritance() throws Exception {
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        ResourceCache rootCache = new ResourceCache(new HashMap<>(), classLoader);
        Resource rootConn = mock(Resource.class);
        Resource rootShared = mock(Resource.class);
        rootCache.put("conn", ResourceType.EMBEDDING_MODEL_CONNECTION, rootConn);
        rootCache.put("shared", ResourceType.EMBEDDING_MODEL_CONNECTION, rootShared);

        AgentPlan rootPlan = new AgentPlan(new HashMap<>(), new HashMap<>());
        FlinkAgentsMetricGroupImpl metrics =
                new FlinkAgentsMetricGroupImpl(
                        UnregisteredMetricGroups.createUnregisteredOperatorMetricGroup());
        PythonRunnerContextImpl context =
                new PythonRunnerContextImpl(
                        metrics,
                        () -> {},
                        rootPlan,
                        rootCache,
                        "job-1",
                        TypeInformation.of(Event.class)
                                .createSerializer(new SerializerConfigImpl()));

        assertThat(context.getActiveScopeJavaResourceAdapter()).isNull();

        JavaResourceAdapter rootAdapter =
                new JavaResourceAdapter(rootCache.getResourceContext(), classLoader);
        context.setJavaResourceAdapter(rootAdapter);
        assertThat(context.getActiveScopeJavaResourceAdapter()).isSameAs(rootAdapter);

        ResourceCache childCache = new ResourceCache(new HashMap<>(), classLoader, rootCache);
        Resource childConn = mock(Resource.class);
        Resource childOnly = mock(Resource.class);
        childCache.put("conn", ResourceType.EMBEDDING_MODEL_CONNECTION, childConn);
        childCache.put("child_only", ResourceType.EMBEDDING_MODEL_CONNECTION, childOnly);

        AgentPlan childPlan = new AgentPlan(new HashMap<>(), new HashMap<>());
        RunnerContextImpl.ResourceScope childScope =
                new RunnerContextImpl.ResourceScope(
                        metrics, childPlan, childCache, "{\"child\":1}");

        context.setResourceScope(childScope);
        JavaResourceAdapter childAdapter = context.getActiveScopeJavaResourceAdapter();
        assertThat(childAdapter).isNotNull().isNotSameAs(rootAdapter);
        assertThat(context.getActiveScopeJavaResourceAdapter()).isSameAs(childAdapter);

        String typeValue = ResourceType.EMBEDDING_MODEL_CONNECTION.getValue();
        assertThat(childAdapter.getResource("child_only", typeValue)).isSameAs(childOnly);
        assertThat(childAdapter.getResource("conn", typeValue)).isSameAs(childConn);
        assertThat(childAdapter.getResource("shared", typeValue)).isSameAs(rootShared);
        assertThat(rootAdapter.getResource("conn", typeValue)).isSameAs(rootConn);
        assertThatThrownBy(() -> rootAdapter.getResource("child_only", typeValue))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("child_only");

        context.setResourceScope(null);
        assertThat(context.getActiveScopeJavaResourceAdapter()).isSameAs(rootAdapter);

        childCache.close();
        rootCache.close();
    }
}
