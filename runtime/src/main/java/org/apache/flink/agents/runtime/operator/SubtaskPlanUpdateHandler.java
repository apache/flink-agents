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
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.runtime.condition.ActionMatcher;
import org.apache.flink.agents.runtime.operator.planupdate.PlanUpdateEvent;
import org.apache.flink.agents.runtime.python.utils.PythonActionExecutor;
import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.ListStateDescriptor;
import org.apache.flink.api.common.state.OperatorStateStore;
import org.apache.flink.api.common.typeutils.base.StringSerializer;
import org.apache.flink.runtime.operators.coordination.OperatorEventGateway;
import org.apache.flink.runtime.state.StateInitializationContext;
import org.apache.flink.util.function.ThrowingRunnable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Objects;
import java.util.Queue;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import static org.apache.flink.util.Preconditions.checkArgument;
import static org.apache.flink.util.Preconditions.checkNotNull;
import static org.apache.flink.util.Preconditions.checkState;

/** Owns the prepared revision and its checkpoint-to-activation gate on the task. */
final class SubtaskPlanUpdateHandler {
    private static final Logger LOG = LoggerFactory.getLogger(SubtaskPlanUpdateHandler.class);
    private static final String STATE_NAME = "agent-plan-revision-v1";
    private static final ObjectMapper JSON =
            JacksonMapperFactory.builder()
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .build();
    private static final long NO_CHECKPOINT = -1;

    private final int subtaskIndex;
    private final Predicate<AgentPlan> usesCurrentExecutionEngine;
    private final Predicate<AgentPlan> requiresPythonActionExecutor;
    private final BiConsumer<AgentPlan, ActionMatcher> installPlan;
    private final ThrowingRunnable<Exception> processPendingWatermarks;
    private boolean updatesEnabled;
    private ListState<String> state;
    @Nullable private Revision prepared;
    private long activationCheckpoint = NO_CHECKPOINT;
    private boolean waitingForCommit;

    SubtaskPlanUpdateHandler(
            int subtaskIndex,
            Predicate<AgentPlan> usesCurrentExecutionEngine,
            Predicate<AgentPlan> requiresPythonActionExecutor,
            BiConsumer<AgentPlan, ActionMatcher> installPlan,
            ThrowingRunnable<Exception> processPendingWatermarks) {
        this.subtaskIndex = subtaskIndex;
        this.usesCurrentExecutionEngine = usesCurrentExecutionEngine;
        this.requiresPythonActionExecutor = requiresPythonActionExecutor;
        this.installPlan = installPlan;
        this.processPendingWatermarks = processPendingWatermarks;
    }

    void enableUpdates() {
        updatesEnabled = true;
    }

    void initializeState(StateInitializationContext context, AgentPlan initialPlan)
            throws Exception {
        // A previously committed plan remains in effect even if further updates are disabled.
        final OperatorStateStore store = context.getOperatorStateStore();
        if (!updatesEnabled
                && (!context.isRestored()
                        || !store.getRegisteredStateNames().contains(STATE_NAME))) {
            return;
        }
        state =
                store.getUnionListState(
                        new ListStateDescriptor<>(STATE_NAME, StringSerializer.INSTANCE));
        final String json = StateUtils.readSingleValue(context, state, null);
        if (json == null) {
            return;
        }
        final AgentPlan restored = decode(initialPlan, json);
        updatePlanState(json);
        installPlan.accept(restored, new ActionMatcher(restored));
    }

    private AgentPlan decode(AgentPlan currentPlan, String json) throws IOException {
        final JsonNode candidate = JSON.readTree(json);
        final JsonNode current = JSON.readTree(JSON.writeValueAsBytes(currentPlan));
        for (String field : new String[] {"agent_name", "config", "resource_providers"}) {
            if (!Objects.equals(current.get(field), candidate.get(field))) {
                throw new IllegalArgumentException(
                        "An AgentPlan update cannot change " + field + ".");
            }
        }
        final AgentPlan decoded = JSON.treeToValue(candidate, AgentPlan.class);
        final AgentPlan replacement =
                new AgentPlan(
                        decoded.getActions(), currentPlan.getResourceProviders(),
                        currentPlan.getConfig(), currentPlan.getAgentName());
        if (requiresPythonActionExecutor.test(currentPlan)
                != requiresPythonActionExecutor.test(replacement)) {
            throw new IllegalArgumentException(
                    "An AgentPlan update cannot add or remove the Python action runtime.");
        }
        return replacement;
    }

    void handleEvent(
            PlanUpdateEvent event,
            AgentPlan currentPlan,
            @Nullable PythonActionExecutor executor,
            OperatorEventGateway gateway)
            throws Exception {
        if (!updatesEnabled) {
            return;
        }
        if (event instanceof PlanUpdateEvent.Prepare) {
            prepare((PlanUpdateEvent.Prepare) event, currentPlan, executor, gateway);
        } else if (event instanceof PlanUpdateEvent.ActivationCheckpoint) {
            setActivationCheckpoint((PlanUpdateEvent.ActivationCheckpoint) event);
        } else if (event instanceof PlanUpdateEvent.ActivationDecision) {
            final PlanUpdateEvent.ActivationDecision decision =
                    (PlanUpdateEvent.ActivationDecision) event;
            if (decision.shouldActivate()) {
                activate(decision.getPlanId(), executor, gateway);
            } else {
                cancel(decision.getPlanId(), executor);
            }
        } else {
            throw new IllegalArgumentException("Unexpected AgentPlan coordinator event.");
        }
    }

