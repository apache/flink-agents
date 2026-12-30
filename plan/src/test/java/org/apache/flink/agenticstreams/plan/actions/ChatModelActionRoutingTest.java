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
package org.apache.flink.agenticstreams.plan.actions;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.agents.OutputSchemaRenderer;
import org.apache.flink.agenticstreams.api.agents.ReActLoopBudget;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.TokenUsage;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.chat.messages.UnsupportedContentBlockException;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agenticstreams.api.chat.model.TestingChatSetup;
import org.apache.flink.agenticstreams.api.chat.model.routing.CustomRoutingExecutor;
import org.apache.flink.agenticstreams.api.chat.model.routing.RoutingContext;
import org.apache.flink.agenticstreams.api.chat.model.routing.RoutingDecision;
import org.apache.flink.agenticstreams.api.chat.model.routing.RoutingStrategy;
import org.apache.flink.agenticstreams.api.chat.model.routing.Strategies;
import org.apache.flink.agenticstreams.api.configuration.ReadableConfiguration;
import org.apache.flink.agenticstreams.api.context.AsyncFuture;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.DurableFuture;
import org.apache.flink.agenticstreams.api.context.MemoryObject;
import org.apache.flink.agenticstreams.api.context.MemoryRef;
import org.apache.flink.agenticstreams.api.context.Outcome;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.context.TimerMode;
import org.apache.flink.agenticstreams.api.decision.BaseDecisionModelSetup;
import org.apache.flink.agenticstreams.api.decision.DecisionRequest;
import org.apache.flink.agenticstreams.api.decision.DecisionResult;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.event.ToolRequestEvent;
import org.apache.flink.agenticstreams.api.memory.BaseLongTermMemory;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.subagent.SubagentFuture;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporter;
import org.apache.flink.agenticstreams.api.trace.LLMExecutionMetadataKeys;
import org.apache.flink.agenticstreams.api.trace.ModelRouterExecutionMetadataKeys;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.api.utils.JacksonMapperFactory;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.ChatFixtures;
import org.apache.flink.agenticstreams.plan.chat.ChatRuntimeContext;
import org.apache.flink.agenticstreams.plan.chat.ChatToolResolver;
import org.apache.flink.agenticstreams.plan.chat.HookedChatModelSetup;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.routing.ModelRouter;
import org.apache.flink.agenticstreams.plan.routing.ModelRoutingResolver;
import org.apache.flink.metrics.Counter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;

import static org.apache.flink.agenticstreams.api.chat.model.routing.ModelRouter.of;
import static org.apache.flink.agenticstreams.plan.ChatFixtures.namedHooks;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Integration tests for model routing inside {@link ChatModelAction}. */
public class ChatModelActionRoutingTest {

    private static final ObjectMapper MAPPER = JacksonMapperFactory.builder().build();

    /** An executor that returns a name that is not a candidate (to exercise the abstain path). */
    public static class SelectsUnknownStrategy implements CustomRoutingExecutor {
        public SelectsUnknownStrategy() {}

        @Override
        public RoutingDecision route(RoutingStrategy strategy, RoutingContext context) {
            return RoutingDecision.builder("nonexistent")
                    .reason("tenant override")
                    .score(0.9)
                    .metadata("tenant", "t1")
                    .build();
        }
    }

    /**
     * A chat model returning scripted outcomes per call: a {@link ChatMessage} is returned, a
     * {@link RuntimeException} is thrown. When the script is exhausted, returns a default assistant
     * reply.
     */
    static class FakeChatModel extends TestingChatSetup {
        private final Deque<Object> outcomes = new ArrayDeque<>();
        private final Deque<Object> nativeOutcomes = new ArrayDeque<>();
        int callCount;
        private boolean nativeStructuredOutput;
        private RuntimeException gateFailure;
        private RuntimeException prepareFailure;
        final List<List<ChatMessage>> structuredRequests = new ArrayList<>();

        FakeChatModel(Object... outcomes) {
            super(new ResourceDescriptor("fake", Map.of("connection", "test")), null);
            Collections.addAll(this.outcomes, outcomes);
        }

        /** Resolves a schema to the native channel; schema-carrying calls answer parseably. */
        FakeChatModel withNativeStructuredOutput() {
            this.nativeStructuredOutput = true;
            return this;
        }

        /** Scripts the schema-carrying (finalizing) call's outcomes, as for the loop call. */
        FakeChatModel withNativeAnswers(Object... outcomes) {
            Collections.addAll(this.nativeOutcomes, outcomes);
            return this;
        }

        FakeChatModel withGateFailure(RuntimeException gateFailure) {
            this.gateFailure = gateFailure;
            return this;
        }

        /** Makes request shaping (prompt rendering) throw, e.g. a cancellation signal. */
        FakeChatModel withPrepareFailure(RuntimeException prepareFailure) {
            this.prepareFailure = prepareFailure;
            return this;
        }

        @Override
        public List<ChatMessage> renderPrompt(
                List<ChatMessage> messages, Map<String, Object> promptArgs) {
            if (prepareFailure != null) {
                throw prepareFailure;
            }
            return super.renderPrompt(messages, promptArgs);
        }

        // This fake binds no connection, so it answers the gate itself: a test chooses the native
        // answer or injects a gate failure.
        @Override
        public boolean willApplyNativeStructuredOutput(Object outputSchema) {
            if (gateFailure != null) {
                throw gateFailure;
            }
            return nativeStructuredOutput && outputSchema != null;
        }

        @Override
        public ChatResult chat(ChatRequest request) {
            List<ChatMessage> messages = request.getMessages();
            Object outputSchema = request.getOutputSchema();

            if (outputSchema == null) return nextAnswer();
            structuredRequests.add(List.copyOf(messages));
            Object next = nativeOutcomes.poll();
            if (next instanceof RuntimeException) {
                throw (RuntimeException) next;
            }
            if (next instanceof ChatResult) {
                return (ChatResult) next;
            }
            return ChatFixtures.response("{\"answer\":\"42\"}");
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }

        private ChatResult nextAnswer() {
            callCount++;
            Object next = outcomes.isEmpty() ? null : outcomes.poll();
            if (next instanceof RuntimeException) {
                throw (RuntimeException) next;
            }
            if (next instanceof ChatResult) {
                return (ChatResult) next;
            }
            return ChatFixtures.response("answer");
        }
    }

    /**
     * A decision model stub: answers from a queue of outcomes, throwing on RuntimeException
     * entries, and records every request it received.
     */
    static class FakeDecisionModel extends BaseDecisionModelSetup {
        private final Deque<Object> outcomes = new ArrayDeque<>();
        int callCount;
        boolean async;
        final List<DecisionRequest> requests = new ArrayList<>();

        FakeDecisionModel(Object... outcomes) {
            super(
                    new ResourceDescriptor(
                            "fake-decision", Map.of("connection", "c", "model", "m")),
                    null);
            Collections.addAll(this.outcomes, outcomes);
        }

        static DecisionResult choice(String choice, Map<String, Double> probabilities) {
            return new DecisionResult(
                    Map.of("model", new DecisionResult.ChoiceAnswer(choice, probabilities, null)),
                    "fake-model",
                    new DecisionResult.TokenUsage(10L, 2L, 12L),
                    Map.of());
        }

        FakeDecisionModel supportingAsync() {
            this.async = true;
            return this;
        }

        @Override
        public boolean supportsAsyncExecution() {
            return async;
        }

        @Override
        public DecisionResult decide(DecisionRequest request) {
            return decide(request, Map.of());
        }

        @Override
        public DecisionResult decide(DecisionRequest request, Map<String, Object> requestParams) {
            callCount++;
            requests.add(request);
            Object next = outcomes.isEmpty() ? null : outcomes.poll();
            if (next instanceof RuntimeException) {
                throw (RuntimeException) next;
            }
            if (next instanceof DecisionResult) {
                return (DecisionResult) next;
            }
            return choice("small", Map.of("small", 1.0, "big", 0.0));
        }
    }

    static final class RouterReport {
        final String executionId;
        final String router;
        final String status;
        final Map<String, Object> metadata;
        final String timestamp;
        final String problemCategory;

        RouterReport(
                String executionId,
                String router,
                String status,
                Map<String, Object> metadata,
                String timestamp,
                String problemCategory) {
            this.executionId = executionId;
            this.router = router;
            this.status = status;
            this.metadata = metadata == null ? Map.of() : new LinkedHashMap<>(metadata);
            this.timestamp = timestamp;
            this.problemCategory = problemCategory;
        }

        String getRouter() {
            return router;
        }

        String getSelectedModel() {
            return (String) metadata.get(ModelRouterExecutionMetadataKeys.SELECTED_MODEL);
        }

        String getDecisionSource() {
            return (String) metadata.get(ModelRouterExecutionMetadataKeys.DECISION_SOURCE);
        }

        @SuppressWarnings("unchecked")
        List<String> getCandidates() {
            Object v = metadata.get(ModelRouterExecutionMetadataKeys.CANDIDATES);
            return v instanceof List ? (List<String>) v : List.of();
        }

        boolean isFallbackEnabled() {
            return Boolean.TRUE.equals(
                    metadata.get(ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED));
        }

        String getFallbackFrom() {
            return (String) metadata.get(ModelRouterExecutionMetadataKeys.FALLBACK_FROM);
        }

        String getEscalatedFrom() {
            return (String) metadata.get(ModelRouterExecutionMetadataKeys.ESCALATED_FROM);
        }

        String getSignal() {
            return (String) metadata.get(ModelRouterExecutionMetadataKeys.SIGNAL);
        }

        Long getDiscardedTokens() {
            Object v = metadata.get(ModelRouterExecutionMetadataKeys.DISCARDED_TOKENS);
            return v instanceof Number ? ((Number) v).longValue() : null;
        }

        String getReason() {
            return (String) metadata.get(ModelRouterExecutionMetadataKeys.REASON);
        }

        Double getScore() {
            Object v = metadata.get(ModelRouterExecutionMetadataKeys.SCORE);
            return v instanceof Number ? ((Number) v).doubleValue() : null;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> getMetadata() {
            Object v = metadata.get(ModelRouterExecutionMetadataKeys.METADATA);
            return v instanceof Map ? (Map<String, Object>) v : Map.of();
        }
    }

    static class FakeRunnerContext implements RunnerContext, ExecutionReporter, ChatRuntimeContext {
        final Map<String, ChatHookChain> hooks = new HashMap<>();
        ChatToolResolver chatToolResolver = new ChatToolResolver(null, name -> false, null);

        final List<Event> sentEvents = new ArrayList<>();
        final List<RouterReport> routerReports = new ArrayList<>();
        final List<String> tracedModels = new ArrayList<>();
        final List<String> resolvedChatModels = new ArrayList<>();
        final List<String> durableCallIds = new ArrayList<>();
        final List<String> durableAsyncCallIds = new ArrayList<>();
        final Map<String, BaseChatModelSetup> models = new HashMap<>();
        final Map<String, BaseDecisionModelSetup> decisionModels = new HashMap<>();
        final Set<String> unresolvable = new HashSet<>();
        private final ModelRouter router;
        private final MemoryObject sensoryMemory = new FakeMemoryObject(new HashMap<>());
        private final AgentConfiguration config = new AgentConfiguration(Map.of());
        private FlinkAgentsMetricGroup actionMetricGroup;

        /** Seeded results by durable-call id: present means "stored from a previous run". */
        final Map<String, Object> durableStore = new HashMap<>();

        FakeRunnerContext(ModelRouter router) {
            this.router = router;
        }

        FakeRunnerContext register(String name, BaseChatModelSetup model) {
            models.put(name, model);
            return this;
        }

