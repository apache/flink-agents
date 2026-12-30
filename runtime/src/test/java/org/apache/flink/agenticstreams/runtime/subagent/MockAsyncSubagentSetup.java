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
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.subagent.BaseAsyncSubagentSetup;
import org.apache.flink.agenticstreams.api.subagent.SubagentResult;

import javax.annotation.Nullable;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Example integration of {@link BaseAsyncSubagentSetup}: an in-memory asynchronous agent service.
 * Demonstrates that an integration only supplies the transport primitives — {@link
 * #callSubmitRequest}, {@link #callQueryStatus} and {@link #callFetchResult} — plus the optional
 * cancel hook; durable composition and replay scheduling stay in the runtime. Counters let tests
 * assert how many times each endpoint was hit.
 */
public class MockAsyncSubagentSetup extends BaseAsyncSubagentSetup {

    private static final String FIELD_QUERIES_UNTIL_COMPLETE = "queries_until_complete";
    private static final String FIELD_FAIL_ON_POST = "fail_on_post";

    /** One recorded remote run, keyed by {@code sessionId#callId}. */
    private static final class Run {
        private final Object result;
        @Nullable private final String error;
        private int queriesRemaining;

        private Run(Object result, @Nullable String error, int queriesRemaining) {
            this.result = result;
            this.error = error;
            this.queriesRemaining = queriesRemaining;
        }
    }

    private final Map<String, Run> runs = new HashMap<>();
    private final int queriesUntilComplete;
    private final boolean failOnPost;

    // Counters are static because the operator materializes a rebuilt instance from the
    // descriptor, so the registered setup a test holds is not the one that runs; call reset()
    // before each independent scenario. They are atomic because the framework bumps them on
    // async pool threads, where batched calls run concurrently.
    private static final AtomicInteger POST_COUNT = new AtomicInteger();
    private static final AtomicInteger STATUS_QUERY_COUNT = new AtomicInteger();
    private static final AtomicInteger FETCH_COUNT = new AtomicInteger();
    private static final AtomicInteger CANCEL_COUNT = new AtomicInteger();

    /** Clears every endpoint counter. Call before each independent scenario. */
    public static void reset() {
        POST_COUNT.set(0);
        STATUS_QUERY_COUNT.set(0);
        FETCH_COUNT.set(0);
        CANCEL_COUNT.set(0);
    }

    public MockAsyncSubagentSetup() {
        this(2, false);
    }

    /**
     * Creates a setup whose runs need {@code queriesUntilComplete} RUNNING probes before turning
     * terminal; {@code failOnPost} makes every submission fail.
     */
    public MockAsyncSubagentSetup(int queriesUntilComplete, boolean failOnPost) {
        this(
                ResourceDescriptor.Builder.newBuilder(MockAsyncSubagentSetup.class.getName())
                        .addInitialArgument(FIELD_QUERIES_UNTIL_COMPLETE, queriesUntilComplete)
                        .addInitialArgument(FIELD_FAIL_ON_POST, failOnPost)
                        // Runs turn terminal after a fixed number of probes rather than after
                        // elapsed time, so probing without a delay keeps the counts identical and
                        // the tests fast.
                        .addInitialArgument(FIELD_STATUS_POLL_INTERVAL, Duration.ZERO)
                        .build(),
                null);
    }

    /** Descriptor-based construction, reading the config the convenience constructor captured. */
    public MockAsyncSubagentSetup(ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);
        this.queriesUntilComplete = descriptor.getArgument(FIELD_QUERIES_UNTIL_COMPLETE, 2);
        this.failOnPost = descriptor.getArgument(FIELD_FAIL_ON_POST, false);
    }

    @Override
    public void callSubmitRequest(String sessionId, String callId, Object prompt) {
        POST_COUNT.incrementAndGet();
        if (failOnPost) {
            throw new IllegalStateException("post failed");
        }
        runs.put(sessionId + "#" + callId, new Run("done:" + prompt, null, queriesUntilComplete));
    }

    @Override
    public RunStatus callQueryStatus(String sessionId, String callId) {
        STATUS_QUERY_COUNT.incrementAndGet();
        Run run = runs.get(sessionId + "#" + callId);
        if (run == null) {
            return RunStatus.notStarted();
        }
        if (run.queriesRemaining > 0) {
            run.queriesRemaining--;
            return RunStatus.running();
        }
        return run.error == null ? RunStatus.completed() : RunStatus.failed(run.error);
    }

    @Override
    public SubagentResult callFetchResult(String sessionId, String callId) {
        FETCH_COUNT.incrementAndGet();
        Run run = runs.get(sessionId + "#" + callId);
        if (run == null) {
            return SubagentResult.error("no run on record");
        }
        return run.error == null ? SubagentResult.ok(run.result) : SubagentResult.error(run.error);
    }

    @Override
    public void callCancelRequest(String sessionId, String callId) {
        CANCEL_COUNT.incrementAndGet();
    }

    /** Test hook: injects a run that already exists remotely, exercising reconciler reuse. */
    public void seedRun(
            String sessionId,
            String callId,
            Object result,
            @Nullable String error,
            int queriesUntilComplete) {
        runs.put(sessionId + "#" + callId, new Run(result, error, queriesUntilComplete));
    }

    /** Number of times the POST endpoint has been hit. */
    public int postCount() {
        return POST_COUNT.get();
    }

    /** Number of times the status endpoint has been probed. */
    public int statusQueryCount() {
        return STATUS_QUERY_COUNT.get();
    }

    /** Number of times the result endpoint has been fetched. */
    public int fetchCount() {
        return FETCH_COUNT.get();
    }

    /** Number of times the cancel hook has been invoked. */
    public int cancelCount() {
        return CANCEL_COUNT.get();
    }

    /** Exposes the pub durable call for unit-style POST and reconciler assertions. */
    public DurableCallable<Void> submitRequestForTest(
            Object prompt, String sessionId, String callId) {
        return new AsyncSubagentExecutor(this, "test")
                .submitRequest(null, sessionId, callId, prompt);
    }

    /** Exposes the await durable call for unit-style assertions. */
    public DurableCallable<SubagentResult> awaitResultForTest(String sessionId, String callId) {
        return new AsyncSubagentExecutor(this, "test").awaitResult(null, sessionId, callId);
    }
}
