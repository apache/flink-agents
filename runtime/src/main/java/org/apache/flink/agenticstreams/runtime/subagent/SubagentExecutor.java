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

package org.apache.flink.agenticstreams.runtime.subagent;

import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.subagent.BaseAsyncSubagentSetup;
import org.apache.flink.agenticstreams.api.subagent.BaseDeferredSubagentSetup;
import org.apache.flink.agenticstreams.api.subagent.SubagentFuture;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.lifecycle.TaskLifecycleListener;
import org.apache.flink.agenticstreams.runtime.operator.ActionTask;
import org.apache.flink.agenticstreams.runtime.utils.DeterministicIdAllocator;

import javax.annotation.Nullable;

import java.util.HashMap;
import java.util.Map;

/** Framework-owned execution and per-action handle bookkeeping for a registered sub-agent. */
public abstract class SubagentExecutor implements TaskLifecycleListener {
    private final String subagentName;

    protected SubagentExecutor(String subagentName) {
        this.subagentName = subagentName;
    }

    public static SubagentExecutor create(SubagentSetup setup, String name) {
        if (setup instanceof BaseDeferredSubagentSetup) {
            return new DeferredSubagentExecutor((BaseDeferredSubagentSetup) setup, name);
        }
        if (setup instanceof BaseAsyncSubagentSetup) {
            return new AsyncSubagentExecutor((BaseAsyncSubagentSetup) setup, name);
        }
        return new SubagentExecutor(name) {
            @Override
            protected SubagentFuture execute(
                    RunnerContext ctx, Object prompt, String sessionId, String callId)
                    throws Exception {
                if (!(setup instanceof InternalSubagentSetup)) {
                    throw new IllegalArgumentException(
                            "Unsupported sub-agent setup: "
                                    + setup.getClass().getName()
                                    + "; external setups must extend BaseDeferredSubagentSetup or BaseAsyncSubagentSetup");
                }
                return ((InternalSubagentSetup) setup)
                        .execute(ctx, prompt, sessionId, callId, currentTaskRegistry());
            }
        };
    }

    public final SubagentFuture submit(
            RunnerContext ctx, Object prompt, @Nullable String sessionId, @Nullable String callId)
            throws Exception {
        if (sessionId == null && callId != null) {
            throw new IllegalArgumentException("A call id requires a session id");
        }
        if (sessionId == null) {
            sessionId = idAllocator(ctx).nextSessionId();
        }
        if (callId == null) {
            callId = idAllocator(ctx).nextCallId(sessionId);
        }
        return execute(ctx, prompt, sessionId, callId);
    }

    protected abstract SubagentFuture execute(
            RunnerContext ctx, Object prompt, String sessionId, String callId) throws Exception;

    private final Map<ActionTask, PendingSubagentCallRegistry> perTaskRegistries = new HashMap<>();

    /** The task whose execution is currently issuing calls. */
    @Nullable private ActionTask currentTask;

    @Override
    public void onActionPrepared(ActionTask task) {
        currentTask = task;
    }

    @Override
    public void onActionTransferred(ActionTask from, ActionTask to) {
        PendingSubagentCallRegistry registry = perTaskRegistries.remove(from);
        if (registry != null) {
            registry.setActionName(to.getAction().getName());
            perTaskRegistries.put(to, registry);
        }
    }

    /**
     * Finalizes the task's bookkeeping once its outcome is fixed. The replay-reuse path reaches the
     * same finalization through {@link #onActionReused}, keeping the prepared/terminal pairing
     * intact on both paths. A failed invocation intentionally skips this cleanup: the failure fails
     * the run and the task is replayed on the restarted operator, so stale entries cannot outlive
     * the run.
     */
    @Override
    public void onActionFinishing(ActionTask task) {
        currentTask = null;
        PendingSubagentCallRegistry registry = perTaskRegistries.remove(task);
        if (registry != null) {
            registry.checkEmpty();
        }
    }

    /** Reuse is a terminal outcome like finishing, so it shares the finalization hook. */
    @Override
    public void onActionReused(ActionTask task) {
        onActionFinishing(task);
    }

    /**
     * The registry of the currently executing task, where handles record themselves on creation.
     * Returns {@code null} outside a prepared task, so calls issued without a task context skip
     * tracking.
     */
    @Nullable
    protected final PendingSubagentCallRegistry currentTaskRegistry() {
        if (currentTask == null) {
            return null;
        }
        ActionTask task = currentTask;
        return perTaskRegistries.computeIfAbsent(
                task, t -> new PendingSubagentCallRegistry(t.getAction().getName()));
    }

    public final String getSubagentName() {
        return subagentName;
    }

    /**
     * This sub-agent's id counter within the executing action's scope, so ordinals restart for the
     * next action and a failover replay hands out the same ids.
     */
    protected final DeterministicIdAllocator idAllocator(RunnerContext ctx) {
        return ((RunnerContextImpl) ctx).idAllocator(getSubagentName());
    }
}
