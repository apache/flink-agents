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
import org.apache.flink.agenticstreams.api.subagent.BaseAsyncSubagentSetup;
import org.apache.flink.agenticstreams.api.subagent.BaseAsyncSubagentSetup.RunStatus;
import org.apache.flink.agenticstreams.api.subagent.SubagentFuture;
import org.apache.flink.agenticstreams.api.subagent.SubagentResult;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;

import java.util.concurrent.Callable;

/** Executes remote-run submission and polling through framework-owned durable calls. */
final class AsyncSubagentExecutor extends SubagentExecutor {
    private final BaseAsyncSubagentSetup setup;

    AsyncSubagentExecutor(BaseAsyncSubagentSetup setup, String name) {
        super(name);
        this.setup = setup;
    }

    /**
     * Starts the remote run through the durable POST and returns its handle. A POST failure throws
     * and fails the action.
     */
    @Override
    protected SubagentFuture execute(
            RunnerContext ctx, Object prompt, String sessionId, String callId) throws Exception {
        ((RunnerContextImpl) ctx)
                .durableExecuteAsync(
                        sessionId + "#" + callId,
                        Void.class,
                        () -> submitRequest(ctx, sessionId, callId, prompt))
                .await();
        return new SubagentFutureImpl(
                sessionId,
                callId,
                ctx,
                () ->
                        ((RunnerContextImpl) ctx)
                                .durableExecuteAsync(
                                        sessionId + "#" + callId + "#await",
                                        SubagentResult.class,
                                        () -> awaitResult(ctx, sessionId, callId)),
                currentTaskRegistry(),
                () -> {
                    RunStatus status = queryStatus(sessionId, callId);
                    return status.getState() == RunStatus.State.COMPLETED
                            || status.getState() == RunStatus.State.FAILED;
                },
                () -> cancelRequest(ctx, sessionId, callId));
    }

    // ------------------------------------------------------------------------------------------
    // Framework-owned durable composition of the integration's service operations
    // ------------------------------------------------------------------------------------------

    /**
     * Prepares the durable POST on the mailbox after its slot has been reserved. The callable must
     * use {@code sessionId + "#" + callId} as its id and {@code Void.class} as its result class.
     * Ordinary preparation failures are recorded; terminal replay skips this method. It is the only
     * default wrapper wired to a reconciler.
     */
    protected DurableCallable<Void> submitRequest(
            RunnerContext ctx, String sessionId, String callId, Object prompt) {
        return new DurableCallable<Void>() {
            @Override
            public String getId() {
                return sessionId + "#" + callId;
            }

            @Override
            public Class<Void> getResultClass() {
                return Void.class;
            }

            @Override
            public Void call() throws Exception {
                setup.callSubmitRequest(sessionId, callId, prompt);
                return null;
            }

            @Override
            public Callable<Void> reconciler() {
                // Recovery probes first through reconcileSubmitRequest, so a landed POST is never
                // duplicated.
                return () -> {
                    setup.reconcileSubmitRequest(sessionId, callId, prompt);
                    return null;
                };
            }
        };
    }

    /**
     * The status probe. It is a direct read-only query on the mailbox thread, so durable execution
     * does not record it and a failover replay probes again.
     */
    protected RunStatus queryStatus(String sessionId, String callId) {
        return setup.callQueryStatus(sessionId, callId);
    }

    /**
     * Prepares the durable wait on the mailbox after reserving its slot: poll the status until the
     * run reaches a terminal state, then fetch the result. The callable must use {@code sessionId +
     * "#" + callId + "#await"} as its id and {@code SubagentResult.class} as its result class.
     * Ordinary preparation failures are recorded; terminal replay skips this method. A probe or
     * fetch failure that escapes the body is a system-level failure: it propagates instead of being
     * folded into an error result.
     */
    protected DurableCallable<SubagentResult> awaitResult(
            RunnerContext ctx, String sessionId, String callId) {
        return new DurableCallable<SubagentResult>() {
            @Override
            public String getId() {
                return sessionId + "#" + callId + "#await";
            }

            @Override
            public Class<SubagentResult> getResultClass() {
                return SubagentResult.class;
            }

            @Override
            public SubagentResult call() throws Exception {
                while (true) {
                    RunStatus probe = setup.callQueryStatus(sessionId, callId);
                    switch (probe.getState()) {
                        case COMPLETED:
                            return setup.callFetchResult(sessionId, callId);
                        case FAILED:
                            return SubagentResult.error(probe.getError());
                        default:
                            // NOT_STARTED or RUNNING: keep probing. A NOT_STARTED run after a
                            // durable POST means the remote session expired; the replay then
                            // observes the fresh state instead of the original probe path.
                            Thread.sleep(
                                    setup.getStatusPollInterval().toMillis(),
                                    setup.getStatusPollInterval().getNano() % 1_000_000);
                    }
                }
            }
        };
    }

    /**
     * The cancellation propagation. The wrapper calls the hook synchronously, so durable execution
     * does not record the propagation and a failover replay propagates it again.
     */
    protected void cancelRequest(RunnerContext ctx, String sessionId, String callId) {
        setup.callCancelRequest(sessionId, callId);
    }
}
