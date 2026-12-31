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

package org.apache.flink.agenticstreams.api.subagent;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import javax.annotation.Nullable;

import java.time.Duration;

/**
 * External sub-agent with separate submit, status, and result operations. Invoke through {@link
 * #submit}; submissions and cancellations must be idempotent for the same session and call IDs.
 *
 * <p>Submit, fetch, and recovery callbacks run on async workers. Status queries may also run on the
 * action thread; cancellation runs on the action thread. Service clients must support concurrent
 * calls, and worker callbacks must not access action-confined state.
 */
@Experimental(since = ApiVersions.V1_0_0)
public abstract class BaseAsyncSubagentSetup extends SubagentSetup {
    /** Descriptor argument for the status-poll interval. */
    protected static final String FIELD_STATUS_POLL_INTERVAL = "status_poll_interval";

    /** Delay between status probes; defaults to 500 ms. */
    protected Duration statusPollInterval = Duration.ofMillis(500);

    /** Reads the optional, non-negative {@code status_poll_interval} from the descriptor. */
    protected BaseAsyncSubagentSetup(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        super(descriptor, resourceContext);
        this.statusPollInterval =
                descriptor.getDurationArgument(FIELD_STATUS_POLL_INTERVAL, statusPollInterval);
        if (statusPollInterval.isNegative()) {
            throw new IllegalArgumentException("status_poll_interval must not be negative.");
        }
    }

    /** Interval between framework status probes. */
    public final Duration getStatusPollInterval() {
        return statusPollInterval;
    }

    /** Starts the remote run. Exceptions propagate to the caller of {@link #submit}. */
    public abstract void callSubmitRequest(String sessionId, String callId, Object prompt)
            throws Exception;

    /**
     * Reads the run's status without modifying it. Report service failures as {@link
     * RunStatus#failed}; exceptions propagate rather than becoming a failed status.
     */
    public abstract RunStatus callQueryStatus(String sessionId, String callId);

    /**
     * Fetches a completed run's result. This read must be idempotent because recovery may repeat
     * it. Report service failures in {@link SubagentResult}; exceptions propagate to the caller.
     */
    public abstract SubagentResult callFetchResult(String sessionId, String callId)
            throws Exception;

    /**
     * Recovers an uncertain submission by querying its status and submitting only if it is {@link
     * RunStatus.State#NOT_STARTED}. Query and submission exceptions propagate.
     */
    public void reconcileSubmitRequest(String sessionId, String callId, Object prompt)
            throws Exception {
        RunStatus probe = callQueryStatus(sessionId, callId);
        switch (probe.getState()) {
            case NOT_STARTED:
                // The service has no record of the run: the POST never landed. Start it.
                callSubmitRequest(sessionId, callId, prompt);
                break;
            case RUNNING:
                // The POST landed and the run is in flight; the subsequent await keeps
                // polling it. Nothing to repair.
                break;
            case COMPLETED:
            case FAILED:
                // The run reached a terminal state while the caller was down; the
                // subsequent await picks up the outcome — the fetch or the reported
                // error. Nothing to repair.
                break;
            default:
                // Fail loudly instead of silently skipping an unknown state.
                throw new IllegalStateException("Unknown run state: " + probe.getState());
        }
    }

    /**
     * Cancels the remote run. Defaults to a no-op; implementations must tolerate repeated calls.
     */
    public void callCancelRequest(String sessionId, String callId) {}

    // ------------------------------------------------------------------------------------------
    // The state snapshot of a remote run
    // ------------------------------------------------------------------------------------------

    /**
     * Remote run status returned by {@link #callQueryStatus}. Results are fetched separately via
     * {@link #callFetchResult}.
     */
    public static final class RunStatus {

        /** Lifecycle of the remote run. */
        public enum State {
            NOT_STARTED,
            RUNNING,
            COMPLETED,
            FAILED
        }

        private final State state;
        @Nullable private final String error;

        private RunStatus(State state, @Nullable String error) {
            this.state = state;
            this.error = error;
        }

        /** The service has no record of the run. */
        public static RunStatus notStarted() {
            return new RunStatus(State.NOT_STARTED, null);
        }

        /** The run is in progress. */
        public static RunStatus running() {
            return new RunStatus(State.RUNNING, null);
        }

        /** The run finished successfully. */
        public static RunStatus completed() {
            return new RunStatus(State.COMPLETED, null);
        }

        /** The run failed, carrying the error message. */
        public static RunStatus failed(String error) {
            return new RunStatus(State.FAILED, error);
        }

        public State getState() {
            return state;
        }

        @Nullable
        public String getError() {
            return error;
        }
    }
}
