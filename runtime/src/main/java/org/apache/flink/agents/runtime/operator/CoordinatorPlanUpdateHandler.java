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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.apache.flink.agents.runtime.operator.planupdate.PlanUpdateEvent;
import org.apache.flink.runtime.messages.Acknowledge;
import org.apache.flink.runtime.operators.coordination.OperatorCoordinator.Context;
import org.apache.flink.runtime.operators.coordination.OperatorCoordinator.SubtaskGateway;
import org.apache.flink.util.FlinkException;
import org.apache.flink.util.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Coordinates preparation, checkpointing, and activation of AgentPlan revisions. */
final class CoordinatorPlanUpdateHandler {
    private static final Logger LOG = LoggerFactory.getLogger(CoordinatorPlanUpdateHandler.class);
    private static final ObjectMapper JSON =
            JacksonMapperFactory.builder()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .build();
    private static final int MAX_PLAN_BYTES = 1024 * 1024;
    private static final long NO_CHECKPOINT = -1;
    private static final long PREPARATION_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
    private final Context context;
    private final Map<Integer, SubtaskGateway> gateways;
    private final Set<Integer> prepared = new HashSet<>();
    private final Set<Integer> activated = new HashSet<>();
    private final Set<CompletableFuture<Acknowledge>> preparationDeliveries = new HashSet<>();

    @Nullable private String active;
    @Nullable private String pending;
    @Nullable private String rejected;
    @Nullable private String rejectionReason;
    private long activationCheckpoint = NO_CHECKPOINT;
    private long preparationStarted;
    private boolean committed;
    private boolean failing;

    CoordinatorPlanUpdateHandler(Context context, Map<Integer, SubtaskGateway> gateways) {
        this.context = context;
        this.gateways = gateways;
    }

    String handleRequest(String payload) {
        checkPreparation();
        if (payload.length() > MAX_PLAN_BYTES + 1024) {
            throw new IllegalArgumentException("The AgentPlan request is too large.");
        }
        final JsonNode request;
        try {
            request = JSON.readTree(payload);
        } catch (IOException ignored) {
            throw new IllegalArgumentException("Expected an AgentPlan request object.");
        }
        if (request == null || !request.isObject()) {
            throw new IllegalArgumentException("Expected an AgentPlan request object.");
        }

        switch (request.path("operation").asText()) {
            case "status":
                return status().toString();
            case "submit":
                final JsonNode plan = request.path("plan");
                if (!plan.isObject() || !plan.path("actions").isObject()) {
                    throw new IllegalArgumentException(
                            "plan must be a serialized AgentPlan object.");
                }
                return submit(plan.toString()).toString();
            default:
                throw new IllegalArgumentException("operation must be submit or status.");
        }
    }

    private ObjectNode submit(String plan) {
        final byte[] bytes = plan.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_PLAN_BYTES) {
            throw new IllegalArgumentException("The serialized AgentPlan exceeds 1 MiB.");
        }
        final String id;
        try {
            id = StringUtils.byteToHexString(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable.", error);
        }
        if (id.equals(active) || id.equals(pending)) {
            return status().put("planId", id);
        }
        if (pending != null || gateways.size() != context.currentParallelism()) {
            return status().put(
                            "rejection",
                            pending != null ? "UPDATE_IN_PROGRESS" : "SUBTASKS_NOT_READY");
        }
        pending = id;
        rejected = null;
        rejectionReason = null;
        prepared.clear();
        activated.clear();
        preparationDeliveries.clear();
        preparationStarted = System.nanoTime();
        final PlanUpdateEvent event = new PlanUpdateEvent.Prepare(id, plan);
        gateways.values().forEach(gateway -> preparationDeliveries.add(gateway.sendEvent(event)));
        return status().put("planId", id);
    }

    private ObjectNode status() {
        ObjectNode result = JSON.createObjectNode().put("activePlanId", active);
        if (pending != null) {
            result.put("pendingPlanId", pending);
            if (committed) {
                result.put("committedPlanId", pending);
            }
            result.put(
                    "phase",
                    activationCheckpoint >= 0
                            ? "ACTIVATING"
                            : prepared.size() == context.currentParallelism()
                                    ? "WAITING_FOR_CHECKPOINT"
                                    : "PREPARING");
        } else {
            result.put("phase", "IDLE");
        }
        if (rejected != null) {
            result.put("rejectedPlanId", rejected);
            result.put("rejectionReason", rejectionReason);
        }
        return result;
    }

