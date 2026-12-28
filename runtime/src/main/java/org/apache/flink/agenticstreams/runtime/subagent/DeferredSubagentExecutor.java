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

import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.subagent.BaseDeferredSubagentSetup;
import org.apache.flink.agenticstreams.api.subagent.SubagentCall;
import org.apache.flink.agenticstreams.api.subagent.SubagentFuture;
import org.apache.flink.agenticstreams.api.subagent.SubagentResult;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;

import java.util.Objects;
import java.util.concurrent.Callable;

/** Executes the API deferred-call contract within the runtime's durable boundary. */
final class DeferredSubagentExecutor extends SubagentExecutor {
    private final BaseDeferredSubagentSetup setup;

    DeferredSubagentExecutor(BaseDeferredSubagentSetup setup, String name) {
        super(name);
        this.setup = setup;
    }

    /** Registers the invocation and returns its deferred handle. */
    @Override
    protected SubagentFuture execute(
            RunnerContext ctx, Object prompt, String sessionId, String callId) throws Exception {
        return new SubagentFutureImpl(
                sessionId,
                callId,
                ctx,
                () ->
                        ((RunnerContextImpl) ctx)
                                .durableExecuteAsync(
                                        sessionId + "#" + callId,
                                        SubagentResult.class,
                                        () -> prepareDurableCall(ctx, prompt, sessionId, callId)),
                currentTaskRegistry(),
                () -> false,
                () -> {});
    }

    private DurableCallable<SubagentResult> prepareDurableCall(
            RunnerContext ctx, Object prompt, String sessionId, String callId) {
        SubagentCall call = Objects.requireNonNull(setup.prepare(ctx, prompt, sessionId, callId));
        return new DurableCallable<SubagentResult>() {
            @Override
            public String getId() {
                return sessionId + "#" + callId;
            }

            @Override
            public Class<SubagentResult> getResultClass() {
                return SubagentResult.class;
            }

            @Override
            public SubagentResult call() throws Exception {
                return call.call();
            }

            @Override
            public Callable<SubagentResult> reconciler() {
                return call.reconciler();
            }
        };
    }
}
