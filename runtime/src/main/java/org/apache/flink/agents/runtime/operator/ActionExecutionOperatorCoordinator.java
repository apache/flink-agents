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

package org.apache.flink.agents.runtime.operator;

import org.apache.flink.agents.runtime.operator.planupdate.ExternalCoordinationSupport;
import org.apache.flink.agents.runtime.operator.planupdate.PlanUpdateEvent;
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.runtime.jobgraph.OperatorID;
import org.apache.flink.runtime.operators.coordination.CoordinationRequest;
import org.apache.flink.runtime.operators.coordination.CoordinationRequestHandler;
import org.apache.flink.runtime.operators.coordination.CoordinationResponse;
import org.apache.flink.runtime.operators.coordination.OperatorCoordinator;
import org.apache.flink.runtime.operators.coordination.OperatorEvent;
import org.apache.flink.runtime.rest.handler.RestHandlerException;
import org.apache.flink.shaded.netty4.io.netty.handler.codec.http.HttpResponseStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Coordinates the subtasks of an Agent action execution operator. */
public final class ActionExecutionOperatorCoordinator
        implements OperatorCoordinator, CoordinationRequestHandler {
    private static final Logger LOG =
            LoggerFactory.getLogger(ActionExecutionOperatorCoordinator.class);
    private final Context context;
    private final boolean planUpdatesEnabled;
    private final Map<Integer, SubtaskGateway> gateways = new HashMap<>();
    private final CoordinatorPlanUpdateHandler planUpdateHandler;

    @VisibleForTesting
    ActionExecutionOperatorCoordinator(Context context, boolean planUpdatesEnabled) {
        this.context = context;
        this.planUpdatesEnabled = planUpdatesEnabled;
        this.planUpdateHandler =
                new CoordinatorPlanUpdateHandler(context, Collections.unmodifiableMap(gateways));
    }

    @Override
    public void start() {
        LOG.info(
                "AgentPlan updates for operator {} are {}.",
                context.getOperatorId(),
                planUpdatesEnabled ? "enabled" : "disabled");
    }

    @Override
    public void close() {}

    @Override
    public CompletableFuture<CoordinationResponse> handleCoordinationRequest(
            CoordinationRequest request) {
        if (!planUpdatesEnabled) {
            return CompletableFuture.failedFuture(
                    new RestHandlerException(
                            "AgentPlan updates are disabled for this operator.",
                            HttpResponseStatus.NOT_FOUND));
        }
        final CoordinationResponse response =
                ExternalCoordinationSupport.handle(request, this::handlePlanUpdateRequest);
        if (response == null) {
            return CompletableFuture.failedFuture(
                    new RestHandlerException(
                            "Unsupported AgentPlan coordination request.",
                            HttpResponseStatus.NOT_FOUND));
        }
        return CompletableFuture.completedFuture(response);
    }

    @VisibleForTesting
    String handlePlanUpdateRequest(String payload) {
        return planUpdateHandler.handleRequest(payload);
    }

    @Override
    public void handleEventFromOperator(int subtask, int attemptNumber, OperatorEvent event) {
        if (planUpdatesEnabled
                && isCurrentAttempt(subtask, attemptNumber)
                && event instanceof PlanUpdateEvent) {
            planUpdateHandler.handleEvent(subtask, (PlanUpdateEvent) event);
        }
    }

    @Override
    public void checkpointCoordinator(long checkpointId, CompletableFuture<byte[]> result) {
        planUpdateHandler.checkpoint(checkpointId, result);
    }

    @Override
    public void notifyCheckpointComplete(long checkpointId) {
        planUpdateHandler.notifyCheckpointComplete(checkpointId);
    }

    @Override
    public void notifyCheckpointAborted(long checkpointId) {
        planUpdateHandler.notifyCheckpointAborted(checkpointId);
    }

    @Override
    public void resetToCheckpoint(long checkpointId, @Nullable byte[] checkpointData) {
        gateways.clear();
        planUpdateHandler.resetToCheckpoint(checkpointData);
    }

    @Override
    public void executionAttemptReady(int subtask, int attemptNumber, SubtaskGateway gateway) {
        gateways.put(subtask, gateway);
    }

    @Override
    public void executionAttemptFailed(int subtask, int attemptNumber, @Nullable Throwable cause) {
        if (isCurrentAttempt(subtask, attemptNumber)) {
            subtaskReset(subtask, -1);
        }
    }

    @Override
    public void subtaskReset(int subtask, long checkpointId) {
        gateways.remove(subtask);
        planUpdateHandler.subtaskReset();
    }

    private boolean isCurrentAttempt(int subtask, int attemptNumber) {
        final SubtaskGateway gateway = gateways.get(subtask);
        return gateway != null && gateway.getExecution().getAttemptNumber() == attemptNumber;
    }

    /** Serialized operator coordinator factory. */
    public static final class Provider implements OperatorCoordinator.Provider {
        private static final long serialVersionUID = 1L;
        private final OperatorID operatorId;
        private final boolean updatesEnabled;

        public Provider(OperatorID operatorId, boolean updatesEnabled) {
            this.operatorId = operatorId;
            this.updatesEnabled = updatesEnabled;
        }

        @Override
        public OperatorID getOperatorId() {
            return operatorId;
        }

        @Override
        public OperatorCoordinator create(Context context) {
            if (updatesEnabled && !ExternalCoordinationSupport.isAvailable()) {
                throw new IllegalStateException(
                        "AgentPlan updates require Flink with external operator coordination and a matching Flink Agents distribution.");
            }
            return new ActionExecutionOperatorCoordinator(context, updatesEnabled);
        }
    }
}
