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
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.flink.agenticstreams.resource.test;

import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.python.context.PythonRunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.python.utils.JavaResourceAdapter;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonInterpreterManager;
import org.apache.flink.agenticstreams.runtime.python.utils.PythonResourceAdapterImpl;

/** Real Python cache and native context for bridge tests without an operator. */
final class PythonResourceScope implements AutoCloseable {
    final PythonActionExecutor executor;
    final PythonResourceAdapterImpl adapter;

    PythonResourceScope(PythonInterpreterManager manager, AgentPlan plan, ResourceCache cache)
            throws Exception {
        this(manager, plan, cache, null);
    }

    PythonResourceScope(
            PythonInterpreterManager manager,
            AgentPlan plan,
            ResourceCache cache,
            Runnable threadCheck)
            throws Exception {
        JavaResourceAdapter javaAdapter =
                new JavaResourceAdapter(cache.getResourceContext(), getClass().getClassLoader());
        PythonRunnerContextImpl runner =
                threadCheck == null
                        ? null
                        : new PythonRunnerContextImpl(
                                null, threadCheck, plan, cache, "bridge-test", null, false);
        executor = new PythonActionExecutor(manager, plan, javaAdapter, runner, "bridge-test");
        try {
            executor.open();
            cache.setPythonActionExecutor(executor);
            adapter = executor.rootResourceAdapter();
            cache.bindPythonResourceAdapter(adapter);
        } catch (Throwable failure) {
            try {
                executor.close();
            } catch (Throwable closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    @Override
    public void close() throws Exception {
        executor.close();
    }
}