    void handleEvent(int subtask, PlanUpdateEvent response) {
        if (pending == null) {
            return;
        }
        if (!pending.equals(response.getPlanId())) {
            return;
        }
        if (response instanceof PlanUpdateEvent.Activated && committed) {
            activated.add(subtask);
            if (activated.size() == context.currentParallelism()) {
                active = pending;
                pending = null;
                committed = false;
                LOG.info("Activated AgentPlan {} at checkpoint {}.", active, activationCheckpoint);
                activationCheckpoint = NO_CHECKPOINT;
            }
        } else if (activationCheckpoint == NO_CHECKPOINT
                && response instanceof PlanUpdateEvent.PreparationResult) {
            final String reason =
                    ((PlanUpdateEvent.PreparationResult) response).getRejectionReason();
            if (reason == null) {
                prepared.add(subtask);
            } else {
                reject(reason);
            }
        }
    }

    private void reject(String reason) {
        rejected = pending;
        rejectionReason = reason;
        final PlanUpdateEvent cancel = new PlanUpdateEvent.ActivationDecision(pending, false);
        pending = null;
        preparationDeliveries.clear();
        gateways.values().forEach(gateway -> gateway.sendEvent(cancel));
    }

    void checkpoint(long checkpointId, CompletableFuture<byte[]> result) {
        checkPreparation();
        if (activationCheckpoint >= 0) {
            if (committed) {
                result.complete(pending.getBytes(StandardCharsets.US_ASCII));
            } else {
                result.completeExceptionally(
                        new FlinkException("An AgentPlan activation checkpoint is in progress."));
            }
            return;
        }
        if (checkpointId >= 0
                && pending != null
                && prepared.size() == context.currentParallelism()) {
            activationCheckpoint = checkpointId;
            preparationDeliveries.clear();
            final PlanUpdateEvent activationCheckpointEvent =
                    new PlanUpdateEvent.ActivationCheckpoint(pending, checkpointId);
            // The holder waits for events preceding the coordinator snapshot before injecting
            // barriers.
            gateways.values()
                    .forEach(gateway -> sendActivationEvent(gateway, activationCheckpointEvent));
            result.complete(pending.getBytes(StandardCharsets.US_ASCII));
        } else {
            result.complete(
                    active == null ? new byte[0] : active.getBytes(StandardCharsets.US_ASCII));
        }
    }

    void notifyCheckpointComplete(long checkpointId) {
        if (activationCheckpoint == checkpointId && pending != null && !committed) {
            committed = true;
            final PlanUpdateEvent activate = new PlanUpdateEvent.ActivationDecision(pending, true);
            gateways.values().forEach(gateway -> sendActivationEvent(gateway, activate));
        }
    }

    private void checkPreparation() {
        if (pending == null
                || activationCheckpoint != NO_CHECKPOINT
                || prepared.size() == context.currentParallelism()) {
            return;
        }
        if (preparationDeliveries.stream().anyMatch(CompletableFuture::isCompletedExceptionally)) {
            reject("The AgentPlan could not be delivered to all subtasks.");
        } else if (System.nanoTime() - preparationStarted >= PREPARATION_TIMEOUT_NANOS) {
            reject("AgentPlan preparation timed out.");
        }
    }

    void notifyCheckpointAborted(long checkpointId) {
        if (activationCheckpoint == checkpointId && pending != null && !committed) {
            failActivation();
        }
    }

    private void failActivation() {
        if (!failing) {
            failing = true;
            context.failJob(
                    new FlinkException("AgentPlan activation did not complete for " + pending));
        }
    }

    private void sendActivationEvent(SubtaskGateway gateway, PlanUpdateEvent event) {
        // RPC delivery failure can leave subtasks at different plan revisions.
        gateway.sendEvent(event)
                .whenComplete(
                        (ignored, error) -> {
                            if (error != null) {
                                context.failJob(error);
                            }
                        });
    }

    void resetToCheckpoint(@Nullable byte[] checkpointData) {
        active =
                checkpointData == null || checkpointData.length == 0
                        ? null
                        : new String(checkpointData, StandardCharsets.US_ASCII);
        pending = null;
        prepared.clear();
        activated.clear();
        preparationDeliveries.clear();
        rejected = null;
        rejectionReason = null;
        activationCheckpoint = NO_CHECKPOINT;
        committed = false;
        failing = false;
    }

    void subtaskReset() {
        if (pending != null) {
            if (activationCheckpoint >= 0) {
                failActivation();
            } else {
                reject("A subtask restarted during preparation.");
            }
        }
    }
}
