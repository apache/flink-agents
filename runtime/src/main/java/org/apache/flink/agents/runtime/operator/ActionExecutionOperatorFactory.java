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

import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.runtime.actionstate.ActionStateStore;
import org.apache.flink.annotation.VisibleForTesting;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.runtime.jobgraph.OperatorID;
import org.apache.flink.runtime.operators.coordination.OperatorCoordinator;
import org.apache.flink.runtime.operators.coordination.OperatorEventDispatcher;
import org.apache.flink.runtime.operators.coordination.OperatorEventGateway;
import org.apache.flink.streaming.api.operators.AbstractStreamOperatorFactory;
import org.apache.flink.streaming.api.operators.ChainingStrategy;
import org.apache.flink.streaming.api.operators.CoordinatedOperatorFactory;
import org.apache.flink.streaming.api.operators.OneInputStreamOperatorFactory;
import org.apache.flink.streaming.api.operators.StreamOperator;
import org.apache.flink.streaming.api.operators.StreamOperatorParameters;

import javax.annotation.Nullable;

import static org.apache.flink.util.Preconditions.checkArgument;

/** Operator factory for {@link ActionExecutionOperator}. */
public class ActionExecutionOperatorFactory<IN, OUT> extends AbstractStreamOperatorFactory<OUT>
        implements OneInputStreamOperatorFactory<IN, OUT>, CoordinatedOperatorFactory<OUT> {

    private final AgentPlan agentPlan;

    private final Boolean inputIsJava;

    private final boolean pythonKeyIsPickled;

    private final ActionStateStore actionStateStore;

    private final TypeInformation<?> pythonOutputType;

    /**
     * Output type of the agent operator on Java pipelines, captured from {@link
     * #setOutputType(TypeInformation, ExecutionConfig)} when the stream graph is built. {@code
     * null} until then.
     */
    private @Nullable TypeInformation<OUT> javaOutputType;

    private final boolean planUpdatesEnabled;

    public ActionExecutionOperatorFactory(AgentPlan agentPlan, Boolean inputIsJava) {
        this(agentPlan, inputIsJava, false, null);
        checkArgument(
                Boolean.TRUE.equals(inputIsJava),
                "PyFlink input must provide whether its logical key uses pickle serialization");
    }

    public ActionExecutionOperatorFactory(
            AgentPlan agentPlan, Boolean inputIsJava, boolean pythonKeyIsPickled) {
        this(agentPlan, inputIsJava, pythonKeyIsPickled, null);
    }

    public ActionExecutionOperatorFactory(
            AgentPlan agentPlan,
            Boolean inputIsJava,
            boolean pythonKeyIsPickled,
            TypeInformation<?> pythonOutputType) {
        this(agentPlan, inputIsJava, pythonKeyIsPickled, pythonOutputType, false);
    }

    public ActionExecutionOperatorFactory(
            AgentPlan agentPlan,
            Boolean inputIsJava,
            boolean pythonKeyIsPickled,
            TypeInformation<?> pythonOutputType,
            boolean planUpdatesEnabled) {
        this(
                agentPlan,
                inputIsJava,
                pythonKeyIsPickled,
                null,
                pythonOutputType,
                planUpdatesEnabled);
    }

    @VisibleForTesting
    public ActionExecutionOperatorFactory(
            AgentPlan agentPlan, Boolean inputIsJava, ActionStateStore actionStateStore) {
        this(agentPlan, inputIsJava, false, actionStateStore, null, false);
    }

    private ActionExecutionOperatorFactory(
            AgentPlan agentPlan,
            Boolean inputIsJava,
            boolean pythonKeyIsPickled,
            ActionStateStore actionStateStore,
            TypeInformation<?> pythonOutputType,
            boolean planUpdatesEnabled) {
        this.agentPlan = agentPlan;
        this.inputIsJava = inputIsJava;
        this.pythonKeyIsPickled = pythonKeyIsPickled;
        this.actionStateStore = actionStateStore;
        this.pythonOutputType = pythonOutputType;
        this.planUpdatesEnabled = planUpdatesEnabled;
        this.chainingStrategy = ChainingStrategy.ALWAYS;
    }

    @Override
    public <T extends StreamOperator<OUT>> T createStreamOperator(
            StreamOperatorParameters<OUT> parameters) {
        ActionExecutionOperator<IN, OUT> op =
                new ActionExecutionOperator<>(
                        agentPlan,
                        inputIsJava,
                        pythonKeyIsPickled,
                        parameters.getProcessingTimeService(),
                        parameters.getMailboxExecutor(),
                        actionStateStore,
                        inputIsJava ? javaOutputType : pythonOutputType);
        op.setup(
                parameters.getContainingTask(),
                parameters.getStreamConfig(),
                parameters.getOutput());
        if (planUpdatesEnabled) {
            op.enablePlanUpdates();
        }
        final OperatorEventDispatcher dispatcher = parameters.getOperatorEventDispatcher();
        final OperatorID id = op.getOperatorID();
        final OperatorEventGateway gateway = dispatcher.getOperatorEventGateway(id);
        dispatcher.registerEventHandler(id, event -> op.handleOperatorEvent(event, gateway));
        return (T) op;
    }

    @Override
    public boolean isOutputTypeConfigurable() {
        return true;
    }

    @Override
    public void setOutputType(TypeInformation<OUT> type, ExecutionConfig executionConfig) {
        this.javaOutputType = type;
    }

    @Override
    public OperatorCoordinator.Provider getCoordinatorProvider(
            String operatorName, OperatorID operatorId) {
        return new ActionExecutionOperatorCoordinator.Provider(operatorId, planUpdatesEnabled);
    }

    @Override
    public void setChainingStrategy(ChainingStrategy chainingStrategy) {}

    @Override
    public ChainingStrategy getChainingStrategy() {
        return ChainingStrategy.ALWAYS;
    }

    @Override
    public Class<? extends StreamOperator> getStreamOperatorClass(ClassLoader classLoader) {
        return ActionExecutionOperator.class;
    }
}
