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

package org.apache.flink.agents.runtime.operator.planupdate;

import org.apache.flink.runtime.operators.coordination.OperatorEvent;

import javax.annotation.Nullable;

import static org.apache.flink.util.Preconditions.checkNotNull;

/** An event for preparing or activating an AgentPlan revision. */
public abstract class PlanUpdateEvent implements OperatorEvent {
    private static final long serialVersionUID = 1L;

    private final String planId;

    private PlanUpdateEvent(String planId) {
        this.planId = checkNotNull(planId);
    }

    public final String getPlanId() {
        return planId;
    }

    /** Delivers a replacement plan to a subtask for preparation. */
    public static final class Prepare extends PlanUpdateEvent {
        private static final long serialVersionUID = 1L;

        private final String planJson;

        public Prepare(String planId, String planJson) {
            super(planId);
            this.planJson = checkNotNull(planJson);
        }

        public String getPlanJson() {
            return planJson;
        }
    }

    /** Reports whether a subtask prepared the replacement plan. */
    public static final class PreparationResult extends PlanUpdateEvent {
        private static final long serialVersionUID = 1L;

        @Nullable private final String rejectionReason;

        public PreparationResult(String planId, @Nullable String rejectionReason) {
            super(planId);
            this.rejectionReason = rejectionReason;
        }

        /** Returns the rejection reason, or null if preparation succeeded. */
        @Nullable
        public String getRejectionReason() {
            return rejectionReason;
        }
    }

    /** Identifies the checkpoint that will snapshot the prepared plan. */
    public static final class ActivationCheckpoint extends PlanUpdateEvent {
        private static final long serialVersionUID = 1L;

        private final long checkpointId;

        public ActivationCheckpoint(String planId, long checkpointId) {
            super(planId);
            this.checkpointId = checkpointId;
        }

        public long getCheckpointId() {
            return checkpointId;
        }
    }

    /** Instructs a subtask to activate or discard its prepared plan. */
    public static final class ActivationDecision extends PlanUpdateEvent {
        private static final long serialVersionUID = 1L;

        private final boolean activate;

        public ActivationDecision(String planId, boolean activate) {
            super(planId);
            this.activate = activate;
        }

        public boolean shouldActivate() {
            return activate;
        }
    }

    /** Confirms that a subtask has switched to the replacement plan. */
    public static final class Activated extends PlanUpdateEvent {
        private static final long serialVersionUID = 1L;

        public Activated(String planId) {
            super(planId);
        }
    }
}
