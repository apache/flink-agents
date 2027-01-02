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

import org.apache.flink.agenticstreams.api.agents.OutputSchema;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.chat.model.ChatRequest;
import org.apache.flink.agenticstreams.api.chat.model.TestingChatSetup;
import org.apache.flink.agenticstreams.api.chat.model.routing.Escalation;
import org.apache.flink.agenticstreams.api.chat.model.routing.QualityContext;
import org.apache.flink.agenticstreams.api.chat.model.routing.QualitySignal;
import org.apache.flink.agenticstreams.api.chat.model.routing.QualitySignals;
import org.apache.flink.agenticstreams.api.chat.model.routing.QualityVerdict;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.decision.DecisionResult;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.event.ToolRequestEvent;
import org.apache.flink.agenticstreams.api.event.ToolResponseEvent;
import org.apache.flink.agenticstreams.api.prompt.Prompt;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.skills.Skills;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.api.tools.ToolMetadata;
import org.apache.flink.agenticstreams.api.tools.ToolParameters;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;
import org.apache.flink.agenticstreams.api.tools.ToolType;
import org.apache.flink.agenticstreams.api.trace.ModelRouterExecutionMetadataKeys;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.plan.ChatFixtures;
import org.apache.flink.agenticstreams.plan.actions.ChatModelActionRoutingTest.FakeChatModel;
import org.apache.flink.agenticstreams.plan.actions.ChatModelActionRoutingTest.FakeDecisionModel;
import org.apache.flink.agenticstreams.plan.actions.ChatModelActionRoutingTest.FakeRunnerContext;
import org.apache.flink.agenticstreams.plan.actions.ChatModelActionRoutingTest.RouterReport;
import org.apache.flink.agenticstreams.plan.chat.ChatToolResolver;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.resource.python.PythonChatModelSetup;
import org.apache.flink.agenticstreams.plan.routing.EscalationEvaluator;
import org.apache.flink.agenticstreams.plan.routing.ModelRouter;
import org.apache.flink.agenticstreams.plan.routing.RoutingMetadata;
import org.apache.flink.agenticstreams.plan.utils.CancellationUtils;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.stream.Collectors;

import static org.apache.flink.agenticstreams.api.chat.model.routing.ModelRouter.of;
import static org.apache.flink.agenticstreams.plan.ChatFixtures.namedHooks;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Quality-triggered escalation through {@link ChatModelAction}: the gate runs after each model
 * round of a tiered request, a rejected round never dispatches its tools, the request sticks to the
 * stronger tier, and the hops are recorded on the response and as {@code model_router} trace
 * records.
 */
class ChatModelActionEscalationTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void escalationAndVerifierShareOneBudgetedTurn(boolean closing) throws Exception {
        ChatRequestEvent request =
                new ChatRequestEvent("router", List.of(ChatMessage.user("hello")));
        UUID id = request.getId();
        List<Long> tokensBeforeBig = new ArrayList<>();
        FakeRunnerContext ctx = new FakeRunnerContext(decisionTiers());
        FakeChatModel small =
                new FakeChatModel(
                        ChatFixtures.response(
                                "weak", Map.of("promptTokens", 3L, "completionTokens", 2L)));
        FakeChatModel big =
                new FakeChatModel(
                        ChatFixtures.response(
                                "strong", Map.of("promptTokens", 1L, "completionTokens", 1L))) {
                    @Override
                    public ChatResult chat(ChatRequest request) {
                        List<ChatMessage> messages = request.getMessages();
                        try {
                            Map<String, Object> state =
                                    ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), id);
                            tokensBeforeBig.add(((Number) state.get("tokens_left")).longValue());
                            assertThat(((Number) state.get("turns_left")).longValue()).isZero();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                        if (closing)
                            assertThat(messages.get(messages.size() - 1).getText())
                                    .contains("Do not call tools");
                        return super.chat(request);
                    }
                };
        FakeDecisionModel verifier = new FakeDecisionModel(verdict(0.1));
        ctx.register("small", small).register("big", big).registerDecision("dm", verifier);
        ReActLoopBudgetUtils.saveBudgetState(
                ctx.getSensoryMemory(),
                id,
                Map.of(
                        "turns_left",
                        closing ? 0L : 1L,
                        "tokens_left",
                        20L,
                        "mode",
                        closing ? "SOFT" : "HARD"));
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(ctx.chatResponse().isSuccess()).isTrue();
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("strong");
        assertThat(tokensBeforeBig).containsExactly(11L);
        assertThat(small.callCount).isEqualTo(1);
        assertThat(big.callCount).isEqualTo(1);
        assertThat(verifier.callCount).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedNativeConversionChargesOnlyCallsThatRan(boolean valid) throws Exception {
        FakeDecisionModel verifier = new FakeDecisionModel(verdict(0.1));
        FakeChatModel small =
                new FakeChatModel(
                                ChatFixtures.response(
                                        "draft",
                                        Map.of("promptTokens", 20L, "completionTokens", 10L)))
                        .withNativeStructuredOutput()
                        .withNativeAnswers(
                                ChatFixtures.response(
                                        valid ? "{\"answer\":\"42\"}" : "not json",
                                        Map.of("promptTokens", 5L, "completionTokens", 2L)));
        FakeChatModel big =
                new FakeChatModel(
                        ChatFixtures.response(
                                "",
                                LOOKUP_CALL,
                                Map.of("promptTokens", 1L, "completionTokens", 1L)));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", verifier)
                        .register("small", small)
                        .register("big", big);
        ChatRequestEvent request =
                new ChatRequestEvent("router", List.of(ChatMessage.user("hi")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Map.class);
        ReActLoopBudgetUtils.saveBudgetState(
                ctx.getSensoryMemory(),
                request.getId(),
                Map.of("turns_left", 1L, "tokens_left", 100L, "mode", "HARD"));
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(ctx.toolRequestEvent()).isNotNull();
        assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId()))
                .containsEntry("turns_left", 0L)
                .containsEntry("tokens_left", valid ? 57L : 61L);
        assertThat(verifier.callCount).isEqualTo(valid ? 1 : 0);
        assertThat(routingReports(ctx).get(1).getDiscardedTokens()).isEqualTo(37L);
    }

    @Test
    void softNativeFinalizationIsEvaluatedWithoutAnotherConversion() throws Exception {
        FakeChatModel small = new FakeChatModel().withNativeStructuredOutput();
        FakeChatModel big = new FakeChatModel();
        FakeDecisionModel verifier = new FakeDecisionModel(verdict(0.99));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", verifier)
                        .register("small", small)
                        .register("big", big);
        ChatRequestEvent request =
                new ChatRequestEvent("router", List.of(ChatMessage.user("hi")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Map.class);
        ReActLoopBudgetUtils.saveBudgetState(
                ctx.getSensoryMemory(), request.getId(), Map.of("turns_left", 0L, "mode", "SOFT"));
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(ctx.chatResponse().isSuccess()).isTrue();
        assertThat(ctx.chatResponse().getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        assertThat(small.callCount).isZero();
        assertThat(small.structuredRequests).hasSize(1);
        assertThat(big.callCount).isZero();
        assertThat(verifier.callCount).isEqualTo(1);
        assertThat(ctx.durableCallIds)
                .containsSubsequence("chat:router:small:final", "escalate:router:small");
    }

    /** A tool with a schema requiring {@code q}. */
    static final class LookupTool extends Tool {
        LookupTool() {
            super(
                    new ToolMetadata(
                            "lookup",
                            "Look something up.",
                            "{\"type\":\"object\",\"properties\":{\"q\":{\"type\":\"string\"}},"
                                    + "\"required\":[\"q\"]}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            return ToolResponse.text("unused");
        }
    }

    /** A chat model stub that has the lookup tool. */
    static final class ToolingChatModel extends FakeChatModel {
        ToolingChatModel(Object... outcomes) {
            super(outcomes);
        }

        @Override
        public List<Tool> getTools() {
            return List.of(new LookupTool());
        }
    }

    @Test
    void addedToolPassesTheGateAndRuns() throws Exception {
        LookupTool lookup = new LookupTool();
        ResourceContext scope = mock(ResourceContext.class);
        when(scope.getResource("lookup", ResourceType.TOOL)).thenReturn(lookup);
        FakeChatModel candidate =
                new FakeChatModel() {
                    @Override
                    public ChatResult chat(ChatRequest request) {
                        List<Tool> tools = request.getTools();
                        assertThat(tools).containsExactly(lookup);
                        return ChatFixtures.response("", LOOKUP_CALL);
                    }
                };
        candidate.getToolNames().add("removed");
        FakeRunnerContext ctx =
                new FakeRunnerContext(tiered(Escalation.tiers("small", "big"), false)) {
                    @Override
                    public Resource getResource(String name, ResourceType type) {
                        if (type == ResourceType.TOOL) {
                            assertThat(name).isEqualTo("lookup");
                            return lookup;
                        }
                        return super.getResource(name, type);
                    }
                }.register("small", candidate);
        ctx.chatToolResolver = new ChatToolResolver(scope, "lookup"::equals, null);
        ctx.hooks.put(
                "small",
                new ChatHookChain(
                        namedHooks(
                                c ->
                                        c.replaceArguments(
                                                c.getRequest().getArguments().toBuilder()
                                                        .setToolNames(List.of("lookup"))
                                                        .build())),
                        List.of()));
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("hi"))), ctx);
        ToolRequestEvent event = ctx.toolRequestEvent();
        ToolCallAction.processToolRequest(event, ctx);
        ToolResponseEvent response =
                (ToolResponseEvent) ctx.sentEvents.get(ctx.sentEvents.size() - 1);
        assertThat(ChatFixtures.responseFor(response, "call-1").isSuccess()).isTrue();
        assertThat(candidate.getToolNames()).containsExactly("removed");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void unknownToolInCachedCallFailsBeforeGateOrDispatch(boolean gated) throws Exception {
        FakeChatModel model = new FakeChatModel();
        FakeChatModel fallback = new FakeChatModel(ChatFixtures.response("safe"));
        ResourceContext scope = mock(ResourceContext.class);
        FakeRunnerContext ctx =
                new FakeRunnerContext(gated ? tiered(Escalation.tiers("small", "big"), true) : null)
                        .register("small", model)
                        .register("big", fallback);
        ctx.chatToolResolver = new ChatToolResolver(scope, name -> false, null);
        ChatMessage cached = ChatFixtures.response("", LOOKUP_CALL).getMessage();
        ctx.hooks.put(
                "small",
                new ChatHookChain(
                        namedHooks(
                                c ->
                                        c.replaceArguments(
                                                        c.getRequest().getArguments().toBuilder()
                                                                .setToolNames(List.of("lookup"))
                                                                .build())
                                                .setResultMessage(cached)),
                        List.of()));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(gated ? "router" : "small", List.of(ChatMessage.user("hi"))),
                ctx);
        assertThat(model.callCount).isZero();
        verify(scope, never()).getResource("lookup", ResourceType.TOOL);
        if (gated) {
            assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("safe");
            assertThat(routing(ctx.chatResponse())).containsEntry("decision_source", "fallback");
        } else {
            assertThat(ctx.chatResponse().isFailed()).isTrue();
            assertThat(ctx.chatResponse().getError())
                    .contains("Unknown tool selected by chat hook: lookup");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void removedToolCannotPassValidationOrRun(boolean gated) throws Exception {
        FakeChatModel small = new ToolingChatModel(ChatFixtures.response("", LOOKUP_CALL));
        small.getToolNames().add("lookup");
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                gated ? tiered(Escalation.tiers("small", "big"), false) : null)
                        .register("small", small)
                        .register("big", new FakeChatModel(ChatFixtures.response("safe")));
        ctx.hooks.put(
                "small",
                new ChatHookChain(
                        namedHooks(
                                c ->
                                        c.replaceArguments(
                                                c.getRequest().getArguments().toBuilder()
                                                        .setToolNames(List.of())
                                                        .build())),
                        List.of()));
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent(gated ? "router" : "small", List.of(ChatMessage.user("hi"))),
                ctx);
        if (gated) {
            assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("safe");
        } else {
            ToolCallAction.processToolRequest(ctx.toolRequestEvent(), ctx);
            ToolResponseEvent denied =
                    (ToolResponseEvent) ctx.sentEvents.get(ctx.sentEvents.size() - 1);
            assertThat(ChatFixtures.responseFor(denied, "call-1").getError())
                    .contains("not enabled");
        }
    }

    @Test
    void replayOfPostFailureDuringConversionPreservesFallbackAndTokenUsage() throws Exception {
        FakeChatModel small =
                new FakeChatModel(
                                ChatFixtures.response(
                                        "draft",
                                        Map.of("promptTokens", 3L, "completionTokens", 2L)))
                        .withNativeStructuredOutput()
                        .withNativeAnswers(
                                ChatFixtures.response(
                                        "{}", Map.of("promptTokens", 2L, "completionTokens", 1L)));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("", LOOKUP_CALL));
        FakeRunnerContext ctx =
                ChatHookInvocationTest.replayingContext(
                                tiered(Escalation.tiers("small", "big"), true), false)
                        .withRetryBudget(2, 0)
                        .register("small", small)
                        .register("big", big);
        List<String> postCalls = new ArrayList<>();
        ctx.hooks.put(
                "small",
                new ChatHookChain(
                        List.of(),
                        namedHooks(
                                c -> {
                                    postCalls.add(c.getRequest().getSetupName());
                                    throw new IllegalArgumentException("post failed");
                                })));
        ChatRequestEvent request =
                new ChatRequestEvent("router", List.of(ChatMessage.user("hi")))
                        .withOutputSchema(Map.class);
        for (int i = 0; i < 2; i++) {
            ctx.sentEvents.clear();
            ctx.durableCallIds.clear();
            ReActLoopBudgetUtils.saveBudgetState(
                    ctx.getSensoryMemory(),
                    request.getId(),
                    Map.of("tokens_left", 100L, "turns_left", 2L, "mode", "HARD"));
            ChatModelAction.processChatRequestOrToolResponse(request, ctx);
            assertThat(ctx.toolRequestEvent().getModel()).isEqualTo("big");
            assertThat(ctx.durableCallIds)
                    .containsExactly(
                            "route:router",
                            "chat:router:small:pre",
                            "chat:router:small",
                            "chat:router:small:final",
                            "chat:router:big");
            assertThat(ReActLoopBudgetUtils.getBudgetState(ctx.getSensoryMemory(), request.getId()))
                    .containsEntry("tokens_left", 92L);
        }
        assertThat(postCalls).containsExactly("small");
        assertThat(small.callCount).isOne();
        assertThat(small.structuredRequests).hasSize(1);
        assertThat(big.callCount).isOne();
    }

    /** Escalates an answer whose text is exactly "weak". */
    public static final class WeakAnswerSignal implements QualitySignal {
        @Override
        public QualityVerdict evaluate(QualityContext context) {
            return "weak".equals(context.getResponse().getText())
                    ? QualityVerdict.escalate("answer flagged weak")
                    : QualityVerdict.accept();
        }
    }

    private static final List<Map<String, Object>> LOOKUP_CALL =
            List.of(
                    Map.of(
                            "id",
                            "call-1",
                            "type",
                            "function",
                            "function",
                            Map.of("name", "lookup", "arguments", Map.of("q", "x"))));

    private static DecisionResult verdict(double probabilityTrue) {
        return new DecisionResult(
                Map.of("quality", new DecisionResult.PredicateAnswer(probabilityTrue)),
                "fake-verifier",
                new DecisionResult.TokenUsage(3L, 1L, 4L),
                Map.of());
    }

    private static ModelRouter tiered(Escalation escalation, boolean fallback) throws Exception {
        return new ModelRouter(
                of("small", "big").escalation(escalation).fallback(fallback).build(), null);
    }

    private static ModelRouter decisionTiers() throws Exception {
        return tiered(
                Escalation.tiers("small", "big").when(QualitySignals.decision("dm", 0.7)), false);
    }

    private static void send(FakeRunnerContext ctx, String text) throws Exception {
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user(text))), ctx);
    }

    private static List<RouterReport> routingReports(FakeRunnerContext ctx) {
        return ctx.routingReports();
    }

    /** The most recent tool request; {@code ctx.toolRequestEvent()} returns the first one. */
    private static ToolRequestEvent lastToolRequest(FakeRunnerContext ctx) {
        List<ToolRequestEvent> requests =
                ctx.sentEvents.stream()
                        .filter(e -> ToolRequestEvent.EVENT_TYPE.equals(e.getType()))
                        .map(ToolRequestEvent::fromEvent)
                        .collect(Collectors.toList());
        return requests.isEmpty() ? null : requests.get(requests.size() - 1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> routing(ChatResponseEvent response) {
        return (Map<String, Object>) response.getAttr("model_routing");
    }

    @Test
    void lowVerifierProbabilityEscalatesToTheNextTierAndRecordsTheHop() throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.3));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel(ChatFixtures.response("draft")))
                        .register("big", new FakeChatModel(ChatFixtures.response("final")));
        send(ctx, "write sql");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getResponse().getText()).isEqualTo("final");
        Map<String, Object> routing = routing(response);
        assertThat(routing)
                .containsEntry("selected_model", "small")
                .containsEntry("final_model", "big")
                .containsEntry(
                        RoutingMetadata.DECISION_SOURCE_KEY,
                        ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION)
                .containsEntry("escalation_attempted", true)
                .containsEntry("fallback_attempted", false);
        List<Map<String, Object>> hops = (List<Map<String, Object>>) routing.get("escalations");
        assertThat(hops).hasSize(1);
        assertThat(hops.get(0))
                .containsEntry("from", "small")
                .containsEntry("to", "big")
                .containsEntry("signal", "decision_model:dm")
                .containsEntry("score", 0.3);
        assertThat((String) hops.get(0).get("reason")).contains("below min_probability 0.7");
        // One verifier call, one escalation record after the initial decision record.
        assertThat(dm.callCount).isEqualTo(1);
        List<RouterReport> reports = routingReports(ctx);
        assertThat(reports).hasSize(2);
        assertThat(reports.get(1).getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION);
        assertThat(reports.get(1).getSelectedModel()).isEqualTo("big");
        assertThat(reports.get(1).getScore()).isEqualTo(0.3);
        assertThat(reports.get(1).getEscalatedFrom()).isEqualTo("small");
        assertThat(ctx.durableCallIds)
                .containsExactly(
                        "route:router",
                        "chat:router:small",
                        "escalate:router:small",
                        "chat:router:big");
    }

    @Test
    void anAcceptedAnswerStaysOnItsTier() throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.95));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel(ChatFixtures.response("fine")))
                        .register("big", new FakeChatModel(ChatFixtures.response("unused")));
        send(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.getResponse().getText()).isEqualTo("fine");
        assertThat(routing(response))
                .containsEntry("final_model", "small")
                .containsEntry("escalation_attempted", false)
                .containsEntry("escalated_tokens", 0L)
                .containsEntry(
                        RoutingMetadata.DECISION_SOURCE_KEY,
                        ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT);
        assertThat(ctx.resolvedChatModels).doesNotContain("big");
        assertThat(routingReports(ctx)).hasSize(1);
    }

    @Test
    void anEmptyAnswerEscalatesStructurallyWithoutCallingTheVerifier() throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.99));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel(ChatFixtures.response("")))
                        .register("big", new FakeChatModel(ChatFixtures.response("final")));
        send(ctx, "hello");

        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final");
        assertThat(dm.callCount).isZero();
        List<Map<String, Object>> hops =
                (List<Map<String, Object>>) routing(ctx.chatResponse()).get("escalations");
        assertThat(hops.get(0)).containsEntry("signal", "structural");
        assertThat((String) hops.get(0).get("reason")).contains("empty response");
    }

    private static void sendWithSchema(FakeRunnerContext ctx, String text) throws Exception {
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user(text)))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Map.class),
                ctx);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> hops(ChatResponseEvent response) {
        return (List<Map<String, Object>>) routing(response).get("escalations");
    }

    public static final class CheckTaskMessages implements QualitySignal {
        @Override
        public QualityVerdict evaluate(QualityContext context) {
            assertThat(context.getMessages())
                    .extracting(ChatMessage::getText)
                    .containsExactly("hello");
            return QualityVerdict.accept();
        }
    }

    @Test
    void schemaInstructionOnlyReachesTheProvider() throws Exception {
        ModelRouter router =
                tiered(
                        Escalation.tiers("small", "big")
                                .when(QualitySignals.custom(CheckTaskMessages.class)),
                        false);
        FakeChatModel small =
                new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}")) {
                    @Override
                    public ChatResult chat(ChatRequest request) {
                        assertThat(request.getSchemaInstruction()).contains("match the schema");
                        return super.chat(request);
                    }
                };
        FakeRunnerContext ctx = new FakeRunnerContext(router).register("small", small);
        sendWithSchema(ctx, "hello");
        assertThat(ctx.chatResponse().getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        assertThat(ctx.durableCallIds).contains("escalate:router:small:0");
    }

    @Test
    void anEmptyAnswerUnderAnOutputSchemaEscalatesInsteadOfFailingToParse() throws Exception {
        FakeChatModel small =
                new FakeChatModel(ChatFixtures.response("")).withNativeStructuredOutput();
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big)
                        .withRetryBudget(2, 0);
        sendWithSchema(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        assertThat(small.structuredRequests).isEmpty();
        assertThat(small.callCount).isEqualTo(1);
        assertThat(big.callCount).isEqualTo(1);
        assertThat(hops(response)).hasSize(1);
        assertThat(hops(response).get(0))
                .containsEntry("from", "small")
                .containsEntry("to", "big")
                .containsEntry("signal", "structural");
        assertThat((String) hops(response).get(0).get("reason")).contains("empty response");
    }

    @Test
    void anAnswerTheTierCannotShapeIntoTheSchemaIsRejectedAndEscalates() throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.99));
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("Sure, here you go."));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", small)
                        .register("big", big)
                        .withRetryBudget(2, 0);
        sendWithSchema(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        assertThat(dm.callCount).isZero();
        assertThat(small.callCount).isEqualTo(1);
        assertThat(big.callCount).isEqualTo(1);
        assertThat(hops(response)).hasSize(1);
        assertThat(hops(response).get(0)).containsEntry("signal", "structural");
        assertThat((String) hops(response).get(0).get("reason")).contains("output schema");
        // The initial routing record, then the escalation record for the move to big.
        assertThat(routingReports(ctx))
                .filteredOn(
                        report ->
                                ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION.equals(
                                        report.getDecisionSource()))
                .singleElement()
                .satisfies(report -> assertThat(report.getSelectedModel()).isEqualTo("big"));
        // Output-schema rejection reports zero-duration escalation without absorbing parser time.
        List<RouterReport> escLifecycle =
                ctx.routerReports.stream()
                        .filter(
                                r ->
                                        ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION.equals(
                                                r.getDecisionSource()))
                        .collect(Collectors.toList());
        assertThat(escLifecycle)
                .extracting(r -> r.status)
                .containsExactly(TraceRecord.Statuses.STARTED, TraceRecord.Statuses.SUCCESS);
        assertThat(escLifecycle.get(0).timestamp)
                .isNotNull()
                .isEqualTo(escLifecycle.get(1).timestamp);
    }

    @Test
    void theLastTierShapesTheAnswerInsideItsAttemptWithTheRetries() throws Exception {
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("prose"));
        FakeChatModel big =
                new FakeChatModel(
                        ChatFixtures.response("still prose"),
                        ChatFixtures.response("{\"answer\":\"42\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big)
                        .withRetryBudget(1, 0);
        sendWithSchema(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        // No tier is left above big, so its parse failure is retried as for a direct request.
        assertThat(small.callCount).isEqualTo(1);
        assertThat(big.callCount).isEqualTo(2);
        assertThat(hops(response)).hasSize(1);
    }

    @Test
    void aLastTierAnswerThatCannotBeShapedFailsTheRequest() throws Exception {
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("prose"));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("more prose"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big)
                        .withRetryBudget(0, 0);
        sendWithSchema(ctx, "hello");

        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(small.callCount).isEqualTo(1);
        assertThat(big.callCount).isEqualTo(1);
    }

    @Test
    void theVerifierJudgesTheNativeConversion() throws Exception {
        FakeChatModel small =
                new FakeChatModel(ChatFixtures.response("the answer is 41"))
                        .withNativeStructuredOutput();
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.99));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", small)
                        .register("big", new FakeChatModel());
        sendWithSchema(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        assertThat(hops(response)).isEmpty();
        assertThat(String.valueOf(dm.requests.get(0).getInput()))
                .contains("ANSWER:\n{\"answer\":\"42\"}");
        assertThat(ctx.durableCallIds)
                .containsSubsequence(
                        "chat:router:small", "chat:router:small:final", "escalate:router:small");
        assertThat(small.structuredRequests).hasSize(1);
        assertThat(small.structuredRequests.get(0).get(0).getText()).contains("the answer is 41");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void validatesPostHookAnswerBeforeCallingVerifier(boolean valid) throws Exception {
        FakeDecisionModel verifier = new FakeDecisionModel(verdict(0.99));
        FakeChatModel small =
                spy(new FakeChatModel(ChatFixtures.response("draft")).withNativeStructuredOutput());
        when(small.getPrompt()).thenReturn(new Prompt.LocalPrompt("Answer in {language}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", verifier)
                        .register("small", small)
                        .register(
                                "big", new FakeChatModel(ChatFixtures.response("{\"answer\":3}")));
        List<String> steps = new ArrayList<>();
        ctx.hooks.put(
                "small",
                new ChatHookChain(
                        namedHooks(
                                c -> {
                                    steps.add("pre");
                                    assertThat(c.getRequest().getArguments().getMessages())
                                            .extracting(ChatMessage::getText)
                                            .containsExactly("Answer in French", "original");
                                    return c.replaceArguments(
                                            c.getRequest().getArguments().toBuilder()
                                                    .setMessages(
                                                            List.of(ChatMessage.user("edited")))
                                                    .build());
                                }),
                        namedHooks(
                                c -> {
                                    steps.add("post");
                                    assertThat(c.getResult().getText())
                                            .isEqualTo("{\"answer\":\"42\"}");
                                    return c.setResultMessage(
                                            ChatMessage.assistant(
                                                    valid ? "{\"answer\":2}" : "invalid"));
                                })));
        ChatRequestEvent request =
                new ChatRequestEvent("router", List.of(ChatMessage.user("original")))
                        .withPromptArgs(Map.of("language", "French"))
                        .withOutputSchema(Map.class);
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(steps).containsExactly("pre", "post");
        assertThat(ctx.chatResponse().getStructuredOutput())
                .isEqualTo(Map.of("answer", valid ? 2 : 3));
        if (valid) {
            assertThat(verifier.requests).hasSize(1);
            assertThat(String.valueOf(verifier.requests.get(0).getInput()))
                    .contains(
                            "SYSTEM: Answer in French", "USER: original", "ANSWER:\n{\"answer\":2}")
                    .doesNotContain("edited");
        } else {
            assertThat(verifier.requests).isEmpty();
            assertThat(hops(ctx.chatResponse()).get(0)).containsEntry("signal", "structural");
        }
    }

    @Test
    void aNativeFinalizingCallThatDoesNotParseEscalatesAndCountsBothCalls() throws Exception {
        FakeChatModel small =
                new FakeChatModel(
                                ChatFixtures.response(
                                        "the answer is 42",
                                        Map.of("promptTokens", 20L, "completionTokens", 10L)))
                        .withNativeStructuredOutput()
                        .withNativeAnswers(
                                ChatFixtures.response(
                                        "not json",
                                        Map.of("promptTokens", 5L, "completionTokens", 2L)));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big);
        sendWithSchema(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        // The loop call and the finalizing call were both discarded with the answer.
        assertThat(hops(response)).hasSize(1);
        assertThat(hops(response).get(0))
                .containsEntry("signal", "structural")
                .containsEntry("discarded_tokens", 37L);
        assertThat((String) hops(response).get(0).get("reason"))
                .contains("output schema")
                .doesNotContain("\n");
        assertThat(routing(response)).containsEntry("escalated_tokens", 37L);
        assertThat(routingReports(ctx))
                .filteredOn(
                        r ->
                                ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION.equals(
                                        r.getDecisionSource()))
                .singleElement()
                .satisfies(r -> assertThat(r.getDiscardedTokens()).isEqualTo(37L));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void incompleteNativeConversionEscalatesAndPreservesReportedUsage(boolean nullResponse)
            throws Exception {
        FakeChatModel small =
                new FakeChatModel(
                        ChatFixtures.response(
                                "draft", Map.of("promptTokens", 20L, "completionTokens", 10L))) {
                    @Override
                    public ChatResult chat(ChatRequest request) {
                        List<ChatMessage> messages = request.getMessages();
                        Object schema = request.getOutputSchema();

                        if (schema == null) {
                            return super.chat(request);
                        }
                        structuredRequests.add(List.copyOf(messages));
                        return nullResponse
                                ? null
                                : ChatFixtures.response(
                                        "{\"answer\":",
                                        Map.of(
                                                "finish_reason",
                                                "length",
                                                "promptTokens",
                                                5L,
                                                "completionTokens",
                                                2L));
                    }
                }.withNativeStructuredOutput();
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register(
                                "big",
                                new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}")));
        sendWithSchema(ctx, "hello");
        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        assertThat(small.callCount).isEqualTo(1);
        assertThat(small.structuredRequests).hasSize(1);
        assertThat(hops(response)).hasSize(1);
        assertThat(hops(response).get(0))
                .containsEntry("signal", "structural")
                .containsEntry("discarded_tokens", nullResponse ? 30L : 37L);
        assertThat((String) hops(response).get(0).get("reason"))
                .contains(nullResponse ? "null response" : "truncated");
    }

    @Test
    void aNativeFinalizingCallThatFailsEscalatesWithTheLoopAnswersTokens() throws Exception {
        FakeChatModel small =
                new FakeChatModel(
                                ChatFixtures.response(
                                        "the answer is 42",
                                        Map.of("promptTokens", 20L, "completionTokens", 10L)))
                        .withNativeStructuredOutput()
                        .withNativeAnswers(new RuntimeException("provider down"));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big)
                        .withRetryBudget(2, 0);
        sendWithSchema(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        // The failed conversion is a rejection of small's answer, not a retried attempt.
        assertThat(small.callCount).isEqualTo(1);
        assertThat(small.structuredRequests).hasSize(1);
        assertThat(hops(response)).hasSize(1);
        assertThat(hops(response).get(0))
                .containsEntry("signal", "structural")
                .containsEntry("discarded_tokens", 30L);
        assertThat((String) hops(response).get(0).get("reason"))
                .contains("output schema")
                .contains("provider down");
    }

    @Test
    void aToolCallRoundOnAGatedTierIsNotShaped() throws Exception {
        // The schema applies to the final answer only; a tool round is dispatched unshaped.
        FakeChatModel small =
                new ToolingChatModel(ChatFixtures.response("", LOOKUP_CALL))
                        .withNativeStructuredOutput();
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", new FakeChatModel(ChatFixtures.response("unused")));
        sendWithSchema(ctx, "find it");

        assertThat(lastToolRequest(ctx)).isNotNull();
        assertThat(ctx.hasChatResponse()).isFalse();
        assertThat(small.structuredRequests).isEmpty();
    }

    @Test
    void aTierOutOfHopsShapesTheAnswerInsideItsAttempt() throws Exception {
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("prose"));
        FakeChatModel medium = new FakeChatModel(ChatFixtures.response("more prose"));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}"));
        ModelRouter router =
                new ModelRouter(
                        of("small", "medium", "big")
                                .escalation(
                                        Escalation.tiers("small", "medium", "big")
                                                .when(QualitySignals.decision("dm", 0.7))
                                                .maxEscalations(1))
                                .fallback(false)
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("medium", medium)
                        .register("big", big)
                        .withRetryBudget(0, 0);
        sendWithSchema(ctx, "hello");

        // small's prose is rejected by the schema step and the one hop goes to medium; medium is
        // out of hops, so its answer is shaped inside the attempt and the parse failure fails the
        // request instead of moving on to big.
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(small.callCount).isEqualTo(1);
        assertThat(medium.callCount).isEqualTo(1);
        assertThat(big.callCount).isZero();
    }

    @Test
    void anUnsupportedSchemaTypeFailsTheRequestInsteadOfEscalating() throws Exception {
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("prose"));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("unused"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("hello")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema("not a schema"),
                ctx);

        // The schema cannot be rendered for any candidate. Journal the failure exactly once.
        assertThat(ctx.durableCallIds)
                .filteredOn(id -> id.startsWith("chat:"))
                .containsExactly("chat:router:small");
        assertThat(ctx.chatResponse().getError()).contains("Unsupported output schema");
        assertThat(small.callCount).isZero();
        assertThat(big.callCount).isZero();
        assertThat(routingReports(ctx))
                .noneMatch(
                        report ->
                                ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION.equals(
                                        report.getDecisionSource()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "pre", "post"})
    void infeasibleNativeSchemaFallsBackWithoutRetry(String hook) throws Exception {
        FakeChatModel small =
                spy(
                        new FakeChatModel(ChatFixtures.response("unused"))
                                .withGateFailure(
                                        new IllegalArgumentException("NATIVE infeasible")));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                tiered(
                                        Escalation.tiers("small", "big")
                                                .when(QualitySignals.decision("dm", 0.7)),
                                        true))
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big)
                        .withRetryBudget(2, 0);
        if (!hook.equals("none")) {
            boolean pre = hook.equals("pre");
            ctx.hooks.put(
                    "small",
                    new ChatHookChain(
                            pre ? namedHooks(c -> c) : List.of(),
                            pre ? List.of() : namedHooks(c -> c)));
        }
        sendWithSchema(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        // The feasibility check ran before any loop call, as it does for a direct request, and
        // fallback took over; no quality rejection was recorded.
        verify(small).willApplyNativeStructuredOutput(Map.class);
        assertThat(response.getRetryCount()).isZero();
        assertThat(small.callCount).isZero();
        assertThat(routing(response))
                .containsEntry("final_model", "big")
                .containsEntry("escalation_attempted", false);
        assertThat(routingReports(ctx))
                .filteredOn(
                        report ->
                                ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK.equals(
                                        report.getDecisionSource()))
                .hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{\"answer\":42}"})
    void invalidRowOutputEscalatesToTheNextTier(String invalidAnswer) throws Exception {
        assertRowEscalation(Types.STRING, invalidAnswer, "{\"answer\":\"42\"}", "42");
    }

    @Test
    void invalidCalendarDateEscalatesToTheNextTier() throws Exception {
        assertRowEscalation(
                BasicTypeInfo.DATE_TYPE_INFO,
                "{\"answer\":\"2025-02-29\"}",
                "{\"answer\":\"2024-02-29\"}",
                java.util.Date.from(Instant.parse("2024-02-29T00:00:00Z")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"9223372036854775807", "1e100", "-1.5", "\"123\"", "\"invalid\""})
    void invalidInstantEscalatesToTheNextTier(String value) throws Exception {
        assertRowEscalation(
                BasicTypeInfo.INSTANT_TYPE_INFO,
                "{\"answer\":" + value + "}",
                "{\"answer\":\"1970-01-01T00:00:00Z\"}",
                Instant.EPOCH);
    }

    private static void assertRowEscalation(
            TypeInformation<?> fieldType, String invalidAnswer, String validAnswer, Object expected)
            throws Exception {
        OutputSchema schema =
                new OutputSchema(
                        new RowTypeInfo(
                                new TypeInformation<?>[] {fieldType}, new String[] {"answer"}));
        FakeChatModel small = new FakeChatModel(ChatFixtures.response(invalidAnswer));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response(validAnswer));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("hello")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(schema),
                ctx);

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(((Row) response.getStructuredOutput()).getField("answer")).isEqualTo(expected);
        assertThat(hops(response)).hasSize(1);
        assertThat((String) hops(response).get(0).get("reason")).contains("output schema");
        assertThat(big.callCount).isEqualTo(1);
    }

    @Test
    void anAnswerMissingARowSchemaFieldIsRejectedAndEscalates() throws Exception {
        OutputSchema schema =
                new OutputSchema(
                        new RowTypeInfo(
                                new TypeInformation<?>[] {Types.STRING, Types.STRING},
                                new String[] {"answer", "reason"}));
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("{\"answer\":\"41\"}"));
        FakeChatModel big =
                new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\",\"reason\":\"math\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big);
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("hello")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(schema),
                ctx);

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(((Row) response.getStructuredOutput()).getField("answer")).isEqualTo("42");
        assertThat(hops(response)).hasSize(1);
        assertThat((String) hops(response).get(0).get("reason")).contains("output schema");
        assertThat(big.callCount).isEqualTo(1);
    }

    @Test
    void aSchemaClassJacksonCannotBuildFailsTheRequestInsteadOfEscalating() throws Exception {
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}"));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("unused"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big);
        // Valid JSON, but an interface has no deserializer: the schema is the problem, and the
        // problem would recur on every tier.
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("hello")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Runnable.class),
                ctx);

        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(small.callCount).isEqualTo(1);
        assertThat(big.callCount).isZero();
        assertThat(routingReports(ctx))
                .noneMatch(
                        report ->
                                ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION.equals(
                                        report.getDecisionSource()));
    }

    @Test
    void invalidSchemaAfterFallbackStopsBeforeAnotherCandidate() throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "big", "spare")
                                .defaultModel("big")
                                .escalation(Escalation.tiers("small", "big"))
                                .fallback(true)
                                .build(),
                        null);
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .withRetryBudget(1, 0)
                        .register(
                                "big",
                                new FakeChatModel(
                                        new RuntimeException("down"), new RuntimeException("down")))
                        .register("small", small)
                        .register(
                                "spare",
                                new ToolingChatModel(ChatFixtures.response("", LOOKUP_CALL)));

        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of(ChatMessage.user("hello")))
                        .withPromptArgs(Map.of())
                        .withOutputSchema(Runnable.class),
                ctx);

        assertThat(small.callCount).isOne();
        assertThat(ctx.resolvedChatModels).containsExactly("big", "small");
        assertThat(ctx.toolRequestEvent()).isNull();
        assertThat(ctx.chatResponse().isFailed()).isTrue();
        assertThat(ctx.chatResponse().getError()).contains("InvalidDefinitionException");
        assertThat(ctx.chatResponse().getRetryCount()).isOne();
    }

    /** A schema whose setter raises a cancellation while the answer is parsed. */
    public static final class CancellingTarget {
        public String getValue() {
            return "";
        }

        public void setValue(String value) {
            throw new CancellationException("cancelled while parsing");
        }
    }

    @Test
    void aCancellationRaisedWhileParsingPropagatesInsteadOfEscalating() throws Exception {
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("{\"value\":\"x\"}"));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("unused"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", new FakeDecisionModel(verdict(0.99)))
                        .register("small", small)
                        .register("big", big);

        assertThatThrownBy(
                        () ->
                                ChatModelAction.processChatRequestOrToolResponse(
                                        new ChatRequestEvent(
                                                        "router",
                                                        List.of(ChatMessage.user("hello")))
                                                .withPromptArgs(Map.of())
                                                .withOutputSchema(CancellingTarget.class),
                                        ctx))
                .satisfies(thrown -> assertThat(CancellationUtils.isCancellation(thrown)).isTrue());
        assertThat(big.callCount).isZero();
        assertThat(ctx.hasChatResponse()).isFalse();
        assertThat(routingReports(ctx))
                .noneMatch(
                        report ->
                                ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION.equals(
                                        report.getDecisionSource()));
    }

    @Test
    void aCallToAnUnknownToolEscalatesBeforeAnyToolIsDispatched() throws Exception {
        // small has no tools, so its call to "lookup" is structurally invalid.
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                tiered(
                                        Escalation.tiers("small", "big")
                                                .when(
                                                        QualitySignals.custom(
                                                                WeakAnswerSignal.class)),
                                        false))
                        .register(
                                "small", new FakeChatModel(ChatFixtures.response("", LOOKUP_CALL)))
                        .register("big", new FakeChatModel(ChatFixtures.response("final")));
        send(ctx, "find it");

        assertThat(ctx.toolRequestEvent()).isNull();
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final");
        assertThat(
                        (String)
                                ((List<Map<String, Object>>)
                                                routing(ctx.chatResponse()).get("escalations"))
                                        .get(0)
                                        .get("reason"))
                .contains("'lookup'")
                .contains("does not have");
    }

    @Test
    void invalidToolArgumentsEscalateBeforeDispatch() throws Exception {
        List<Map<String, Object>> badCall =
                List.of(
                        Map.of(
                                "id",
                                "call-1",
                                "type",
                                "function",
                                "function",
                                Map.of("name", "lookup", "arguments", Map.of("query", "x"))));
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                tiered(
                                        Escalation.tiers("small", "big")
                                                .when(
                                                        QualitySignals.custom(
                                                                WeakAnswerSignal.class)),
                                        false))
                        .register("small", new ToolingChatModel(ChatFixtures.response("", badCall)))
                        .register("big", new FakeChatModel(ChatFixtures.response("final")));
        send(ctx, "find it");

        assertThat(ctx.toolRequestEvent()).isNull();
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final");
        assertThat(
                        (String)
                                ((List<Map<String, Object>>)
                                                routing(ctx.chatResponse()).get("escalations"))
                                        .get(0)
                                        .get("reason"))
                .contains("fail its schema");
    }

    @Test
    void aToolRoundThatFailsASignalEscalatesAndTheRequestSticksToTheStrongerTier()
            throws Exception {
        // Round 1: small makes a valid tool call (structural passes, custom signal accepts), the
        // tool runs. Round 2: small answers "weak", the custom signal escalates, and big answers
        // the conversation so far, tool result included.
        ToolingChatModel small =
                new ToolingChatModel(
                        ChatFixtures.response("", LOOKUP_CALL), ChatFixtures.response("weak"));
        FakeChatModel big = new FakeChatModel(ChatFixtures.response("strong"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                tiered(
                                        Escalation.tiers("small", "big")
                                                .when(
                                                        QualitySignals.custom(
                                                                WeakAnswerSignal.class)),
                                        false))
                        .register("small", small)
                        .register("big", big);
        send(ctx, "find it");
        ToolRequestEvent toolRequest = ctx.toolRequestEvent();
        assertThat(toolRequest).isNotNull();
        assertThat(toolRequest.getModel()).isEqualTo("small");
        assertThat(ctx.hasChatResponse()).isFalse();

        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(toolRequest, Map.of("call-1", ToolResponse.text("42"))),
                ctx);

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getResponse().getText()).isEqualTo("strong");
        Map<String, Object> routing = routing(response);
        assertThat(routing)
                .containsEntry("router", "router")
                .containsEntry("final_model", "big")
                .containsEntry("escalation_attempted", true)
                .containsEntry(
                        RoutingMetadata.DECISION_SOURCE_KEY,
                        ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION);
        List<Map<String, Object>> hops = (List<Map<String, Object>>) routing.get("escalations");
        assertThat(hops).hasSize(1);
        assertThat(hops.get(0))
                .containsEntry("from", "small")
                .containsEntry("to", "big")
                .containsEntry("signal", "custom:" + WeakAnswerSignal.class.getName());
        // The tool round's own attempt keeps the plain "chat" id; the escalated attempt and the
        // custom verdict get their own ids.
        assertThat(ctx.durableCallIds)
                .containsExactly(
                        "route:router",
                        "chat:router:small",
                        "escalate:router:small:0",
                        "chat",
                        "escalate:router:small:0",
                        "chat:router:big");
        assertThat(routingReports(ctx)).hasSize(2);
        assertThat(routingReports(ctx).get(1).getDecisionSource())
                .isEqualTo(ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION);
    }

    @Test
    @SuppressWarnings("unchecked")
    void anEscalatedRequestCarriesItsHopThroughALaterToolRoundAndCleansUp() throws Exception {
        // Round 1: small is rejected and big answers with a tool call. Round 2: the tool result
        // goes back to big, which calls the tool again. Round 3: big answers. The hop taken in
        // round 1 has to travel through two parked blocks and come out once on the final response,
        // and the parked block has to be gone afterwards.
        FakeChatModel small = new FakeChatModel(ChatFixtures.response("weak"));
        ToolingChatModel big =
                new ToolingChatModel(
                        ChatFixtures.response("", LOOKUP_CALL),
                        ChatFixtures.response("", LOOKUP_CALL),
                        ChatFixtures.response("strong"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                tiered(
                                        Escalation.tiers("small", "big")
                                                .when(
                                                        QualitySignals.custom(
                                                                WeakAnswerSignal.class)),
                                        false))
                        .register("small", small)
                        .register("big", big);
        send(ctx, "find it twice");
        ToolRequestEvent first = ctx.toolRequestEvent();
        assertThat(first).isNotNull();
        assertThat(first.getModel()).isEqualTo("big");
        Map<UUID, Object> parked =
                (Map<UUID, Object>)
                        ctx.getSensoryMemory().get("_ROUTING_METADATA_CONTEXT").getValue();
        assertThat(parked).hasSize(1);

        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(first, Map.of("call-1", ToolResponse.text("42"))), ctx);
        ToolRequestEvent second = lastToolRequest(ctx);
        assertThat(second).isNotNull();
        assertThat(second.getId()).isNotEqualTo(first.getId());
        assertThat(second.getModel()).isEqualTo("big");
        assertThat(ctx.hasChatResponse()).isFalse();
        // The block is still parked, with the round-1 hop, while the loop runs.
        parked =
                (Map<UUID, Object>)
                        ctx.getSensoryMemory().get("_ROUTING_METADATA_CONTEXT").getValue();
        assertThat(parked).hasSize(1);
        Map<String, Object> inFlight = (Map<String, Object>) parked.values().iterator().next();
        assertThat((List<?>) inFlight.get("escalations")).hasSize(1);

        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(second, Map.of("call-1", ToolResponse.text("43"))), ctx);

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getResponse().getText()).isEqualTo("strong");
        Map<String, Object> routing = routing(response);
        assertThat(routing)
                .containsEntry("selected_model", "small")
                .containsEntry("final_model", "big")
                .containsEntry("escalation_attempted", true)
                .containsEntry(
                        RoutingMetadata.DECISION_SOURCE_KEY,
                        ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION);
        List<Map<String, Object>> hops = (List<Map<String, Object>>) routing.get("escalations");
        assertThat(hops).hasSize(1);
        assertThat(hops.get(0)).containsEntry("from", "small").containsEntry("to", "big");
        // Both tool rounds stayed on big with the plain tool-round id; no second verdict was asked
        // of big, the last tier.
        assertThat(ctx.durableCallIds)
                .containsExactly(
                        "route:router",
                        "chat:router:small",
                        "escalate:router:small:0",
                        "chat:router:big",
                        "chat",
                        "chat");
        // The final response consumed the parked block.
        parked =
                (Map<UUID, Object>)
                        ctx.getSensoryMemory().get("_ROUTING_METADATA_CONTEXT").getValue();
        assertThat(parked).isEmpty();
    }

    @Test
    void theHopLimitAndTheLastTierStopEscalating() throws Exception {
        // Three tiers, one hop allowed: medium's weak answer is final.
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.1), verdict(0.1));
        ModelRouter router =
                new ModelRouter(
                        of("small", "medium", "big")
                                .escalation(
                                        Escalation.tiers("small", "medium", "big")
                                                .when(QualitySignals.decision("dm", 0.7))
                                                .maxEscalations(1))
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel(ChatFixtures.response("s")))
                        .register("medium", new FakeChatModel(ChatFixtures.response("m")))
                        .register("big", new FakeChatModel(ChatFixtures.response("b")));
        send(ctx, "hello");

        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("m");
        assertThat(dm.callCount).isEqualTo(1);
        assertThat(ctx.resolvedChatModels).doesNotContain("big");

        // Without the cap, medium escalates too, and big (the last tier) is not judged.
        FakeDecisionModel dm2 = new FakeDecisionModel(verdict(0.1), verdict(0.1), verdict(0.1));
        ModelRouter uncapped =
                new ModelRouter(
                        of("small", "medium", "big")
                                .escalation(
                                        Escalation.tiers("small", "medium", "big")
                                                .when(QualitySignals.decision("dm", 0.7)))
                                .build(),
                        null);
        FakeRunnerContext ctx2 =
                new FakeRunnerContext(uncapped)
                        .registerDecision("dm", dm2)
                        .register("small", new FakeChatModel(ChatFixtures.response("s")))
                        .register("medium", new FakeChatModel(ChatFixtures.response("m")))
                        .register("big", new FakeChatModel(ChatFixtures.response("b")));
        send(ctx2, "hello");
        assertThat(ctx2.chatResponse().getResponse().getText()).isEqualTo("b");
        assertThat(dm2.callCount).isEqualTo(2);
        assertThat((List<Map<String, Object>>) routing(ctx2.chatResponse()).get("escalations"))
                .hasSize(2);
    }

    @Test
    void fallbackKeepsTheAnswerWhenTheOnlyHigherTierAlreadyFailed() throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.1));
        ModelRouter router =
                new ModelRouter(
                        of("small", "big")
                                .defaultModel("big")
                                .escalation(
                                        Escalation.tiers("small", "big")
                                                .when(QualitySignals.decision("dm", 0.7)))
                                .fallback(true)
                                .build(),
                        null);
        FakeChatModel big =
                new FakeChatModel(new RuntimeException("down"), new RuntimeException("still down"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .withRetryBudget(1, 0)
                        .registerDecision("dm", dm)
                        .register("big", big)
                        .register("small", new FakeChatModel(ChatFixtures.response("answer")));
        send(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(ctx.resolvedChatModels).containsExactly("big", "small");
        assertThat(response.getResponse().getText()).isEqualTo("answer");
        assertThat(big.callCount).isEqualTo(2);
        assertThat(response.getRetryCount()).isEqualTo(1);
        assertThat(dm.callCount).isZero();
        assertThat(hops(response)).isEmpty();
        assertThat(routing(response)).containsEntry("decision_source", "fallback");
    }

    private static FakeRunnerContext failedMiddleTier(FakeChatModel small) throws Exception {
        ModelRouter router =
                new ModelRouter(
                        of("small", "medium", "big")
                                .defaultModel("medium")
                                .escalation(
                                        Escalation.tiers("small", "medium", "big")
                                                .when(QualitySignals.custom(WeakAnswerSignal.class))
                                                .maxEscalations(1))
                                .fallback(true)
                                .build(),
                        null);
        return new FakeRunnerContext(router)
                .withRetryBudget(0, 0)
                .register("medium", new FakeChatModel(new RuntimeException("down")))
                .register("small", small)
                .register("big", new FakeChatModel(ChatFixtures.response("{\"answer\":\"42\"}")));
    }

    @Test
    void escalationSkipsTheFailedMiddleTier() throws Exception {
        FakeRunnerContext ctx = failedMiddleTier(new FakeChatModel(ChatFixtures.response("weak")));
        send(ctx, "hello");
        assertThat(ctx.resolvedChatModels).containsExactly("medium", "small", "big");
        assertThat(hops(ctx.chatResponse()))
                .singleElement()
                .satisfies(
                        hop ->
                                assertThat(hop)
                                        .containsEntry("from", "small")
                                        .containsEntry("to", "big"));
        assertThat(routingReports(ctx))
                .extracting(RouterReport::getSelectedModel)
                .containsExactly("medium", "small", "big");
    }

    @Test
    void schemaRejectionSkipsTheFailedMiddleTier() throws Exception {
        FakeRunnerContext ctx =
                failedMiddleTier(new FakeChatModel(ChatFixtures.response("not json")));
        sendWithSchema(ctx, "hello");
        assertThat(ctx.resolvedChatModels).containsExactly("medium", "small", "big");
        assertThat(ctx.chatResponse().getStructuredOutput()).isEqualTo(Map.of("answer", "42"));
        assertThat(hops(ctx.chatResponse()).get(0)).containsEntry("to", "big");
    }

    @Test
    void toolContinuationSkipsTheFailedMiddleTier() throws Exception {
        FakeRunnerContext ctx =
                failedMiddleTier(
                        new ToolingChatModel(
                                ChatFixtures.response("", LOOKUP_CALL),
                                ChatFixtures.response("weak")));
        send(ctx, "hello");
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(
                        ctx.toolRequestEvent(), Map.of("call-1", ToolResponse.text("42"))),
                ctx);
        assertThat(ctx.resolvedChatModels).containsExactly("medium", "small", "small", "big");
        assertThat(hops(ctx.chatResponse()).get(0)).containsEntry("to", "big");
    }

    @Test
    void whenTheLastTierFailsFallbackSkipsTheRejectedTierAndTheRequestFails() throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.2));
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                tiered(
                                        Escalation.tiers("small", "big")
                                                .when(QualitySignals.decision("dm", 0.7)),
                                        true))
                        .withRetryBudget(0, 0)
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel(ChatFixtures.response("draft")))
                        .register("big", new FakeChatModel(new RuntimeException("big is down")));
        send(ctx, "write sql");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isTrue();
        assertThat(response.getError()).contains("big is down");
        // small answered and was rejected, so fallback did not call it again.
        assertThat(ctx.resolvedChatModels).containsExactly("small", "big");
    }

    @Test
    void verifierRetriesCountAgainstTheRequest() throws Exception {
        FakeDecisionModel dm =
                new FakeDecisionModel(new RuntimeException("transient"), verdict(0.95));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .withRetryBudget(1, 0)
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel(ChatFixtures.response("fine")));
        send(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getResponse().getText()).isEqualTo("fine");
        assertThat(response.getRetryCount()).isEqualTo(1);
        assertThat(dm.callCount).isEqualTo(2);
    }

    @Test
    void aVerifierOutOfRetriesFailsTheRequestAsAFailedResponse() throws Exception {
        FakeDecisionModel dm =
                new FakeDecisionModel(
                        new RuntimeException("verifier down"),
                        new RuntimeException("verifier down"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .withRetryBudget(1, 0)
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel(ChatFixtures.response("draft")))
                        .register("big", new FakeChatModel(ChatFixtures.response("unused")));
        send(ctx, "write sql");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isTrue();
        assertThat(response.getError())
                .contains("Escalation signal decision model 'dm' failed")
                .contains("verifier down");
        assertThat(dm.callCount).isEqualTo(2);
        assertThat(ctx.resolvedChatModels).containsExactly("small");
    }

    @Test
    void aThrowingCustomSignalFailsTheRequestAndClearsTheParkedMetadata() throws Exception {
        // The first round (a tool call) passes; the signal throws on the follow-up round, after
        // the routing block was parked for the tool loop.
        ToolingChatModel small =
                new ToolingChatModel(
                        ChatFixtures.response("", LOOKUP_CALL), ChatFixtures.response("boom"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                                tiered(
                                        Escalation.tiers("small", "big")
                                                .when(QualitySignals.custom(ThrowOnText.class)),
                                        false))
                        .register("small", small)
                        .register("big", new FakeChatModel(ChatFixtures.response("unused")));
        send(ctx, "find it");
        ToolRequestEvent toolRequest = ctx.toolRequestEvent();
        assertThat(toolRequest).isNotNull();
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(toolRequest, Map.of("call-1", ToolResponse.text("42"))),
                ctx);

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isTrue();
        assertThat(response.getError())
                .contains("Escalation signal " + ThrowOnText.class.getName() + " failed")
                .contains("signal exploded");
        assertThat(ctx.resolvedChatModels).doesNotContain("big");
        // The block parked for the tool loop was consumed with the failure.
        Map<?, ?> parked =
                (Map<?, ?>) ctx.getSensoryMemory().get("_ROUTING_METADATA_CONTEXT").getValue();
        assertThat(parked).isEmpty();
    }

    /** Throws only when the answer has text, so a tool-call round passes. */
    public static final class ThrowOnText implements QualitySignal {
        @Override
        public QualityVerdict evaluate(QualityContext context) {
            if (!context.getResponse().getText().isEmpty()) {
                throw new IllegalStateException("signal exploded");
            }
            return QualityVerdict.accept();
        }
    }

    @Test
    void fallbackAfterAFailedEscalationTargetReportsFallbackAsTheSource() throws Exception {
        // small is rejected, medium (the target) is down, big answers through fallback.
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.1));
        ModelRouter router =
                new ModelRouter(
                        of("small", "medium", "big")
                                .escalation(
                                        Escalation.tiers("small", "medium", "big")
                                                .when(QualitySignals.decision("dm", 0.7)))
                                .fallback(true)
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(router)
                        .withRetryBudget(0, 0)
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel(ChatFixtures.response("s")))
                        .register("medium", new FakeChatModel(new RuntimeException("medium down")))
                        .register("big", new FakeChatModel(ChatFixtures.response("b")));
        send(ctx, "hello");

        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getResponse().getText()).isEqualTo("b");
        Map<String, Object> routing = routing(response);
        assertThat(routing)
                .containsEntry("final_model", "big")
                .containsEntry(
                        RoutingMetadata.DECISION_SOURCE_KEY,
                        ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK)
                .containsEntry("fallback_attempted", true)
                .containsEntry("escalation_attempted", true)
                .containsEntry("fallback_models_tried", List.of("big"));
        assertThat((List<Map<String, Object>>) routing.get("escalations")).hasSize(1);
        assertThat(ctx.resolvedChatModels).containsExactly("small", "medium", "big");
        List<RouterReport> reports = routingReports(ctx);
        assertThat(reports)
                .extracting(RouterReport::getDecisionSource)
                .containsExactly(
                        ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT,
                        ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION,
                        ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK);
    }

    @Test
    void aStoredVerdictIsReplayedWithoutCallingTheVerifier() throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.99));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", new FakeChatModel(ChatFixtures.response("draft")))
                        .register("big", new FakeChatModel(ChatFixtures.response("final")))
                        .seedDurable("escalate:router:small", verdict(0.2));
        send(ctx, "write sql");

        // The recorded low verdict wins: the provider is not called and the request escalates.
        assertThat(dm.callCount).isZero();
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final");

        FakeRunnerContext custom =
                new FakeRunnerContext(
                                tiered(
                                        Escalation.tiers("small", "big")
                                                .when(
                                                        QualitySignals.custom(
                                                                WeakAnswerSignal.class)),
                                        false))
                        .register("small", new FakeChatModel(ChatFixtures.response("fine")))
                        .register("big", new FakeChatModel(ChatFixtures.response("final")))
                        .seedDurable(
                                "escalate:router:small:0",
                                new EscalationEvaluator.SignalOutcome(
                                        QualityVerdict.escalate("stored verdict"), null));
        send(custom, "hello");
        assertThat(custom.chatResponse().getResponse().getText()).isEqualTo("final");
        assertThat(
                        (String)
                                ((List<Map<String, Object>>)
                                                routing(custom.chatResponse()).get("escalations"))
                                        .get(0)
                                        .get("reason"))
                .isEqualTo("stored verdict");
    }

    @Test
    void aRouterWithoutTiersIsUnchanged() throws Exception {
        ModelRouter plain =
                new ModelRouter(
                        of("small", "big")
                                .strategy(
                                        org.apache.flink.agenticstreams.api.chat.model.routing
                                                .Strategies.rules(Map.of("big", "\\bsql\\b")))
                                .defaultModel("small")
                                .build(),
                        null);
        FakeRunnerContext ctx =
                new FakeRunnerContext(plain)
                        .register("small", new FakeChatModel(ChatFixtures.response("")));
        send(ctx, "hello");
        // An empty answer is not escalated when no policy is declared.
        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        Map<String, Object> routing = routing(response);
        assertThat(routing).containsEntry("escalation_attempted", false);
        assertThat((List<?>) routing.get("escalations")).isEmpty();
        assertThat(ctx.durableCallIds).containsExactly("route:router", "chat:router:small");
    }

    @Test
    void escalationReportsDiscardedTokensInTraceMetadata() throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.1));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register(
                                "small",
                                new FakeChatModel(
                                        ChatFixtures.response(
                                                "draft", Map.of("completionTokens", 7L))))
                        .register("big", new FakeChatModel(ChatFixtures.response("final")));
        send(ctx, "write sql");
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final");
        assertThat(routing(ctx.chatResponse())).containsEntry("escalated_tokens", 7L);
        assertThat(routingReports(ctx))
                .filteredOn(
                        r ->
                                ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION.equals(
                                        r.getDecisionSource()))
                .singleElement()
                .satisfies(r -> assertThat(r.getDiscardedTokens()).isEqualTo(7L));
    }

    @Test
    void aDurableStorageFailureInACustomSignalEscapesTheChatAction() throws Exception {
        IOException storageError = new IOException("action-state backend unavailable");
        FakeRunnerContext ctx =
                new FakeRunnerContext(
                        tiered(
                                Escalation.tiers("small", "big")
                                        .when(QualitySignals.custom(WeakAnswerSignal.class)),
                                false)) {
                    @Override
                    public <T> T durableExecute(DurableCallable<T> callable) throws Exception {
                        if (callable.getId().startsWith("escalate:")) {
                            throw storageError;
                        }
                        return super.durableExecute(callable);
                    }
                };
        ctx.register("small", new FakeChatModel(ChatFixtures.response("fine")));
        // Not a failed response: the runtime must see the storage fault and recover the job.
        assertThatThrownBy(() -> send(ctx, "find it")).isSameAs(storageError);
        assertThat(ctx.hasChatResponse()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void schemaPrecedesExamplesAndTheGateSeesOnlyTheApplicationPrompt(
            boolean gated, boolean closing) throws Exception {
        List<List<ChatMessage>> requests = new ArrayList<>();
        class Setup extends TestingChatSetup {
            int renders;

            Setup() {
                super(
                        new ResourceDescriptor("test", Map.of("connection", "fake", "model", "m")),
                        null);
                connection =
                        new BaseChatModelConnection(
                                new ResourceDescriptor("provider", Map.of()), null) {
                            @Override
                            public ChatResult chat(
                                    List<ChatMessage> messages,
                                    List<Tool> selected,
                                    Map<String, Object> params) {
                                assertThat(selected).hasSize(closing ? 0 : 1);
                                requests.add(List.copyOf(messages));
                                messages.add(ChatMessage.user("provider only"));
                                return ChatFixtures.response("{\"answer\":\"42\"}");
                            }
                        };
                skillDiscoveryPrompt = "skills";
                tools.add(new LookupTool());
            }

            @Override
            public Object getPrompt() {
                return Prompt.fromMessages(
                        List.of(
                                ChatMessage.system("task " + ++renders),
                                ChatMessage.user("example {n}"),
                                ChatMessage.assistant("demo")));
            }
        }
        Setup setup = new Setup();
        FakeRunnerContext ctx = new FakeRunnerContext(null).register("model", setup);
        List<ChatMessage> history = List.of(ChatMessage.user("question"));
        ChatModelInvoker.ChatAttemptResult result =
                ChatModelInvoker.chatWithRetries(
                        UUID.randomUUID(),
                        "model",
                        "chat",
                        history,
                        Map.of("n", 1),
                        Map.class,
                        gated,
                        ctx,
                        0,
                        0L,
                        closing);

        assertThat(setup.renders).isOne();
        assertThat(requests).hasSize(1);
        assertThat(history).hasSize(1);
        List<ChatMessage> sent = requests.get(0);
        assertThat(sent.get(0).getText()).isEqualTo("task 1");
        assertThat(sent.get(1).getText()).contains("match the schema");
        if (closing) {
            assertThat(sent.subList(2, 5))
                    .extracting(ChatMessage::getText)
                    .containsExactly("example 1", "demo", "question");
            assertThat(sent.get(5).getText()).startsWith("Give your final answer now");
        } else {
            assertThat(sent.subList(2, 6))
                    .extracting(ChatMessage::getText)
                    .containsExactly("skills", "example 1", "demo", "question");
        }
        assertThat(sent).hasSize(6);
        if (gated) {
            assertThat(result.renderedMessages)
                    .extracting(ChatMessage::getText)
                    .containsExactly("task 1", "example 1", "demo", "question");
        }
    }

    @Test
    void theVerifierSeesTheRenderedPromptTheCandidateReceived() throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.99));
        List<List<ChatMessage>> received = new ArrayList<>();
        FakeChatModel small =
                new FakeChatModel() {
                    @Override
                    public Object getPrompt() {
                        return new Prompt.LocalPrompt("Translate this into French: {input}");
                    }

                    @Override
                    public ChatResult chat(ChatRequest request) {
                        List<ChatMessage> messages = request.getMessages();

                        received.add(messages);
                        return ChatFixtures.response("Bonjour");
                    }
                };
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", small)
                        .register("big", new FakeChatModel(ChatFixtures.response("unused")));
        // The task arrives as prompt arguments only; the candidate's bound prompt renders it.
        ChatModelAction.processChatRequestOrToolResponse(
                new ChatRequestEvent("router", List.of()).withPromptArgs(Map.of("input", "Hello")),
                ctx);
        assertThat(received.get(0).get(0).getText()).isEqualTo("Translate this into French: Hello");
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("Bonjour");
        assertThat(String.valueOf(dm.requests.get(0).getInput()))
                .contains("REQUEST:\nSYSTEM: Translate this into French: Hello")
                .contains("ANSWER:\nBonjour");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifierSeesThePromptRenderedByThePythonSetup(boolean closing) throws Exception {
        PythonChatModelSetup model = mock(PythonChatModelSetup.class);
        List<ChatMessage> messages = List.of(ChatMessage.user("question"));
        when(model.renderPrompt(messages, Map.of()))
                .thenReturn(List.of(ChatMessage.system("remote prompt"), messages.get(0)));
        when(model.chat(any(ChatRequest.class)))
                .thenAnswer(
                        invocation -> {
                            ChatRequest request = invocation.getArgument(0);
                            assertThat(request.getPromptArgs()).isNull();
                            assertThat(request.getMessages().get(0).getText())
                                    .isEqualTo("remote prompt");
                            return ChatFixtures.response("answer");
                        });

        assertThat(
                        verifierInput(
                                model,
                                new ChatRequestEvent("router", messages),
                                closing,
                                ChatHookChain.EMPTY))
                .contains("remote prompt", "question")
                .doesNotContain("Give your final answer now");
        verify(model).renderPrompt(messages, Map.of());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifierSeesTheOriginalPromptAndFinalAnswerWithHooks(boolean closing) throws Exception {
        Prompt boundPrompt = spy(new Prompt.LocalPrompt("Translate this into French: {input}"));
        Tool loadSkill = mock(Tool.class);
        when(loadSkill.getName()).thenReturn(Skills.LOAD_SKILL_TOOL);
        class Candidate extends FakeChatModel {
            Candidate() {
                prompt = boundPrompt;
                tools.add(loadSkill);
                toolNames.add(Skills.LOAD_SKILL_TOOL);
                skillDiscoveryPrompt = "Available skills";
            }

            @Override
            public ChatResult chat(ChatRequest request) {
                List<ChatMessage> messages = request.getMessages();
                List<Tool> tools = request.getTools();
                assertThat(tools).isEqualTo(closing ? List.of() : List.of(loadSkill));
                assertThat(messages).hasSize(2);
                assertThat(messages.get(0).getText()).isEqualTo("edited");
                assertThat(messages.get(1).getText())
                        .contains(closing ? "Give your final answer now" : "Available skills");
                return ChatFixtures.response("Bonjour");
            }
        }
        ChatRequestEvent request =
                new ChatRequestEvent("router", List.of()).withPromptArgs(Map.of("input", "Hello"));
        ChatHookChain hooks =
                new ChatHookChain(
                        namedHooks(
                                c -> {
                                    assertThat(c.getRequest().areToolsAllowed())
                                            .isEqualTo(!closing);
                                    assertThat(c.getRequest().getArguments().getMessages())
                                            .extracting(ChatMessage::getText)
                                            .containsExactly("Translate this into French: Hello");
                                    return c.replaceArguments(
                                            c.getRequest().getArguments().toBuilder()
                                                    .setToolNames(List.of(Skills.LOAD_SKILL_TOOL))
                                                    .setMessages(
                                                            List.of(ChatMessage.system("edited")))
                                                    .build());
                                }),
                        namedHooks(c -> c.setResultMessage(ChatMessage.assistant("Salut"))));
        assertThat(verifierInput(new Candidate(), request, closing, hooks))
                .contains("REQUEST:\nSYSTEM: Translate this into French: Hello")
                .contains("ANSWER:\nSalut")
                .doesNotContain("Available skills", "Give your final answer now");
        verify(boundPrompt).formatMessages(Map.of("input", "Hello"));
    }

    private static String verifierInput(
            BaseChatModelSetup candidate,
            ChatRequestEvent request,
            boolean closing,
            ChatHookChain hooks)
            throws Exception {
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.99));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", candidate);
        ctx.hooks.put("small", hooks);
        if (closing) {
            ReActLoopBudgetUtils.saveBudgetState(
                    ctx.getSensoryMemory(),
                    request.getId(),
                    Map.of("turns_left", 0L, "mode", "SOFT"));
        }
        ChatModelAction.processChatRequestOrToolResponse(request, ctx);
        assertThat(ctx.chatResponse().isSuccess()).isTrue();
        assertThat(dm.requests).hasSize(1);
        return String.valueOf(dm.requests.get(0).getInput());
    }

    @Test
    void aToolCallRepeatedWithReorderedArgumentsEscalatesInTheToolRound() throws Exception {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("q", "x");
        first.put("limit", 5);
        Map<String, Object> reordered = new LinkedHashMap<>();
        reordered.put("limit", 5);
        reordered.put("q", "x");
        FakeRunnerContext ctx =
                new FakeRunnerContext(tiered(Escalation.tiers("small", "big"), false))
                        .register(
                                "small",
                                new ToolingChatModel(
                                        new ChatResult(
                                                ChatMessage.assistant(
                                                        List.of(
                                                                new ToolCallBlock(
                                                                        "call-1", "lookup",
                                                                        first)))),
                                        new ChatResult(
                                                ChatMessage.assistant(
                                                        List.of(
                                                                new ToolCallBlock(
                                                                        "call-2", "lookup",
                                                                        reordered))))))
                        .register("big", new FakeChatModel(ChatFixtures.response("final")));
        send(ctx, "find it");
        ToolRequestEvent tool = ctx.toolRequestEvent();
        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(tool, Map.of("call-1", ToolResponse.text("42"))), ctx);
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hops =
                (List<Map<String, Object>>) routing(ctx.chatResponse()).get("escalations");
        assertThat(hops).hasSize(1);
        assertThat(hops.get(0)).containsEntry("signal", "structural");
        assertThat((String) hops.get(0).get("reason"))
                .contains("repeated with identical arguments");
    }

    @Test
    void aToolOnlyRoundSkipsTheVerifierAndTheAnswerAfterTheToolsIsJudged() throws Exception {
        // Round 1: small only calls its tool. The structural checks pass and the verifier is not
        // asked, so the tool is dispatched. Round 2: small's written answer is judged, rated 0.3
        // and rejected; big answers with the tool result in hand.
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.3));
        ToolingChatModel small =
                new ToolingChatModel(
                        ChatFixtures.response("", LOOKUP_CALL), ChatFixtures.response("draft"));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", small)
                        .register("big", new FakeChatModel(ChatFixtures.response("final")));
        send(ctx, "find it");
        ToolRequestEvent toolRequest = ctx.toolRequestEvent();
        assertThat(toolRequest).isNotNull();
        assertThat(toolRequest.getModel()).isEqualTo("small");
        assertThat(dm.callCount).isZero();
        assertThat(ctx.durableCallIds).containsExactly("route:router", "chat:router:small");

        ChatModelAction.processChatRequestOrToolResponse(
                ChatFixtures.toolResponse(toolRequest, Map.of("call-1", ToolResponse.text("42"))),
                ctx);

        assertThat(dm.callCount).isEqualTo(1);
        assertThat(dm.requests.get(0).getInput().toString())
                .contains("ANSWER:\ndraft")
                .doesNotContain("Tool call lookup");
        ChatResponseEvent response = ctx.chatResponse();
        assertThat(response.isFailed()).isFalse();
        assertThat(response.getResponse().getText()).isEqualTo("final");
        List<Map<String, Object>> hops =
                (List<Map<String, Object>>) routing(response).get("escalations");
        assertThat(hops).hasSize(1);
        assertThat(hops.get(0))
                .containsEntry("from", "small")
                .containsEntry("to", "big")
                .containsEntry("signal", "decision_model:dm")
                .containsEntry("score", 0.3);
        // No escalate record for the tool-only round; one for the judged answer.
        assertThat(ctx.durableCallIds)
                .containsExactly(
                        "route:router",
                        "chat:router:small",
                        "chat",
                        "escalate:router:small",
                        "chat:router:big");
    }

    @Test
    void aRoundWithTextBesideItsToolCallsIsJudgedBeforeTheToolsRun() throws Exception {
        // small writes text and calls its tool in the same round: that is an answer, so the
        // verifier judges it. Rejected, the round is discarded before the tool is dispatched.
        FakeDecisionModel dm = new FakeDecisionModel(verdict(0.3));
        ToolingChatModel small =
                new ToolingChatModel(ChatFixtures.response("Let me look that up.", LOOKUP_CALL));
        FakeRunnerContext ctx =
                new FakeRunnerContext(decisionTiers())
                        .registerDecision("dm", dm)
                        .register("small", small)
                        .register("big", new FakeChatModel(ChatFixtures.response("final")));
        send(ctx, "find it");

        assertThat(dm.callCount).isEqualTo(1);
        assertThat(dm.requests.get(0).getInput().toString())
                .contains("ANSWER:\nLet me look that up.")
                .contains("Tool call lookup(");
        assertThat(ctx.toolRequestEvent()).isNull();
        assertThat(ctx.chatResponse().getResponse().getText()).isEqualTo("final");
        assertThat(ctx.durableCallIds)
                .containsExactly(
                        "route:router",
                        "chat:router:small",
                        "escalate:router:small",
                        "chat:router:big");
    }
}