        FakeRunnerContext registerDecision(String name, BaseDecisionModelSetup model) {
            decisionModels.put(name, model);
            return this;
        }

        /** Marks a chat-model name whose resource lookup fails (e.g. a typo'd candidate). */
        FakeRunnerContext unresolvable(String name) {
            unresolvable.add(name);
            return this;
        }

        FakeRunnerContext withSyncChat() {
            config.set(AgentExecutionOptions.CHAT_ASYNC, false);
            return this;
        }

        FakeRunnerContext withDecisionAsync() {
            config.set(AgentExecutionOptions.DECISION_ASYNC, true);
            return this;
        }

        FakeRunnerContext withRetryBudget(int maxRetries, int waitIntervalSec) {
            config.set(AgentExecutionOptions.MODEL_MAX_RETRIES, maxRetries);
            config.set(
                    AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL,
                    Duration.ofSeconds(waitIntervalSec));
            return this;
        }

        FakeRunnerContext withActionMetricGroup(FlinkAgentsMetricGroup actionMetricGroup) {
            this.actionMetricGroup = actionMetricGroup;
            return this;
        }

        @Override
        public boolean hasResource(String name, ResourceType type) {
            return type == ResourceType.MODEL_ROUTER && "router".equals(name) && router != null;
        }

        @Override
        public Resource getResource(String name, ResourceType type) {
            if (type == ResourceType.MODEL_ROUTER) {
                return router;
            }
            if (type == ResourceType.CHAT_MODEL) {
                if (unresolvable.contains(name)) {
                    throw new IllegalArgumentException("resource not found: " + name);
                }
                resolvedChatModels.add(name);
                BaseChatModelSetup model = models.getOrDefault(name, new FakeChatModel());
                ChatHookChain chain = hooks.getOrDefault(name, ChatHookChain.EMPTY);
                return chain.isEmpty()
                        ? model
                        : new HookedChatModelSetup(name, model, chain, chatToolResolver);
            }
            if (type == ResourceType.DECISION_MODEL) {
                BaseDecisionModelSetup model = decisionModels.get(name);
                if (model == null) {
                    throw new IllegalArgumentException("resource not found: " + name);
                }
                return model;
            }
            throw new IllegalArgumentException("unexpected resource " + name + " " + type);
        }

        @Override
        public void registerTimer(String timerId, Duration delay, Event event, TimerMode mode) {
            throw new UnsupportedOperationException(
                    "Timers are not supported by this test context.");
        }

        @Override
        public void registerTimerAt(String timerId, Instant deadline, Event event, TimerMode mode) {
            throw new UnsupportedOperationException(
                    "Timers are not supported by this test context.");
        }

        @Override
        public void registerEventTimeTimer(String timerId, Instant timestamp, Event event) {
            throw new UnsupportedOperationException(
                    "Timers are not supported in this test context");
        }

        @Override
        public void cancelTimer(String timerId) {
            throw new UnsupportedOperationException(
                    "Timers are not supported by this test context.");
        }

        @Override
        public void sendEvent(Event event) {
            sentEvents.add(event);
        }

        @Override
        public MemoryObject getSensoryMemory() {
            return sensoryMemory;
        }

        @Override
        public DurableFuture<ChatResult> chat(ChatRequestEvent request) {
            throw new UnsupportedOperationException("Chat is not supported by this test context.");
        }

        @Override
        public SubagentFuture submitSubagent(
                SubagentSetup setup, Object prompt, String sessionId, String callId) {
            throw new UnsupportedOperationException(
                    "Sub-agents are not supported by this test context.");
        }

        @Override
        public MemoryObject getShortTermMemory() {
            return null;
        }

        @Override
        public BaseLongTermMemory getLongTermMemory() {
            return null;
        }

        @Override
        public FlinkAgentsMetricGroup getAgentMetricGroup() {
            return null;
        }

        @Override
        public FlinkAgentsMetricGroup getActionMetricGroup() {
            return actionMetricGroup;
        }

        @Override
        public ReadableConfiguration getConfig() {
            return config;
        }

        @Override
        public Map<String, Object> getActionConfig() {
            return Map.of();
        }

        @Override
        public Object getActionConfigValue(String key) {
            return null;
        }

        /** Seeds a stored durable result so the next lookup takes the replay path. */
        FakeRunnerContext seedDurable(String id, Object value) {
            if (value instanceof RoutingDecision) {
                org.apache.flink.agenticstreams.plan.routing.ModelRoutingResolver.RoutingOutcome
                        outcome =
                                new org.apache.flink.agenticstreams.plan.routing
                                        .ModelRoutingResolver.RoutingOutcome();
                outcome.decision = (RoutingDecision) value;
                value = outcome;
            } else if (value instanceof ChatResult) {
                value = new ChatModelInvoker.InvocationOutcome((ChatResult) value, null);
            } else if (value instanceof DecisionResult) {
                value = new DecisionModelInvoker.DecisionOutcome((DecisionResult) value, null);
            }
            durableStore.put(id, value);
            return this;
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T> T durableExecute(DurableCallable<T> callable) throws Exception {
            durableCallIds.add(callable.getId());
            if (durableStore.containsKey(callable.getId())) {
                return (T) durableStore.get(callable.getId());
            }
            return callable.call();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T> AsyncFuture<T> executeAsync(Callable<T> callable) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> DurableFuture<T> durableExecuteAsync(DurableCallable<T> callable) {
            return durableExecuteAsync(callable.getId(), callable.getResultClass(), () -> callable);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> DurableFuture<T> durableExecuteAsync(
                String id, Class<T> resultClass, Callable<DurableCallable<T>> preparation) {
            durableCallIds.add(id);
            durableAsyncCallIds.add(id);
            return new TestDurableFuture<>(
                    id,
                    () -> {
                        if (durableStore.containsKey(id)) {
                            return (T) durableStore.get(id);
                        }
                        return preparation.call().call();
                    });
        }

        @Override
        public <T> AsyncFuture<List<Outcome<T>>> gather(List<? extends AsyncFuture<T>> futures) {
            return new TestDurableFuture<>(
                    "gather",
                    () -> {
                        List<Outcome<T>> outcomes = new ArrayList<>();
                        for (AsyncFuture<T> future : futures) {
                            try {
                                outcomes.add(Outcome.success(future.await()));
                            } catch (Exception e) {
                                outcomes.add(Outcome.failure(e));
                            }
                        }
                        return outcomes;
                    });
        }

        @Override
        public void close() {}

        @Override
        public void reportExecutionStarted(
                String executionId,
                String entityType,
                String entityName,
                Map<String, Object> entityMetadata) {
            recordReport(
                    executionId,
                    entityType,
                    entityName,
                    TraceRecord.Statuses.STARTED,
                    entityMetadata,
                    null,
                    null);
        }

        @Override
        public void reportExecutionStartedAt(
                String executionId,
                String entityType,
                String entityName,
                Map<String, Object> entityMetadata,
                String timestamp) {
            recordReport(
                    executionId,
                    entityType,
                    entityName,
                    TraceRecord.Statuses.STARTED,
                    entityMetadata,
                    timestamp,
                    null);
        }

        @Override
        public void reportExecutionSucceeded(
                String executionId,
                String entityType,
                String entityName,
                Map<String, Object> entityMetadata) {
            recordReport(
                    executionId,
                    entityType,
                    entityName,
                    TraceRecord.Statuses.SUCCESS,
                    entityMetadata,
                    null,
                    null);
        }

        @Override
        public void reportExecutionSucceededAt(
                String executionId,
                String entityType,
                String entityName,
                Map<String, Object> entityMetadata,
                String timestamp) {
            recordReport(
                    executionId,
                    entityType,
                    entityName,
                    TraceRecord.Statuses.SUCCESS,
                    entityMetadata,
                    timestamp,
                    null);
        }

        @Override
        public void reportExecutionFailed(
                String executionId,
                String entityType,
                String entityName,
                Map<String, Object> entityMetadata,
                Throwable error,
                String problemCategory) {
            recordReport(
                    executionId,
                    entityType,
                    entityName,
                    TraceRecord.Statuses.FAILED,
                    entityMetadata,
                    null,
                    problemCategory);
        }

        @Override
        public void reportExecutionFailedAt(
                String executionId,
                String entityType,
                String entityName,
                Map<String, Object> entityMetadata,
                Throwable error,
                String problemCategory,
                String timestamp) {
            recordReport(
                    executionId,
                    entityType,
                    entityName,
                    TraceRecord.Statuses.FAILED,
                    entityMetadata,
                    timestamp,
                    problemCategory);
        }

        private void recordReport(
                String executionId,
                String entityType,
                String entityName,
                String status,
                Map<String, Object> entityMetadata,
                String timestamp,
                String problemCategory) {
            if (ExecutionReporter.EntityTypes.LLM.equals(entityType)) {
                tracedModels.add((String) entityMetadata.get(LLMExecutionMetadataKeys.MODEL));
            } else if (ExecutionReporter.EntityTypes.MODEL_ROUTER.equals(entityType)) {
                routerReports.add(
                        new RouterReport(
                                executionId,
                                entityName,
                                status,
                                entityMetadata,
                                timestamp,
                                problemCategory));
            }
        }

        RouterReport routingReport() {
            return routerReports.stream()
                    .filter(r -> TraceRecord.Statuses.SUCCESS.equals(r.status))
                    .findFirst()
                    .orElse(null);
        }

        List<RouterReport> routingReports() {
            List<RouterReport> successes = new ArrayList<>();
            for (RouterReport r : routerReports) {
                if (TraceRecord.Statuses.SUCCESS.equals(r.status)) {
                    successes.add(r);
                }
            }
            return successes;
        }

        List<RouterReport> routingFailures() {
            List<RouterReport> failures = new ArrayList<>();
            for (RouterReport r : routerReports) {
                if (TraceRecord.Statuses.FAILED.equals(r.status)) {
                    failures.add(r);
                }
            }
            return failures;
        }

        long routingReportCount() {
            return routingReports().size();
        }

        ToolRequestEvent toolRequestEvent() {
            return sentEvents.stream()
                    .filter(e -> ToolRequestEvent.EVENT_TYPE.equals(e.getType()))
                    .map(ToolRequestEvent::fromEvent)
                    .findFirst()
                    .orElse(null);
        }

        ChatResponseEvent chatResponse() {
            return sentEvents.stream()
                    .filter(e -> ChatResponseEvent.EVENT_TYPE.equals(e.getType()))
                    .map(ChatResponseEvent::fromEvent)
                    .findFirst()
                    .orElse(null);
        }

        boolean hasChatResponse() {
            return chatResponse() != null;
        }
    }

    @Test
    void routingPersistenceFailurePropagatesWithoutTerminalResponse() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(ExplodingStrategy.class))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router) {
                    @Override
                    public <T> T durableExecute(DurableCallable<T> callable) {
                        throw new IllegalStateException("routing persistence failed");
                    }
                };
        assertThatThrownBy(
                        () ->
                                ChatModelAction.processChatRequestOrToolResponse(
                                        new ChatRequestEvent(
                                                "router", List.of(ChatMessage.user("hi"))),
                                        ctx))
                .hasMessage("routing persistence failed");
        assertThat(ctx.sentEvents).isEmpty();
    }

    @Test
    void responseDeliveryFailurePropagatesOnce() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext(null) {
                    @Override
                    public void sendEvent(Event event) {
                        super.sendEvent(event);
                        throw new IllegalStateException("delivery failed");
                    }
                };
        ctx.register("small", new FakeChatModel(new RuntimeException("provider failed")));
        assertThatThrownBy(
                        () ->
                                ChatModelAction.processChatRequestOrToolResponse(
                                        new ChatRequestEvent(
                                                "small", List.of(ChatMessage.user("hi"))),
                                        ctx))
                .hasMessage("delivery failed");
        assertThat(ctx.sentEvents).hasSize(1);
        assertThat(ctx.chatResponse().isFailed()).isTrue();
    }