    /** Validates and stages the replacement plan, then reports the result to the coordinator. */
    private void prepare(
            PlanUpdateEvent.Prepare update,
            AgentPlan currentPlan,
            @Nullable PythonActionExecutor executor,
            OperatorEventGateway gateway) {
        final String id = update.getPlanId();
        final String json = update.getPlanJson();
        try {
            final AgentPlan replacement = decode(currentPlan, json);
            final ActionMatcher matcher = new ActionMatcher(replacement);
            checkArgument(
                    usesCurrentExecutionEngine.test(replacement),
                    "An AgentPlan update cannot change the execution engine.");
            if (executor != null) {
                executor.preparePlanUpdate(json);
            }
            prepared = new Revision(id, json, replacement, matcher);
        } catch (Exception | LinkageError error) {
            LOG.warn("Could not prepare AgentPlan revision {}.", id, error);
            gateway.sendEventToCoordinator(
                    new PlanUpdateEvent.PreparationResult(
                            id, "Subtask could not prepare the AgentPlan. See the task log."));
            return;
        }
        gateway.sendEventToCoordinator(new PlanUpdateEvent.PreparationResult(id, null));
    }

    private void setActivationCheckpoint(PlanUpdateEvent.ActivationCheckpoint event) {
        checkState(
                prepared != null && prepared.id.equals(event.getPlanId()),
                "Cannot set the activation checkpoint for an unprepared AgentPlan.");
        activationCheckpoint = event.getCheckpointId();
    }

    /** Finishes old runs before their outputs can be overtaken by the activation barrier. */
    void prepareSnapshotPreBarrier(long checkpointId, ThrowingRunnable<Exception> drain)
            throws Exception {
        if (isActivationCheckpoint(checkpointId)) {
            drain.run();
            // Another chained operator can yield to the mailbox before Flink takes the snapshot.
            waitingForCommit = true;
        }
    }

    void snapshotState(long checkpointId) throws Exception {
        if (isActivationCheckpoint(checkpointId)) {
            checkState(
                    waitingForCommit,
                    "The old AgentPlan must finish before its replacement is snapshotted.");
            updatePlanState(checkNotNull(prepared).json);
            activationCheckpoint = NO_CHECKPOINT;
        }
    }

    private boolean isActivationCheckpoint(long checkpointId) {
        return activationCheckpoint != NO_CHECKPOINT && activationCheckpoint == checkpointId;
    }

    private void updatePlanState(String json) throws Exception {
        // Union state restores the plan to every subtask. Only subtask 0 retains it for
        // subsequent checkpoints, including after a rescale.
        if (subtaskIndex == 0) {
            state.update(Collections.singletonList(json));
        } else {
            state.clear();
        }
    }

    boolean isWaitingForCommit() {
        return waitingForCommit;
    }

    void deferTimer(ThrowingRunnable<Exception> timer) {
        checkNotNull(prepared).deferredTimers.add(timer);
    }

    private void activate(
            String id, @Nullable PythonActionExecutor executor, OperatorEventGateway gateway)
            throws Exception {
        checkState(
                prepared != null
                        && prepared.id.equals(id)
                        && waitingForCommit
                        && activationCheckpoint == NO_CHECKPOINT,
                "Cannot activate an AgentPlan before its checkpoint snapshot.");
        final Revision revision = prepared;
        if (executor != null) {
            executor.finishPlanUpdate(true);
        }
        installPlan.accept(revision.plan, revision.matcher);
        prepared = null;
        waitingForCommit = false;
        revision.runDeferredTimers();
        processPendingWatermarks.run();
        gateway.sendEventToCoordinator(new PlanUpdateEvent.Activated(id));
    }

    private void cancel(String id, @Nullable PythonActionExecutor executor) {
        if (prepared != null && prepared.id.equals(id)) {
            checkState(
                    !waitingForCommit,
                    "An AgentPlan awaiting activation requires checkpoint recovery.");
            prepared = null;
            activationCheckpoint = NO_CHECKPOINT;
            if (executor != null) {
                executor.finishPlanUpdate(false);
            }
        }
    }

    private static final class Revision {
        private final Queue<ThrowingRunnable<Exception>> deferredTimers = new ArrayDeque<>();
        private final String id;
        private final String json;
        private final AgentPlan plan;
        private final ActionMatcher matcher;

        private Revision(String id, String json, AgentPlan plan, ActionMatcher matcher) {
            this.id = id;
            this.json = json;
            this.plan = plan;
            this.matcher = matcher;
        }

        void runDeferredTimers() throws Exception {
            while (!deferredTimers.isEmpty()) {
                deferredTimers.remove().run();
            }
        }
    }
}