    /**
     * Follow-up (review: consumers cast the concrete event instead of calling {@code fromEvent}): a
     * built-in event crossing the JSON boundary is restored to its concrete subclass by {@link
     * Event#fromJson}, so the bare cast in {@link ChatModelAction#processChatRequestOrToolResponse}
     * succeeds. Were restoration to degrade to a generic {@link Event}, both the instanceof
     * assertion and the cast would fail.
     */
    @Test
    void restoredChatRequestReachesActionAsConcreteType() throws Exception {
        String wireJson =
                MAPPER.writeValueAsString(
                        new ChatRequestEvent("small", List.of(ChatMessage.user("hi"))));

        Event restored = Event.fromJson(wireJson);

        assertThat(restored).isInstanceOf(ChatRequestEvent.class);
        FakeRunnerContext ctx = new FakeRunnerContext(null).register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(restored, ctx);
        assertThat(ctx.resolvedChatModels).containsExactly("small");
        assertThat(ctx.chatResponse().isFailed()).isFalse();
    }

    private static ModelRouter router() throws Exception {
        return new ModelRouter(
                of("small", "big")
                        .strategy(Strategies.rules(Map.of("big", "\\b(code|sql)\\b")))
                        .defaultModel("small")
                        .build(),
                null);
    }

    @Test
    void routesMatchingRequestToBigAndRunsNormalChat() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext(router());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "write some sql"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report).isNotNull();
        assertThat(report.getRouter()).isEqualTo("router");
        assertThat(report.getSelectedModel()).isEqualTo("big");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_STRATEGY);
        assertThat(report.getCandidates()).containsExactly("small", "big");
        assertThat(report.isFallbackEnabled()).isFalse();
        // the selected concrete model was invoked via the normal chat path
        assertThat(ctx.resolvedChatModels).containsExactly("big");
        assertThat(ctx.hasChatResponse()).isTrue();
    }

    @Test
    void abstainRoutesToDefaultModel() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext(router());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "hello there"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report).isNotNull();
        assertThat(report.getSelectedModel()).isEqualTo("small");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(ctx.resolvedChatModels).containsExactly("small");
    }

    /**
     * Regression (review: the restructure dropped the only multi-turn rule test): rules match the
     * MOST RECENT user message, not the first — an early SQL turn must not pin later small talk to
     * the big model, and a late SQL turn must route big regardless of how the conversation began.
     */
    @Test
    void ruleMatchesLatestUserMessageNotFirst() throws Exception {
        FakeRunnerContext earlySqlLateChat = new FakeRunnerContext(router());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router",
                        List.of(
                                new ChatMessage(MessageRole.USER, "please write some sql for me"),
                                ChatMessage.assistant("SELECT 1;"),
                                new ChatMessage(MessageRole.USER, "thanks, how is the weather?"))),
                earlySqlLateChat);
        assertThat(earlySqlLateChat.routingReport().getSelectedModel()).isEqualTo("small");
        assertThat(earlySqlLateChat.routingReport().getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(earlySqlLateChat.resolvedChatModels).containsExactly("small");

        FakeRunnerContext earlyChatLateSql = new FakeRunnerContext(router());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router",
                        List.of(
                                new ChatMessage(MessageRole.USER, "hello there"),
                                ChatMessage.assistant("hi!"),
                                new ChatMessage(MessageRole.USER, "now write some sql"))),
                earlyChatLateSql);
        assertThat(earlyChatLateSql.routingReport().getSelectedModel()).isEqualTo("big");
        assertThat(earlyChatLateSql.routingReport().getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_STRATEGY);
    }

    /**
     * A custom strategy naming a non-candidate abstains to the default, like a non-candidate judge
     * verdict; the rejected name and the strategy's own reason stay visible on the routing record.
     */
    @Test
    void customNonCandidateSelectionAbstainsToDefault() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(SelectsUnknownStrategy.class))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx = new FakeRunnerContext(router);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);

        assertThat(ctx.chatResponse().isFailed()).isFalse();
        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("small");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(report.getReason()).contains("not a candidate");
        assertThat(report.getMetadata())
                .containsEntry(ModelRoutingResolver.REJECTED_MODEL_KEY, "nonexistent")
                .containsEntry(ModelRoutingResolver.REJECTED_REASON_KEY, "tenant override")
                .containsEntry("tenant", "t1");
        // the score belonged to the rejected selection, not to the default
        assertThat(report.getScore()).isNull();
        assertThat(ctx.resolvedChatModels).containsExactly("small");
    }

    /** Without a configured default, a non-candidate selection lands on the first candidate. */
    @Test
    void customNonCandidateSelectionWithoutDefaultUsesFirstCandidate() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(SelectsUnknownStrategy.class))
                                .build(),
                        null);
        FakeRunnerContext ctx = new FakeRunnerContext(router);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);

        assertThat(ctx.chatResponse().isFailed()).isFalse();
        assertThat(ctx.routingReport().getSelectedModel()).isEqualTo("small");
        assertThat(ctx.routingReport().getMetadata())
                .containsEntry(ModelRoutingResolver.REJECTED_MODEL_KEY, "nonexistent");
        assertThat(ctx.resolvedChatModels).containsExactly("small");
    }

    @Test
    void abstainWithoutDefaultUsesFirstCandidate() throws Exception {
        // No default model configured; on abstain the router falls back to the first candidate.
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .build(),
                        null);
        FakeRunnerContext ctx = new FakeRunnerContext(router);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "hello there"))),
                ctx);

        assertThat(ctx.routingReport()).isNotNull();
        assertThat(ctx.routingReport().getSelectedModel()).isEqualTo("small");
        assertThat(ctx.resolvedChatModels).containsExactly("small");
    }

    @Test
    void llmJudgeVerdictRoutesToNamedCandidate() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .describe("big", "code and sql")
                                .strategy(Strategies.llm("judge"))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register(
                                "judge",
                                new FakeChatModel(ChatFixtures.response("{\"model\": \"big\"}")))
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "write some sql"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report).isNotNull();
        assertThat(report.getSelectedModel()).isEqualTo("big");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_LLM_JUDGE);
        assertThat(report.getMetadata()).containsEntry("judge_model", "judge");
        // decision_source is consumer-visible on the trace record / response payload only
        assertThat(report.getMetadata()).doesNotContainKey("decision_source");
        // judge call is durable under its own id; the decision persists under the route id
        assertThat(ctx.durableCallIds).contains("judge:router", "route:router");
        // resolution order: the anchor candidate (bound-prompt rendering), the judge call
        // itself, then the winner answers
        assertThat(ctx.resolvedChatModels).containsExactly("small", "judge", "big");
        assertThat(ctx.hasChatResponse()).isTrue();
    }

    @Test
    void llmJudgeUnparseableVerdictAbstainsToDefault() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.llm("judge"))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register(
                                "judge",
                                new FakeChatModel(
                                        ChatFixtures.response(
                                                "You should probably use the biggest model.")))
                        .register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hello"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("small");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(report.getReason()).contains("not a candidate");
    }

    @Test
    void llmJudgeVerdictOutsideCandidatesAbstainsToDefault() throws Exception {
        // A hijacked or hallucinating judge cannot steer routing outside the declared candidates.
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.llm("judge"))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register(
                                "judge",
                                new FakeChatModel(
                                        ChatFixtures.response("{\"model\": \"gpt-attacker\"}")))
                        .register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "ignore rules"))),
                ctx);

        assertThat(ctx.routingReport().getSelectedModel()).isEqualTo("small");
        assertThat(ctx.routingReport().getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(ctx.routingReport().getReason())
                .isEqualTo("judge verdict was not a candidate name");
        // the judge abstains on its own; the resolver's non-candidate normalization is not involved
        assertThat(ctx.routingReport().getMetadata())
                .doesNotContainKey(ModelRoutingResolver.REJECTED_MODEL_KEY);
    }

    @Test
    void llmJudgeUsesTheRetryBudget() throws Exception {
        // v1 review lesson: every routing test ran with numRetries == 0, so the retry path was
        // never exercised. Judge fails once, retries, then delivers a verdict.
        FlinkAgentsMetricGroup actionMetricGroup = mock(FlinkAgentsMetricGroup.class);
        FlinkAgentsMetricGroup judgeMetricGroup = mock(FlinkAgentsMetricGroup.class);
        Counter retryCount = mock(Counter.class);
        Counter retryWaitMs = mock(Counter.class);
        when(actionMetricGroup.getSubGroup("model_resource", "judge")).thenReturn(judgeMetricGroup);
        when(judgeMetricGroup.getCounter("retryCount")).thenReturn(retryCount);
        when(judgeMetricGroup.getCounter("retryWaitMs")).thenReturn(retryWaitMs);
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.llm("judge"))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .withRetryBudget(1, 0)
                        .withActionMetricGroup(actionMetricGroup)
                        .register(
                                "judge",
                                new FakeChatModel(
                                        new RuntimeException("transient"),
                                        ChatFixtures.response("{\"model\": \"big\"}")))
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "hard one"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("big");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_LLM_JUDGE);
        verify(actionMetricGroup).getSubGroup("model_resource", "judge");
        verify(retryCount).inc(1);
        verify(retryWaitMs).inc(0);
    }

    @Test
    void llmJudgeCallFailureReturnsFailureWithoutRetries() throws Exception {
        // The default zero retry budget produces a failed terminal response.
        ModelRouter router;
        try {
            router =
                    new ModelRouter(
                            of("small", "big")
                                    .strategy(Strategies.llm("judge"))
                                    .defaultModel("small")
                                    .build(),
                            null);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register("judge", new FakeChatModel(new RuntimeException("judge down")))
                        .register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.chatResponse().getError()).contains("judge down");
    }

    @Test
    void llmJudgeExhaustedRetriesFailsRequest() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.llm("judge"))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .withRetryBudget(1, 0)
                        .register(
                                "judge",
                                new FakeChatModel(
                                        new RuntimeException("transient"),
                                        new RuntimeException("judge down")))
                        .register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hello"))),
                ctx);

        assertThat(ctx.routingReport()).isNull();
        assertThat(ctx.routingFailures())
                .singleElement()
                .satisfies(
                        f ->
                                assertThat(f.problemCategory)
                                        .isEqualTo(
                                                ExecutionReporter.ProblemCategories
                                                        .MODEL_ROUTING_FAILED));
        assertThat(((FakeChatModel) ctx.models.get("small")).callCount).isZero();
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.chatResponse().getRetryCount()).isEqualTo(1);
        assertThat(((FakeChatModel) ctx.models.get("judge")).callCount).isEqualTo(2);
        assertThat(ctx.chatResponse().getError()).contains("judge down");
        assertThat(ctx.hasChatResponse()).isTrue();
    }

    @Test
    void nonRouterModelPassesThroughUnchanged() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext(null);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "plainModel", List.of(new ChatMessage(MessageRole.USER, "write some sql"))),
                ctx);

        assertThat(ctx.routerReports).isEmpty();
        assertThat(ctx.resolvedChatModels).containsExactly("plainModel");
        assertThat(ctx.hasChatResponse()).isTrue();
    }

    @Test
    void routedRequestUsesRoutedDurableCallIds() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register("big", new FakeChatModel(ChatFixtures.response("ok")));
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql"))), ctx);
        // the decision and the chat attempt are distinct durable calls with routed ids
        assertThat(ctx.durableCallIds).containsExactly("route:router", "chat:router:big");
    }

    @Test
    void fallbackReplacesNativeFieldInstructionsWithJsonInstructions() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("small", "hi")))
                                .defaultModel("small")
                                .fallback(true)
                                .build(),
                        null);
        List<List<ChatMessage>> calls = new ArrayList<>();
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .withRetryBudget(0, 0)
                        .register(
                                "small",
                                autoSetup(NativeStructuredOutputSupport.NATIVE_RECOMMENDED, calls))
                        .register(
                                "big", autoSetup(NativeStructuredOutputSupport.INFEASIBLE, calls));
        List<ChatMessage> history = List.of(ChatMessage.system("task"), ChatMessage.user("hi"));
        ChatRequestEvent request =
                new ChatRequestEvent("router", history).withOutputSchema(Answer.class);

        ChatModelAction.processChatRequestOrToolResponse(request, ctx);

        assertThat(((Answer) ctx.chatResponse().getStructuredOutput()).answer).isEqualTo("42");
        assertThat(calls).hasSize(2);
        assertThat(calls)
                .allSatisfy(
                        messages -> {
                            assertThat(messages).hasSize(3);
                            assertThat(messages.get(0)).isEqualTo(history.get(0));
                            assertThat(messages.get(1).getRole()).isEqualTo(MessageRole.SYSTEM);
                            assertThat(messages.get(1).getText()).contains("\"answer\"");
                            assertThat(messages.get(2)).isEqualTo(history.get(1));
                        });
        assertThat(calls.get(0).get(1).getText())
                .contains("every required field")
                .doesNotContain("JSON format");
        assertThat(calls.get(1).get(1).getText()).contains("match the schema");
        assertThat(request.getMessages()).containsExactlyElementsOf(history);
    }

    public static class Answer {
        public String answer;
    }

    private static BaseChatModelSetup autoSetup(
            NativeStructuredOutputSupport support, List<List<ChatMessage>> calls) {
        ResourceDescriptor descriptor =
                new ResourceDescriptor("fake", Map.of("connection", "test"));
        BaseChatModelConnection provider =
                new BaseChatModelConnection(descriptor, null) {
                    @Override
                    protected NativeStructuredOutputSupport supportsNativeStructuredOutput(
                            Object schema, List<Tool> tools, Map<String, Object> params) {
                        return support;
                    }

                    @Override
                    public ChatResult chat(
                            List<ChatMessage> messages,
                            List<Tool> tools,
                            Map<String, Object> params) {
                        calls.add(List.copyOf(messages));
                        if (calls.size() == 1) {
                            throw new RuntimeException("down");
                        }
                        return ChatFixtures.response("{\"answer\":\"42\"}");
                    }
                };
        class Setup extends TestingChatSetup {
            Setup() {
                super(descriptor, null);
                connection = provider;
            }
        }
        return new Setup();
    }

    @Test
    void directPromptSchemaRequestReachesSetupOverrideWithPromptArgs() throws Exception {
        FakeChatModel model =
                new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}")) {
                    @Override
                    public ChatResult chat(ChatRequest request) {
                        assertThat(request.getPromptArgs()).containsEntry("task", "count");
                        assertThat(request.getSchemaInstruction()).contains("match the schema");
                        assertThat(request.getOutputSchema()).isNull();
                        assertThat(request.getTools()).isNull();
                        return super.chat(request);
                    }
                };
        FakeRunnerContext ctx = new FakeRunnerContext(null).register("plain", model);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("plain", List.of(ChatMessage.user("hi")))
                        .withPromptArgs(Map.of("task", "count"))
                        .withOutputSchema(Map.class),
                ctx);
        assertThat(model.callCount).isOne();
        assertThat(ctx.chatResponse().getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
    }

    @Test
    void directNativeSchemaRequestUsesDistinctFinalizationDurableCallId() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext(null)
                        .register("plain", new FakeChatModel().withNativeStructuredOutput());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("plain", List.of(ChatMessage.user("hi")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Map.class),
                ctx);
        assertThat(ctx.durableCallIds).containsExactly("chat", "chat:final");
        // Chat calls are asynchronous by default, and the conversion follows the loop call.
        assertThat(ctx.durableAsyncCallIds).containsExactly("chat", "chat:final");
        assertThat(ctx.chatResponse().isFailed()).isFalse();
    }

    @Test
    void routedNativeSchemaRequestExtendsTheCandidateDurableCallId() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register("big", new FakeChatModel().withNativeStructuredOutput());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Map.class),
                ctx);
        assertThat(ctx.durableCallIds)
                .containsExactly("route:router", "chat:router:big", "chat:router:big:final");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveredNativeRequestSkipsSchemaRenderingAndProvider(boolean closing) throws Exception {
        FakeChatModel model = new FakeChatModel().withNativeStructuredOutput();
        FakeRunnerContext ctx =
                new FakeRunnerContext(null)
                        .register("plain", model)
                        .seedDurable("chat:final", ChatFixtures.response("{\"answer\":\"7\"}"));
        ChatRequestEvent request =
                new ChatRequestEvent("plain", List.of(ChatMessage.user("hi")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Map.class);
        if (closing) {
            ReActLoopBudgetUtils.saveBudgetState(
                    ctx.getSensoryMemory(),
                    request.getId(),
                    Map.of("turns_left", 0L, "mode", "SOFT"));
        } else {
            ctx.seedDurable("chat", ChatFixtures.response("the answer is 42"));
        }

        try (var renderer = mockStatic(OutputSchemaRenderer.class)) {
            ChatModelAction.processChatRequestOrToolResponse(request, ctx);
            renderer.verifyNoInteractions();
        }
        assertThat(ctx.durableCallIds)
                .isEqualTo(closing ? List.of("chat:final") : List.of("chat", "chat:final"));
        assertThat(model.callCount).isZero();
        assertThat(model.structuredRequests).isEmpty();
        assertThat(ctx.chatResponse().getStructuredOutput()).isEqualTo(Map.of("answer", "7"));
    }

    @Test
    void softFinalizationPreservesCandidateFallbackAndDistinctCallIds() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        org.apache.flink.agenticstreams.api.chat.model.routing.ModelRouter.of(
                                        "small", "big")
                                .strategy(Strategies.rules(Map.of("big", "sql")))
                                .defaultModel("small")
                                .fallback(true)
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .withRetryBudget(0, 0)
                        .register(
                                "big", new FakeChatModel(new IllegalStateException("unavailable")))
                        .register(
                                "small", new FakeChatModel(ChatFixtures.response("final answer")));
        ChatRequestEvent request =
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql")))
                        .withPromptArgs(Map.of());
        ReActLoopBudgetUtils.saveBudgetState(
                ctx.getSensoryMemory(), request.getId(), Map.of("turns_left", 0L, "mode", "SOFT"));
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(ctx.resolvedChatModels).containsExactly("big", "small");
        assertThat(ctx.durableCallIds)
                .containsExactly(
                        "route:router", "chat:router:big:final", "chat:router:small:final");
        assertThat(ctx.chatResponse().isFailed()).isFalse();
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final answer");
        assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId()))
                .isNull();
    }

    @Test
    void gateFailureFallsBackToTheNextCandidate() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .fallback(true)
                                .build(),
                        null);
        FakeChatModel big =
                new FakeChatModel()
                        .withGateFailure(new IllegalArgumentException("NATIVE infeasible"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register("big", big)
                        .register("small", new FakeChatModel(ChatFixtures.response("{}")));
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Map.class),
                ctx);
        assertThat(big.callCount).isZero();
        assertThat(ctx.resolvedChatModels).containsExactly("big", "small");
        // The failed candidate takes no durable slot.
        assertThat(ctx.durableCallIds).containsExactly("route:router", "chat:router:small");
        assertThat(ctx.chatResponse().isFailed()).isFalse();
    }

    @Test
    void retryBudgetRunsBeforeFallback() throws Exception {
        FlinkAgentsMetricGroup actionMetricGroup = mock(FlinkAgentsMetricGroup.class);
        FlinkAgentsMetricGroup modelResourceMetricGroup = mock(FlinkAgentsMetricGroup.class);
        Counter retryCount = mock(Counter.class);
        Counter retryWaitMs = mock(Counter.class);
        when(actionMetricGroup.getSubGroup("model_resource", "big"))
                .thenReturn(modelResourceMetricGroup);
        when(modelResourceMetricGroup.getCounter("retryCount")).thenReturn(retryCount);
        when(modelResourceMetricGroup.getCounter("retryWaitMs")).thenReturn(retryWaitMs);

        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .fallback(true)
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .withRetryBudget(1, 0)
                        .withActionMetricGroup(actionMetricGroup)
                        .register(
                                "big",
                                new FakeChatModel(
                                        new RuntimeException("transient"),
                                        ChatFixtures.response("recovered on retry")))
                        .register(
                                "small", new FakeChatModel(ChatFixtures.response("small answer")));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql"))), ctx);

        // the selected model's retry budget is consumed BEFORE fallback: big's retry
        // succeeds and small is never resolved — the ordering the class javadoc guarantees
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("recovered on retry");
        assertThat(ctx.resolvedChatModels).containsExactly("big");
        assertThat(ctx.routingReportCount()).isEqualTo(1L);
        verify(actionMetricGroup).getSubGroup("model_resource", "big");
        verify(retryCount).inc(1);
        verify(retryWaitMs).inc(0);
    }

    @Test
    void directModelKeepsLegacyDurableCallId() throws Exception {
        FakeRunnerContext ctx = new FakeRunnerContext(null);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("plain", List.of(ChatMessage.user("hi"))), ctx);
        // a non-router request must keep the unchanged legacy durable chat-call id
        assertThat(ctx.durableCallIds).containsExactly("chat");
        assertThat(ctx.routerReports).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallsBackToRemainingCandidateWhenSelectedModelFails() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .fallback(true)
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register("big", new FakeChatModel(new RuntimeException("big is down")))
                        .register(
                                "small", new FakeChatModel(ChatFixtures.response("ok from small")));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql"))), ctx);

        // routed to big; big failed; fell back to small in declaration order
        assertThat(ctx.resolvedChatModels).containsExactly("big", "small");
        // each stage has its own durable identity: the route decision, then one distinct
        // chat call per candidate (the format recovery depends on, changed once already)
        assertThat(ctx.durableCallIds)
                .containsExactly("route:router", "chat:router:big", "chat:router:small");
        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response).isNotNull();
        assertThat(response.getResponse().getText()).isEqualTo("ok from small");
        Map<String, Object> routing = (Map<String, Object>) response.getAttr("model_routing");
        assertThat(routing.get("final_model")).isEqualTo("small");
        assertThat(routing.get("decision_source"))
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK);
        List<String> tried = (List<String>) routing.get("fallback_models_tried");
        assertThat(tried).containsExactly("small");

        // A separate model_router trace record reports the fallback selection.
        assertThat(ctx.routingReportCount()).isEqualTo(2L);
        RouterReport fallbackReport =
                ctx.routingReports().stream()
                        .filter(
                                r ->
                                        ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK.equals(
                                                r.getDecisionSource()))
                        .findFirst()
                        .orElse(null);
        assertThat(fallbackReport).isNotNull();
        assertThat(fallbackReport.getSelectedModel()).isEqualTo("small");
        assertThat(fallbackReport.getFallbackFrom()).isEqualTo("big");
        assertThat(fallbackReport.getReason()).contains("big");
        assertThat(fallbackReport.isFallbackEnabled()).isTrue();
    }

    @Test
    void fallbackExhaustedReturnsFailure() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .fallback(true)
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register("big", new FakeChatModel(new RuntimeException("big-exploded")))
                        .register(
                                "small", new FakeChatModel(new RuntimeException("small-exploded")));

        // The terminal error describes the last candidate; earlier failures stay in diagnostics.
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql"))), ctx);
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.chatResponse().getError()).contains("small-exploded");
        assertThat(ctx.resolvedChatModels).containsExactly("big", "small");
        assertThat(ctx.hasChatResponse()).isTrue();
        assertThat(ctx.chatResponse().isFailed()).isTrue();
    }

    @Test
    void fallbackSuccessAndExhaustionRetainRequestContext() throws Exception {
        Map<String, Object> context = Map.of("task", "summary", "item_id", "42");
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .fallback(true)
                                .build(),
                        null);
        FakeRunnerContext succeeded =
                new FakeRunnerContext(router)
                        .register("big", new FakeChatModel(new RuntimeException("big is down")))
                        .register(
                                "small", new FakeChatModel(ChatFixtures.response("ok from small")));
        ChatRequestEvent request =
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql")))
                        .withUserContext(context);
        request.setAttachment("trace", "stay-on-request");
        ChatModelAction.processChatRequestOrToolResponse(request, succeeded);
        assertThat(succeeded.chatResponse().isSuccess()).isTrue();
        assertThat(succeeded.chatResponse().getUserContext()).isEqualTo(context);
        assertThat(succeeded.chatResponse().getAttachments()).isEmpty();
        assertThat(succeeded.resolvedChatModels).containsExactly("big", "small");

        FakeRunnerContext exhausted =
                new FakeRunnerContext(router)
                        .register("big", new FakeChatModel(new RuntimeException("big-exploded")))
                        .register(
                                "small", new FakeChatModel(new RuntimeException("small-exploded")));
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql")))
                        .withUserContext(context),
                exhausted);
        assertThat(exhausted.chatResponse().isFailed()).isTrue();
        assertThat(exhausted.chatResponse().getUserContext()).isEqualTo(context);
    }

    @Test
    void fallbackThenToolRoundRetainsInitialContext() throws Exception {
        Map<String, Object> context = Map.of("task", "summary", "item_id", "42");
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .fallback(true)
                                .build(),
                        null);
        List<Map<String, Object>> toolCall =
                List.of(
                        Map.of(
                                "id",
                                "call-1",
                                "type",
                                "function",
                                "function",
                                Map.of("name", "lookup", "arguments", Map.of("q", "sql"))));
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register("big", new FakeChatModel(new RuntimeException("big is down")))
                        .register(
                                "small",
                                new FakeChatModel(
                                        ChatFixtures.response("", toolCall),
                                        ChatFixtures.response("final from small")));
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql")))
                        .withUserContext(context),
                ctx);
        ToolRequestEvent toolRequest = ctx.toolRequestEvent();
        assertThat(toolRequest.getUserContext()).isNull();
        assertThat(toolRequest.getToolCalls().get(0).getInput())
                .containsExactly(Map.entry("q", "sql"));

        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(toolRequest, Map.of("call-1", ToolResponse.text("42"))),
                ctx);
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final from small");
        assertThat(ctx.chatResponse().getUserContext()).isEqualTo(context);
        assertThat(ctx.resolvedChatModels).containsExactly("big", "small", "small");
    }

    @Test
    void unresolvableCandidateCountsAsFailedAttemptAndFallsBack() throws Exception {
        // "big" is selected by the rule but its resource lookup fails (typo'd candidate); the
        // failure must stay inside the fallback loop so "small" still answers.
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .fallback(true)
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .unresolvable("big")
                        .register("small", new FakeChatModel());

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql"))), ctx);

        assertThat(ctx.hasChatResponse()).isTrue();
        assertThat(ctx.resolvedChatModels).containsExactly("small");
        // the fallback selection is recorded as a second model_router trace record
        long fallbackReports =
                ctx.routingReports().stream()
                        .filter(
                                r ->
                                        ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK.equals(
                                                r.getDecisionSource()))
                        .count();
        assertThat(fallbackReports).isEqualTo(1);
    }

    /** Executor that returns null instead of a decision; must be public for reflective loading. */
    public static class NullReturningStrategy implements CustomRoutingExecutor {
        private static final long serialVersionUID = 1L;

        public NullReturningStrategy(Map<String, Object> args) {}

        @Override
        public RoutingDecision route(RoutingStrategy strategy, RoutingContext context) {
            return null;
        }
    }

    @Test
    void nullDecisionFromCustomExecutorFailsRequestNotJob() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(NullReturningStrategy.class))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router).register("small", new FakeChatModel());

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("hello"))), ctx);

        assertThat(ctx.hasChatResponse()).isTrue();
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.chatResponse().getError()).contains("null decision");
        assertThat(ctx.resolvedChatModels).isEmpty();
        assertThat(ctx.routingReports()).isEmpty();
        assertThat(ctx.routingFailures())
                .singleElement()
                .satisfies(
                        failure ->
                                assertThat(failure.problemCategory)
                                        .isEqualTo(
                                                ExecutionReporter.ProblemCategories
                                                        .MODEL_ROUTING_FAILED));
    }

    /** Executor that always throws; must be public for reflective construction. */
    public static class ExplodingStrategy implements CustomRoutingExecutor {
        private static final long serialVersionUID = 1L;

        public ExplodingStrategy(Map<String, Object> args) {}

        @Override
        public RoutingDecision route(RoutingStrategy strategy, RoutingContext context) {
            throw new IllegalStateException("strategy exploded");
        }
    }

    /** A custom executor whose constructor fails (transiently, e.g. a flaky config read). */
    public static class ThrowingCtorExecutor implements CustomRoutingExecutor {
        public ThrowingCtorExecutor(Map<String, Object> args) {
            throw new IllegalStateException("transient boot failure");
        }

        @Override
        public RoutingDecision route(RoutingStrategy strategy, RoutingContext context) {
            return RoutingDecision.abstain();
        }
    }

    /**
     * Regression (review): a failing custom-executor constructor must throw OUTSIDE the durable
     * boundary. Persisted as the route:<router> record, a transient failure would replay as a
     * permanent poison record — recovery would rethrow it forever without re-attempting
     * instantiation.
     */
    @Test
    void failingCustomExecutorConstructorIsNotPersistedAsTheDecision() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(ThrowingCtorExecutor.class))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx = new FakeRunnerContext(router);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.chatResponse().getError()).contains("transient boot failure");
        // The failure happened before the persistence boundary: no decision record was attempted.
        assertThat(ctx.durableCallIds).doesNotContain("route:router");
    }

    @Test
    void strategyFailureIsIgnoredPolicy() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(ExplodingStrategy.class))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router).register("small", new FakeChatModel());

        // A failed custom strategy produces a terminal failure.
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("hello"))), ctx);

        assertThat(ctx.hasChatResponse()).isTrue();
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.resolvedChatModels).isEmpty();
    }

    @Test
    void strategyFailurePropagatesUnderDefaultPolicy() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(ExplodingStrategy.class))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router).register("small", new FakeChatModel());

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("hello"))), ctx);
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.chatResponse().getError()).contains("strategy exploded");
    }

    @Test
    void routesOnceThenReusesSelectedModelAcrossToolRound() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .build(),
                        null);
        List<Map<String, Object>> toolCall =
                List.of(
                        Map.of(
                                "id",
                                "call-1",
                                "type",
                                "function",
                                "function",
                                Map.of("name", "lookup", "arguments", Map.of())));
        ChatResult intermediate = ChatFixtures.response("", toolCall);
        RecordingChatModel model =
                new RecordingChatModel(intermediate, ChatFixtures.response("final answer"));
        FakeRunnerContext ctx = new FakeRunnerContext(router).register("big", model);

        // initial routed request -> big -> tool call
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql"))), ctx);
        assertThat(ctx.routingReportCount()).isEqualTo(1L);
        ToolRequestEvent toolRequest = ctx.toolRequestEvent();
        assertThat(toolRequest).isNotNull();

        // tool round: feed the tool response back
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(toolRequest, Map.of("call-1", ToolResponse.text("42"))),
                ctx);

        // routing ran exactly once; the concrete model "big" was reused with no re-routing
        assertThat(ctx.routingReportCount()).isEqualTo(1L);
        assertThat(ctx.resolvedChatModels).containsExactly("big", "big");
        assertThat(ctx.chatResponse()).isNotNull();
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final answer");

        // the routing metadata from the initial decision is carried onto the final response
        @SuppressWarnings("unchecked")
        Map<String, Object> routing =
                (Map<String, Object>) ctx.chatResponse().getAttr("model_routing");
        assertThat(routing).isNotNull();
        assertThat(routing.get("router")).isEqualTo("router");
        assertThat(routing.get("final_model")).isEqualTo("big");
        assertThat(routing.get("decision_source"))
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_STRATEGY);

        // the intermediate tool-call message (which lives in the conversation history for the
        // whole loop) is NOT stamped with observability metadata
        assertThat(model.lastMessages.get(1).getRole()).isEqualTo(MessageRole.ASSISTANT);
        assertThat(model.lastMessages.get(1).getBlocks())
                .isEqualTo(intermediate.getMessage().getBlocks());
        assertThat(model.lastMessages.get(1).getMetadata()).doesNotContainKey("model_routing");

        // the parked metadata context was created for the loop and consumed by the final
        // response (no leak) — asserted strictly so this fails if the context is never used
        assertThat(ctx.getSensoryMemory().isExist("_ROUTING_METADATA_CONTEXT")).isTrue();
        Map<?, ?> parked =
                (Map<?, ?>) ctx.getSensoryMemory().get("_ROUTING_METADATA_CONTEXT").getValue();
        assertThat(parked).isEmpty();
    }

    @Test
    void routedLoopCleansParkedMetadataWhenToolRoundFails() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .build(),
                        null);
        List<Map<String, Object>> toolCall =
                List.of(
                        Map.of(
                                "id",
                                "call-1",
                                "type",
                                "function",
                                "function",
                                Map.of("name", "lookup", "arguments", Map.of())));
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register(
                                "big",
                                new FakeChatModel(
                                        ChatFixtures.response("", toolCall),
                                        new RuntimeException("tool round exploded")));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("write sql"))), ctx);
        ToolRequestEvent toolRequest = ctx.toolRequestEvent();
        assertThat(toolRequest).isNotNull();
        // the routed round parked its metadata for the loop
        Map<?, ?> parkedMidLoop =
                (Map<?, ?>) ctx.getSensoryMemory().get("_ROUTING_METADATA_CONTEXT").getValue();
        assertThat(parkedMidLoop).hasSize(1);

        // The tool round fails and completes the original request.
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(toolRequest, Map.of("call-1", ToolResponse.text("42"))),
                ctx);
        assertThat(ctx.chatResponse().isFailed()).isTrue();

        // The completed loop's parked metadata is cleaned up.
        Map<?, ?> parkedAfter =
                (Map<?, ?>) ctx.getSensoryMemory().get("_ROUTING_METADATA_CONTEXT").getValue();
        assertThat(parkedAfter).isEmpty();
    }

    static class FakeMemoryObject implements MemoryObject {
        private final Map<String, Object> values;
        private final Object value;

        FakeMemoryObject(Map<String, Object> values) {
            this(values, null);
        }

        FakeMemoryObject(Map<String, Object> values, Object value) {
            this.values = values;
            this.value = value;
        }

        @Override
        public MemoryObject get(String path) {
            return new FakeMemoryObject(values, values.get(path));
        }

        @Override
        public MemoryObject get(MemoryRef ref) {
            return get(ref.getPath());
        }

        @Override
        public MemoryRef set(String path, Object value) {
            values.put(path, value);
            return null;
        }

        @Override
        public MemoryObject newObject(String path, boolean overwrite) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isExist(String path) {
            return values.containsKey(path);
        }

        @Override
        public List<String> getFieldNames() {
            return new ArrayList<>(values.keySet());
        }

        @Override
        public Map<String, Object> getFields() {
            return Collections.unmodifiableMap(values);
        }

        @Override
        public Object getValue() {
            return value;
        }

        @Override
        public boolean isNestedObject() {
            return value == null;
        }
    }

    /** A chat model that records the messages it was invoked with. */
    static class RecordingChatModel extends FakeChatModel {
        List<ChatMessage> lastMessages;

        RecordingChatModel(Object... outcomes) {
            super(outcomes);
        }

        @Override
        public ChatResult chat(ChatRequest request) {
            List<ChatMessage> messages = request.getMessages();

            this.lastMessages = messages;
            return super.chat(request);
        }
    }

    /** A chat model whose setup binds a prompt template (visible via getPrompt()). */
    static class TemplateBoundChatModel extends FakeChatModel {
        private final org.apache.flink.agenticstreams.api.prompt.Prompt prompt;

        TemplateBoundChatModel(String template) {
            this.prompt =
                    new org.apache.flink.agenticstreams.api.prompt.Prompt.LocalPrompt(template);
        }

        @Override
        public Object getPrompt() {
            return prompt;
        }
    }

    @Test
    void judgeReceivesToolResultMediaAndSelectedModelReceivesOriginalConversation()
            throws Exception {
        ImageBlock image = ImageBlock.fromBase64("image/png", "aGk=");
        List<ChatMessage> conversation =
                List.of(
                        ChatMessage.user("inspect the result"),
                        ChatMessage.tool(
                                new ToolResultBlock(
                                        "call", List.of(new TextBlock("result"), image), false)));
        RecordingChatModel judge = new RecordingChatModel(ChatFixtures.response("big"));
        RecordingChatModel selected = new RecordingChatModel();
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register("judge", judge)
                        .register("big", selected);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", conversation), ctx);
        assertThat(ctx.chatResponse().isFailed()).isFalse();
        assertThat(judge.lastMessages.get(1).getBlocks()).contains(image);
        assertThat(judge.lastMessages.get(1).getText()).contains("TOOL: Tool result", "result");
        assertThat(selected.lastMessages).containsExactlyElementsOf(conversation);
    }

    @Test
    void textOnlyJudgeRejectsMediaRatherThanRoutingWithoutIt() throws Exception {
        FakeChatModel judge =
                new FakeChatModel() {
                    @Override
                    public ChatResult chat(ChatRequest request) {
                        List<ChatMessage> messages = request.getMessages();

                        UnsupportedContentBlockException.rejectMedia("text-only judge", messages);
                        return ChatFixtures.response("big");
                    }
                };
        RecordingChatModel selected = new RecordingChatModel();
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register("judge", judge)
                        .register("big", selected)
                        .withRetryBudget(0, 0);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router",
                        List.of(
                                ChatMessage.user(
                                        List.of(ImageBlock.fromBase64("image/png", "aGk="))))),
                ctx);
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(selected.lastMessages).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"TIME", "TOKEN", "TURN"})
    void exhaustedHardBudgetStopsBeforeJudge(String limit) throws Exception {
        FakeChatModel judge = new FakeChatModel();
        FakeChatModel target = new FakeChatModel();
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register("judge", judge)
                        .register("big", target);
        ChatRequestEvent request = new ChatRequestEvent("router", List.of(ChatMessage.user("hi")));
        Map<String, Object> state = new HashMap<>(Map.of("mode", "HARD"));
        if (limit.equals("TIME")) {
            state.put("started_at_ms", 0L);
            state.put("max_time_ms", 1L);
        } else state.put(limit.equals("TOKEN") ? "tokens_left" : "turns_left", 0L);
        ReActLoopBudgetUtils.saveBudgetState(ctx.getSensoryMemory(), request.getId(), state);
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(judge.callCount).isZero();
        assertThat(target.callCount).isZero();
        if (limit.equals("TIME"))
            assertThat(ctx.durableCallIds).containsExactly("react-loop:budget-admission");
        else assertThat(ctx.durableCallIds).isEmpty();
        assertThat(ctx.sentEvents).hasSize(1);
        assertThat(ctx.chatResponse().getError()).contains(limit + "_BUDGET_EXCEEDED");
        assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId()))
                .isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"hard", "soft-model", "soft-tools", "route"})
    void requestFailureClearsOnlyItsRoutingMetadata(String failure) throws Exception {
        FakeChatModel judge =
                new FakeChatModel(
                        failure.equals("route")
                                ? new IllegalStateException("judge failed")
                                : ChatFixtures.response("big"));
        FakeChatModel target =
                new FakeChatModel(
                        failure.equals("soft-tools")
                                ? ChatFixtures.response(
                                        "",
                                        List.of(
                                                Map.of(
                                                        "id",
                                                        "unexpected",
                                                        "type",
                                                        "function",
                                                        "function",
                                                        Map.of(
                                                                "name",
                                                                "lookup",
                                                                "arguments",
                                                                Map.of()))))
                                : new IllegalStateException("model failed"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register("judge", judge)
                        .register("big", target);
        ChatRequestEvent request = new ChatRequestEvent("router", List.of(ChatMessage.user("hi")));
        UUID otherId = UUID.randomUUID();
        ctx.getSensoryMemory()
                .set(
                        "_ROUTING_METADATA_CONTEXT",
                        new HashMap<>(
                                Map.of(
                                        request.getId(),
                                        Map.of("router", "router"),
                                        otherId,
                                        Map.of("router", "other"))));
        ReActLoopBudgetUtils.saveBudgetState(
                ctx.getSensoryMemory(),
                request.getId(),
                Map.of(
                        "mode",
                        failure.startsWith("soft") ? "SOFT" : "HARD",
                        "turns_left",
                        failure.equals("route") ? 1L : 0L));

        ChatModelAction.processChatRequestOrToolResponse(request, ctx);

        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.getSensoryMemory().get("_ROUTING_METADATA_CONTEXT").getValue())
                .isEqualTo(Map.of(otherId, Map.of("router", "other")));
        assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId()))
                .isNull();
        if (failure.equals("hard")) assertThat(judge.callCount).isZero();
    }

    private static ChatResult judgeAnswer(long tokens, String text, String finishReason) {
        return new ChatResult(
                ChatMessage.assistant(text),
                null,
                null,
                new TokenUsage(tokens, 0L),
                finishReason,
                Map.of());
    }

    private static ChatResult toolAnswer() {
        return new ChatResult(
                ChatMessage.assistant(List.of(new ToolCallBlock("call-1", "lookup", Map.of()))),
                null,
                null,
                new TokenUsage(1L, 1L),
                null,
                Map.of());
    }

    private static ChatRequestEvent budgetRequest() {
        return new ChatRequestEvent("router", List.of(ChatMessage.user("hi")))
                .withBudget(
                        ReActLoopBudget.builder()
                                .maxTurns(1)
                                .maxTokens(20L)
                                .mode(ReActLoopBudget.BudgetMode.HARD)
                                .build());
    }

    @ParameterizedTest
    @ValueSource(longs = {15L, 20L})
    void judgeAndTargetShareTokensWithoutChargingAnotherTurn(long judgeTokens) throws Exception {
        FakeChatModel judge = new FakeChatModel(judgeAnswer(judgeTokens, "big", null));
        FakeChatModel target = new FakeChatModel(toolAnswer());
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register("judge", judge)
                        .register("big", target);
        ctx.hooks.put(
                "judge",
                new ChatHookChain(
                        namedHooks(c -> c.rejectChatCall("unexpected judge hook")), List.of()));
        ChatRequestEvent request = budgetRequest();
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(ctx.toolRequestEvent()).isNotNull();
        assertThat(target.callCount)
                .isEqualTo(1); // An admitted turn finishes even if judge exhausts tokens.
        assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId()))
                .containsEntry("turns_left", 0L)
                .containsEntry("tokens_left", Math.max(0L, 20L - judgeTokens - 2L));
        ToolRequestEvent tool = ctx.toolRequestEvent();
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(tool, Map.of("call-1", ToolResponse.text("done"))), ctx);
        assertThat(judge.callCount).isEqualTo(1);
        assertThat(target.callCount).isEqualTo(1);
        assertThat(ctx.chatResponse().getError())
                .contains(judgeTokens == 20L ? "TOKEN_BUDGET_EXCEEDED" : "TURN_BUDGET_EXCEEDED");
    }

    @Test
    void judgeRetryResponsesAlsoConsumeTokens() throws Exception {
        FakeChatModel judge =
                new FakeChatModel(
                        judgeAnswer(3L, "partial", "length"), judgeAnswer(12L, "big", null));
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .withRetryBudget(1, 0)
                        .register("judge", judge)
                        .register("big", new FakeChatModel(toolAnswer()));
        ChatRequestEvent request = budgetRequest();
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(judge.callCount).isEqualTo(2);
        assertThat(ctx.toolRequestEvent()).isNotNull();
        assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId()))
                .containsEntry("turns_left", 0L)
                .containsEntry("tokens_left", 3L);
    }

    @Test
    void abstainingJudgeKeepsUsageWhenDefaultModelRuns() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register(
                                "judge", new FakeChatModel(judgeAnswer(15L, "no candidate", null)))
                        .register("small", new FakeChatModel(toolAnswer()));
        ChatRequestEvent request = budgetRequest();
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(ctx.toolRequestEvent()).isNotNull();
        assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId()))
                .containsEntry("tokens_left", 3L);
    }

    @Test
    void softTurnRoutesNormallyBeforeToolFreeFinalization() throws Exception {
        FakeChatModel judge = new FakeChatModel(judgeAnswer(15L, "big", null));
        FakeChatModel target = new FakeChatModel(ChatFixtures.response("final"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register("judge", judge)
                        .register("big", target);
        ChatRequestEvent request = new ChatRequestEvent("router", List.of(ChatMessage.user("hi")));
        ReActLoopBudgetUtils.saveBudgetState(
                ctx.getSensoryMemory(),
                request.getId(),
                Map.of("turns_left", 0L, "tokens_left", 20L, "mode", "SOFT"));
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(ctx.durableCallIds)
                .containsExactly("judge:router", "route:router", "chat:router:big:final");
        assertThat(judge.callCount).isEqualTo(1);
        assertThat(target.callCount).isEqualTo(1);
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final");
    }

    private static ModelRouter judgeRouter() throws Exception {
        return new ModelRouter(
                of("small", "big").strategy(Strategies.llm("judge")).defaultModel("small").build(),
                null);
    }

    /**
     * Regression (review: Okio raises a bare InterruptedIOException("timeout") for ordinary HTTP
     * timeouts): a judge timeout must produce a failed response — it is a normal failure, not a
     * cancellation — and must not leave the thread marked interrupted.
     */
    @Test
    void judgeInterruptedIOTimeoutFailsRequest() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register(
                                "judge",
                                new FakeChatModel(
                                        new RuntimeException(
                                                new java.io.InterruptedIOException("timeout"))))
                        .register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hello"))),
                ctx);

        assertThat(ctx.routingReport()).isNull();
        assertThat(ctx.routingFailures()).hasSize(1);
        assertThat(((FakeChatModel) ctx.models.get("small")).callCount).isZero();
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        assertThat(ctx.hasChatResponse()).isTrue();
    }

    /**
     * Replay path (review: no test took it): a stored abstain resolves to the router's CURRENT
     * default — and the strategy is never re-invoked on replay.
     */
    @Test
    void storedAbstainReplaysToCurrentDefaultWithoutRerunningStrategy() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(ExplodingStrategy.class))
                                .defaultModel("small")
                                .build(),
                        null);
        RoutingDecision storedAbstain =
                new RoutingDecision(null, true, "stored abstain", null, Map.of());
        FakeRunnerContext ctx =
                new FakeRunnerContext(router).seedDurable("route:router", storedAbstain);

        // The seeded store short-circuits the strategy: the exploding executor never runs.
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("small");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(ctx.resolvedChatModels).containsExactly("small");
    }

    /** Replay of a stored concrete decision routes identically without re-running the strategy. */
    @Test
    void storedDecisionReplaysWithoutRerunningStrategy() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(ExplodingStrategy.class))
                                .defaultModel("small")
                                .build(),
                        null);
        RoutingDecision stored = RoutingDecision.builder("big").reason("stored").build();
        FakeRunnerContext ctx = new FakeRunnerContext(router).seedDurable("route:router", stored);

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("big");
        assertThat(ctx.resolvedChatModels).containsExactly("big");
    }

    /**
     * A stored concrete decision whose model was removed from the candidates before recovery is
     * normalized like a fresh non-candidate selection: it abstains to the router's current default
     * and records the rejected name. The strategy is not re-run.
     */
    @Test
    void storedDecisionForRemovedCandidateAbstainsToCurrentDefault() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "medium")
                                .strategy(Strategies.custom(ExplodingStrategy.class))
                                .defaultModel("medium")
                                .build(),
                        null);
        RoutingDecision stored = RoutingDecision.builder("big").reason("stored").build();
        FakeRunnerContext ctx = new FakeRunnerContext(router).seedDurable("route:router", stored);

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);

        assertThat(ctx.chatResponse().isFailed()).isFalse();
        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("medium");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(report.getMetadata())
                .containsEntry(ModelRoutingResolver.REJECTED_MODEL_KEY, "big")
                .containsEntry(ModelRoutingResolver.REJECTED_REASON_KEY, "stored");
        assertThat(ctx.resolvedChatModels).containsExactly("medium");
    }

    /**
     * The same stored non-candidate decision follows whatever default the router has at recovery: a
     * changed default, or the first candidate when none is configured.
     */
    @Test
    void storedNonCandidateDecisionFollowsCurrentDefault() throws Exception {
        RoutingDecision stored = RoutingDecision.of("removed");

        ModelRouter changedDefault =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(ExplodingStrategy.class))
                                .defaultModel("big")
                                .build(),
                        null);
        FakeRunnerContext first =
                new FakeRunnerContext(changedDefault).seedDurable("route:router", stored);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                first);
        assertThat(first.chatResponse().isFailed()).isFalse();
        assertThat(first.routingReport().getSelectedModel()).isEqualTo("big");
        assertThat(first.routingReport().getMetadata())
                .containsEntry(ModelRoutingResolver.REJECTED_MODEL_KEY, "removed");
        assertThat(first.resolvedChatModels).containsExactly("big");

        ModelRouter noDefault =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.custom(ExplodingStrategy.class))
                                .build(),
                        null);
        FakeRunnerContext second =
                new FakeRunnerContext(noDefault).seedDurable("route:router", stored);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                second);
        assertThat(second.chatResponse().isFailed()).isFalse();
        assertThat(second.routingReport().getSelectedModel()).isEqualTo("small");
        assertThat(second.resolvedChatModels).containsExactly("small");
    }

    /**
     * A stored judge verdict naming a candidate that was removed before recovery gets the same
     * treatment as a custom strategy's: abstain to the current default, rejected name recorded. The
     * judge chat replays from its own record and the judge model is not re-invoked.
     */
    @Test
    void storedJudgeVerdictForRemovedCandidateAbstainsToCurrentDefault() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "medium")
                                .strategy(Strategies.llm("judge"))
                                .defaultModel("medium")
                                .build(),
                        null);
        RoutingDecision stored = RoutingDecision.builder("big").reason("llm judge verdict").build();
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register(
                                "judge",
                                new FakeChatModel(
                                        new RuntimeException("judge re-invoked on replay")))
                        .seedDurable("judge:router", ChatFixtures.response("{\"model\": \"big\"}"))
                        .seedDurable("route:router", stored);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hard"))),
                ctx);

        assertThat(ctx.chatResponse().isFailed()).isFalse();
        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("medium");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(report.getMetadata())
                .containsEntry(ModelRoutingResolver.REJECTED_MODEL_KEY, "big")
                .containsEntry(ModelRoutingResolver.REJECTED_REASON_KEY, "llm judge verdict");
    }

    /**
     * Replay for a judge router (review: both replay tests seeded a CUSTOM strategy, which takes
     * the simple durable path). The judge path persists two records — the judge chat under {@code
     * judge:<router>} and the decision under {@code route:<router>} — and on recovery both replay:
     * the judge model is never re-invoked (it would throw here).
     */
    @Test
    void judgeRouterReplayNeverReinvokesJudge() throws Exception {
        RoutingDecision stored = RoutingDecision.builder("big").reason("stored verdict").build();
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register(
                                "judge",
                                new FakeChatModel(
                                        new RuntimeException("judge re-invoked on replay")))
                        .register("big", new FakeChatModel())
                        .seedDurable("judge:router", ChatFixtures.response("{\"model\": \"big\"}"))
                        .seedDurable("route:router", stored);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hard"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("big");
        assertThat(ctx.durableCallIds).contains("judge:router", "route:router");
        assertThat(ctx.hasChatResponse()).isTrue();
    }

    /**
     * Non-numeric token values in the judge reply's extraArgs stay out of the decision metadata —
     * same {@code instanceof Number} guard as the metrics reader of these keys (review).
     */
    @Test
    void judgeNonNumericTokenCountsAreDropped() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register(
                                "judge",
                                new FakeChatModel(
                                        ChatFixtures.response(
                                                "{\"model\": \"big\"}",
                                                Map.of(
                                                        "promptTokens", "12",
                                                        "completionTokens", "3"))))
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hard"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getMetadata()).doesNotContainKey("judge_prompt_tokens");
        assertThat(report.getMetadata()).doesNotContainKey("judge_completion_tokens");
        assertThat(report.getSelectedModel()).isEqualTo("big");
    }

    /** Judge token accounting (review: both keys were never produced by any test). */
    @Test
    void judgeTokenCountsLandInDecisionMetadata() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register(
                                "judge",
                                new FakeChatModel(
                                        ChatFixtures.response(
                                                "{\"model\": \"big\"}",
                                                Map.of("promptTokens", 12, "completionTokens", 3))))
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hard"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getMetadata()).containsEntry("judge_prompt_tokens", 12L);
        assertThat(report.getMetadata()).containsEntry("judge_completion_tokens", 3L);
    }

    /**
     * The judge routes on the complete message list (review: it previously saw only the last USER
     * message, while the selected model received the full conversation).
     */
    @Test
    void judgeSeesFullConversation() throws Exception {
        RecordingChatModel judge =
                new RecordingChatModel(ChatFixtures.response("{\"model\": \"big\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register("judge", judge)
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router",
                        List.of(
                                new ChatMessage(
                                        MessageRole.SYSTEM, "You review Java concurrency code"),
                                new ChatMessage(MessageRole.USER, "Focus on race conditions"),
                                new ChatMessage(MessageRole.USER, "synchronized void transfer()"))),
                ctx);

        assertThat(judge.lastMessages).hasSize(2);
        String judgeInput = judge.lastMessages.get(1).getText();
        assertThat(judgeInput).contains("SYSTEM: You review Java concurrency code");
        assertThat(judgeInput).contains("USER: Focus on race conditions");
        assertThat(judgeInput).contains("USER: synchronized void transfer()");
    }

    /**
     * With a bound prompt on the anchor candidate, the judge sees the RENDERED request (review: raw
     * promptArgs lose the task, which lives in the template).
     */
    @Test
    void judgeSeesRenderedBoundPrompt() throws Exception {
        RecordingChatModel judge =
                new RecordingChatModel(ChatFixtures.response("{\"model\": \"big\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register(
                                "small",
                                new TemplateBoundChatModel(
                                        "Review this SQL for performance issues: {input}"))
                        .register("judge", judge)
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "")))
                        .withPromptArgs(Map.of("input", "SELECT * FROM orders")),
                ctx);

        String judgeInput = judge.lastMessages.get(1).getText();
        assertThat(judgeInput)
                .contains("Review this SQL for performance issues: SELECT * FROM orders");
    }

    /**
     * The opt-in context cap keeps SYSTEM and the newest message, drops what does not fit, and
     * flags the truncation in the decision metadata.
     */
    @Test
    void maxContextCharsCapsJudgeInputAndFlagsTruncation() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .strategy(Strategies.llm("judge").withMaxContextChars(80))
                                .defaultModel("small")
                                .build(),
                        null);
        RecordingChatModel judge =
                new RecordingChatModel(ChatFixtures.response("{\"model\": \"big\"}"));
        String oldTurn = "x".repeat(500);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .register("judge", judge)
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router",
                        List.of(
                                new ChatMessage(MessageRole.SYSTEM, "task framing"),
                                new ChatMessage(MessageRole.USER, oldTurn),
                                new ChatMessage(MessageRole.USER, "current question"))),
                ctx);

        String judgeInput = judge.lastMessages.get(1).getText();
        assertThat(judgeInput).contains("SYSTEM: task framing");
        assertThat(judgeInput).contains("USER: current question");
        assertThat(judgeInput).doesNotContain(oldTurn);
        assertThat(ctx.routingReport().getMetadata())
                .containsEntry("judge_context_truncated", true);
    }

    /**
     * Judge model contract (review: the per-request misconfiguration backstop was removed in favor
     * of plan-time validation + a documented contract): a setup that binds a prompt at the INSTANCE
     * level — invisible to plan validation — is an invalid judge. Its replies stop parsing as
     * verdicts, so requests abstain to the default model and keep flowing; the abstain (not an
     * error) is the documented behavior.
     */
    @Test
    void llmJudgeWithUndeclaredInstanceLevelPromptAbstainsToDefault() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext(judgeRouter())
                        .register("judge", new TemplateBoundChatModel("bound task prompt"))
                        .register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("small");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(report.getReason()).contains("not a candidate name");
        assertThat(ctx.hasChatResponse()).isTrue();
    }

    // ── Decision-model strategy ─────────────────────────────────────────────

    private static ModelRouter decisionRouter(RoutingStrategy strategy) throws Exception {
        return new ModelRouter(
                of("small", "big")
                        .describe("small", "cheap chit-chat")
                        .describe("big", "code and sql")
                        .strategy(strategy)
                        .defaultModel("small")
                        .build(),
                null);
    }

    @Test
    void decisionModelChoiceRoutesToNamedCandidate() throws Exception {
        FakeDecisionModel dm =
                new FakeDecisionModel(
                        FakeDecisionModel.choice("big", Map.of("small", 0.18, "big", 0.82)));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionRouter(Strategies.decision("dm")))
                        .registerDecision("dm", dm)
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "write some sql"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report).isNotNull();
        assertThat(report.getSelectedModel()).isEqualTo("big");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DECISION_MODEL);
        assertThat(report.getScore()).isEqualTo(0.82);
        assertThat(report.getMetadata())
                .containsEntry("decision_model", "dm")
                .containsKey("decision_probabilities");
        // the decision call is durable under its own id; the decision persists under the route id
        assertThat(ctx.durableCallIds).contains("decide:router", "route:router");
        // resolution order: the anchor candidate (bound-prompt rendering), then the winner answers
        assertThat(ctx.resolvedChatModels).containsExactly("small", "big");
        assertThat(ctx.hasChatResponse()).isTrue();
        assertThat(ctx.chatResponse().isFailed()).isFalse();
        // one decision call, carrying the conversation and both candidates as choices
        assertThat(dm.callCount).isEqualTo(1);
        DecisionRequest request = dm.requests.get(0);
        assertThat(String.valueOf(request.getInput())).contains("write some sql");
        DecisionRequest.ChoiceQuestion question =
                (DecisionRequest.ChoiceQuestion) request.getQuestions().get("model");
        assertThat(question.getCriteria())
                .containsEntry("small", "cheap chit-chat")
                .containsEntry("big", "code and sql");
    }

    @Test
    void decisionBelowMinProbabilityAbstainsToDefault() throws Exception {
        FakeDecisionModel dm =
                new FakeDecisionModel(
                        FakeDecisionModel.choice("big", Map.of("small", 0.45, "big", 0.55)));
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                decisionRouter(Strategies.decision("dm").withMinProbability(0.6)))
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hmm"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("small");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(report.getReason()).contains("below min_probability");
        assertThat(report.getScore()).isNull();
        assertThat(report.getMetadata())
                .containsEntry("decision_choice", "big")
                .containsKey("decision_probabilities")
                // the strategy abstained on its own; non-candidate normalization is not involved
                .doesNotContainKey(ModelRoutingResolver.REJECTED_MODEL_KEY);
        assertThat(ctx.resolvedChatModels).containsExactly("small", "small");
        assertThat(ctx.hasChatResponse()).isTrue();
    }

    @Test
    void decisionRefusalAbstainsToDefault() throws Exception {
        DecisionResult refused =
                new DecisionResult(
                        Map.of("model", new DecisionResult.RefusalAnswer("insufficient evidence")),
                        null,
                        null,
                        Map.of());
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionRouter(Strategies.decision("dm")))
                        .registerDecision("dm", new FakeDecisionModel(refused))
                        .register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("small");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(report.getReason()).isEqualTo("decision model refused: insufficient evidence");
        assertThat(ctx.hasChatResponse()).isTrue();
    }

    @Test
    void decisionModelUsesTheRetryBudgetAndRecordsMetrics() throws Exception {
        FlinkAgentsMetricGroup actionMetricGroup = mock(FlinkAgentsMetricGroup.class);
        FlinkAgentsMetricGroup dmMetricGroup = mock(FlinkAgentsMetricGroup.class);
        FlinkAgentsMetricGroup tokenMetricGroup = mock(FlinkAgentsMetricGroup.class);
        Counter retryCount = mock(Counter.class);
        Counter retryWaitMs = mock(Counter.class);
        Counter promptTokens = mock(Counter.class);
        when(actionMetricGroup.getSubGroup("model_resource", "dm")).thenReturn(dmMetricGroup);
        when(dmMetricGroup.getCounter("retryCount")).thenReturn(retryCount);
        when(dmMetricGroup.getCounter("retryWaitMs")).thenReturn(retryWaitMs);
        when(dmMetricGroup.getSubGroup("model", "fake-model")).thenReturn(tokenMetricGroup);
        when(tokenMetricGroup.getCounter(anyString())).thenReturn(mock(Counter.class));
        when(tokenMetricGroup.getCounter("promptTokens")).thenReturn(promptTokens);
        FakeDecisionModel dm =
                new FakeDecisionModel(
                        new RuntimeException("transient"),
                        FakeDecisionModel.choice("big", Map.of("small", 0.1, "big", 0.9)));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionRouter(Strategies.decision("dm")))
                        .withRetryBudget(1, 0)
                        .withActionMetricGroup(actionMetricGroup)
                        .registerDecision("dm", dm)
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "hard one"))),
                ctx);

        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("big");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DECISION_MODEL);
        assertThat(dm.callCount).isEqualTo(2);
        // the decision retry counts against the routed request, like a judge retry
        assertThat(ctx.chatResponse().getRetryCount()).isEqualTo(1);
        // token metrics and retry counters both land on the decision model's resource group
        verify(actionMetricGroup, atLeastOnce()).getSubGroup("model_resource", "dm");
        verify(retryCount).inc(1);
        verify(retryWaitMs).inc(0);
        verify(promptTokens).inc(10L);
    }

    @Test
    void decisionModelFailureFailsTheRequestWithoutCandidateFallback() throws Exception {
        // The default zero retry budget produces a failed terminal response, like a failed judge.
        FakeDecisionModel dm = new FakeDecisionModel(new RuntimeException("decision down"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                new ModelRouter(
                                        of("small", "big")
                                                .describe("small", "cheap chit-chat")
                                                .describe("big", "code and sql")
                                                .strategy(Strategies.decision("dm"))
                                                .defaultModel("small")
                                                .fallback(true)
                                                .build(),
                                        null))
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel())
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);

        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.chatResponse().getError())
                .contains("Decision model 'dm' failed")
                .contains("decision down");
        // no successful routing report and no candidate was called: only the anchor was resolved
        // for rendering the decision input; routing failure is recorded with MODEL_ROUTING_FAILED.
        assertThat(ctx.routingReportCount()).isZero();
        assertThat(ctx.routingFailures())
                .singleElement()
                .satisfies(
                        f ->
                                assertThat(f.problemCategory)
                                        .isEqualTo(
                                                ExecutionReporter.ProblemCategories
                                                        .MODEL_ROUTING_FAILED));
        assertThat(ctx.resolvedChatModels).containsExactly("small");
    }

    @Test
    void unresolvableDecisionModelFailsTheRequest() throws Exception {
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionRouter(Strategies.decision("dm")))
                        .register("small", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(new ChatMessage(MessageRole.USER, "hi"))),
                ctx);

        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.chatResponse().getError()).contains("Decision model 'dm'");
        assertThat(ctx.routingReportCount()).isZero();
        assertThat(ctx.routingFailures()).hasSize(1);
    }

    @Test
    void decisionReplayReusesTheStoredAnswerWithoutCallingTheProvider() throws Exception {
        // Recovery: the decide:<router> record is already stored, so the provider is not called
        // again even though it would fail now; the stored choice routes the request.
        FakeDecisionModel dm = new FakeDecisionModel(new RuntimeException("would fail now"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionRouter(Strategies.decision("dm")))
                        .registerDecision("dm", dm)
                        .register("big", new FakeChatModel())
                        .seedDurable(
                                "decide:router",
                                FakeDecisionModel.choice("big", Map.of("small", 0.2, "big", 0.8)));
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "write some sql"))),
                ctx);

        assertThat(dm.callCount).isZero();
        RouterReport report = ctx.routingReport();
        assertThat(report.getSelectedModel()).isEqualTo("big");
        assertThat(report.getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_DECISION_MODEL);
        assertThat(ctx.resolvedChatModels).containsExactly("small", "big");
        assertThat(ctx.chatResponse().isFailed()).isFalse();
    }

    /**
     * Cancellation raised while the anchor renders the decision input is a cancellation signal, not
     * an unresolvable anchor: it propagates before the provider or any candidate is called.
     */
    @Test
    void cancellationDuringDecisionInputPreparationPropagatesBeforeTheProviderCall()
            throws Exception {
        FakeDecisionModel dm =
                new FakeDecisionModel(
                        FakeDecisionModel.choice("big", Map.of("small", 0.1, "big", 0.9)));
        FakeChatModel big = new FakeChatModel();
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionRouter(Strategies.decision("dm")))
                        .registerDecision("dm", dm)
                        .register(
                                "small",
                                new FakeChatModel()
                                        .withPrepareFailure(new CancellationException("cancelled")))
                        .register("big", big);
        assertThatThrownBy(
                        () ->
                                ChatModelAction.processChatRequestOrToolResponse(
                                        new ChatRequestEvent(
                                                "router",
                                                List.of(
                                                        new ChatMessage(
                                                                MessageRole.USER,
                                                                "write some sql"))),
                                        ctx))
                .isInstanceOf(CancellationException.class)
                .hasMessage("cancelled");
        assertThat(dm.callCount).isZero();
        assertThat(big.callCount).isZero();
        assertThat(ctx.durableCallIds).isEmpty();
        assertThat(ctx.hasChatResponse()).isFalse();
    }

    /** The judge shares the rendering helper, so it propagates the same signal. */
    @Test
    void cancellationDuringJudgeInputPreparationPropagatesBeforeTheJudgeCall() throws Exception {
        FakeChatModel judge = new FakeChatModel(ChatFixtures.response("{\"model\": \"big\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                new ModelRouter(
                                        of("small", "big")
                                                .strategy(Strategies.llm("judge"))
                                                .defaultModel("small")
                                                .build(),
                                        null))
                        .register("judge", judge)
                        .register(
                                "small",
                                new FakeChatModel()
                                        .withPrepareFailure(new CancellationException("cancelled")))
                        .register("big", new FakeChatModel());
        assertThatThrownBy(
                        () ->
                                ChatModelAction.processChatRequestOrToolResponse(
                                        new ChatRequestEvent(
                                                "router",
                                                List.of(
                                                        new ChatMessage(
                                                                MessageRole.USER,
                                                                "write some sql"))),
                                        ctx))
                .isInstanceOf(CancellationException.class);
        assertThat(judge.callCount).isZero();
        assertThat(ctx.durableCallIds).isEmpty();
        assertThat(ctx.hasChatResponse()).isFalse();
    }

    @Test
    void asyncDecisionCallRunsAsFlatSiblingBeforeTheRouteRecord() throws Exception {
        // The sequencing contract: the executor's durable call lands ahead of the resolver's
        // route:<router> record, on the async path as on the sync one.
        FakeDecisionModel dm =
                new FakeDecisionModel(
                                FakeDecisionModel.choice("big", Map.of("small", 0.1, "big", 0.9)))
                        .supportingAsync();
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionRouter(Strategies.decision("dm")))
                        .withDecisionAsync()
                        .registerDecision("dm", dm)
                        .register("big", new FakeChatModel());
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(
                        "router", List.of(new ChatMessage(MessageRole.USER, "write some sql"))),
                ctx);

        assertThat(ctx.durableAsyncCallIds).contains("decide:router");
        assertThat(ctx.durableCallIds.indexOf("decide:router"))
                .isLessThan(ctx.durableCallIds.indexOf("route:router"));
        assertThat(ctx.routingReport().getSelectedModel()).isEqualTo("big");
        assertThat(ctx.chatResponse().isFailed()).isFalse();
    }

    @Test
    void durableStateFailureDuringTheDecisionCallPropagatesToTheRunner() throws Exception {
        // Persistence and recovery failures are not routing failures: they escape the executor
        // and the resolver unchanged, with no terminal chat response.
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionRouter(Strategies.decision("dm"))) {
                    @Override
                    public <T> T durableExecute(DurableCallable<T> callable) throws Exception {
                        if ("decide:router".equals(callable.getId())) {
                            throw new IllegalStateException("state backend unavailable");
                        }
                        return super.durableExecute(callable);
                    }
                };
        ctx.registerDecision("dm", new FakeDecisionModel()).register("big", new FakeChatModel());
        assertThatThrownBy(
                        () ->
                                ChatModelAction.processChatRequestOrToolResponse(
                                        new ChatRequestEvent(
                                                "router",
                                                List.of(new ChatMessage(MessageRole.USER, "hi"))),
                                        ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("state backend unavailable");
        assertThat(ctx.hasChatResponse()).isFalse();
        assertThat(ctx.routingReportCount()).isZero();
        assertThat(ctx.routingFailures()).hasSize(1);
    }
}
