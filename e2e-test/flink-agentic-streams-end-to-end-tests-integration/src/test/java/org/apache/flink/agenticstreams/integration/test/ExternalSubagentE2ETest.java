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

package org.apache.flink.agenticstreams.integration.test;

import org.apache.flink.agenticstreams.api.AgentsExecutionEnvironment;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.ToolCallBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.context.AsyncFuture;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.Outcome;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.subagent.BaseAsyncSubagentSetup;
import org.apache.flink.agenticstreams.api.subagent.BaseDeferredSubagentSetup;
import org.apache.flink.agenticstreams.api.subagent.SubagentFuture;
import org.apache.flink.agenticstreams.api.subagent.SubagentResult;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.agenticstreams.testutils.subagent.ExternalAgentClient;
import org.apache.flink.agenticstreams.testutils.subagent.ExternalAsyncSubagentSetup;
import org.apache.flink.agenticstreams.testutils.subagent.ExternalDeferredSubagentSetup;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.util.CloseableIterator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs both sub-agent execution modes in complete Flink jobs against an external agent service over
 * real HTTP: {@link BaseAsyncSubagentSetup} (pub/sub: durable POST, then probe and fetch) and
 * {@link BaseDeferredSubagentSetup} (deferred: the request is issued when the handle resolves).
 * Each mode runs a success prompt and a failure prompt — the prompt describes the expected
 * behavior, and the mock backend fails on demand when it contains "fail".
 *
 * <p>By default the test starts {@link ExternalAgentStubService} on a loopback port, so it runs
 * anywhere with no service installed. Point {@code -Dexternal.agent.url=...} at a running service
 * to exercise the same suite against the real demo deployment instead; the suite is then skipped if
 * that endpoint is unreachable.
 */
@Timeout(120)
public class ExternalSubagentE2ETest {

    private static final Logger LOG = LoggerFactory.getLogger(ExternalSubagentE2ETest.class);

    /** Set to run against a service of your own instead of the in-process stub. */
    @Nullable private static final String EXTERNAL_URL = System.getProperty("external.agent.url");

    private static final String RESOURCE_NAME = "ext-agent";

    /** Prompt describing the expected successful behavior; the mock backend echoes it. */
    private static final String SUCCESS_PROMPT = "echo the greeting; expect a success";

    /** Prompt describing the expected failing behavior; the mock backend fails on "fail". */
    private static final String FAILURE_PROMPT = "please fail this run";

    private static final long PROBE_INTERVAL_MILLIS = 250;

    /** How long a run of the stub service takes; the real demo service uses about five seconds. */
    private static final long STUB_TASK_DELAY_MILLIS = 1_500;

    @Nullable private static ExternalAgentStubService stub;

    private static String baseUrl;

    /** The backend reported by the service; the mock backend answers deterministically. */
    private static String llmBackend;

    @BeforeAll
    static void startService() throws Exception {
        if (EXTERNAL_URL == null) {
            stub = ExternalAgentStubService.start(STUB_TASK_DELAY_MILLIS);
            baseUrl = stub.baseUrl();
        } else {
            baseUrl = EXTERNAL_URL;
        }
        ExternalAgentClient client = new ExternalAgentClient(baseUrl);
        Assumptions.assumeTrue(
                client.reachable(), "external agent service not reachable at " + baseUrl);
        llmBackend = client.llmBackend();
        LOG.info(
                "external agent service at {} is up, llm_backend={}, probing every {} ms",
                baseUrl,
                llmBackend,
                PROBE_INTERVAL_MILLIS);
    }

    @AfterAll
    static void stopService() {
        if (stub != null) {
            stub.close();
            stub = null;
        }
    }

    @BeforeEach
    void resetObservationState() {
        ExternalAsyncSubagentSetup.reset();
        ExternalDeferredSubagentSetup.reset();
    }

    // ------------------------------------------------------------------------------------------
    // Mode 1: async pub/sub through BaseAsyncSubagentSetup
    // ------------------------------------------------------------------------------------------

    /** Submits the success prompt through the short form and awaits the run's outcome. */
    @SuppressWarnings("unused")
    public static void asyncSubmitAndAwait(Event event, RunnerContext ctx) throws Exception {
        BaseAsyncSubagentSetup setup =
                (BaseAsyncSubagentSetup) ctx.getResource(RESOURCE_NAME, ResourceType.AGENT);
        SubagentResult result = setup.submit(ctx, SUCCESS_PROMPT).await();
        ctx.sendEvent(new OutputEvent(result.isSuccess() + "|" + result.getResult()));
    }

    @Test
    void asyncModeFetchesSuccessfulResult() throws Exception {
        assertThat(run(agent("asyncSubmitAndAwait", asyncSetup()), false))
                .singleElement()
                .satisfies(value -> assertSuccessfulEcho(value, SUCCESS_PROMPT));
    }

    /** Submits the failure prompt; the remote run fails and the error surfaces in the Result. */
    @SuppressWarnings("unused")
    public static void asyncSubmitFailingPrompt(Event event, RunnerContext ctx) throws Exception {
        BaseAsyncSubagentSetup setup =
                (BaseAsyncSubagentSetup) ctx.getResource(RESOURCE_NAME, ResourceType.AGENT);
        SubagentResult result = setup.submit(ctx, FAILURE_PROMPT).await();
        ctx.sendEvent(new OutputEvent(result.isSuccess() + "|" + result.getErrorMessage()));
    }

    @Test
    void asyncModeSurfacesARemoteFailure() throws Exception {
        assertRemoteFailure(run(agent("asyncSubmitFailingPrompt", asyncSetup()), false));
    }

    /** Batches one success and one failure handle and resolves them together. */
    @SuppressWarnings("unused")
    public static void asyncBatchSuccessAndFailure(Event event, RunnerContext ctx)
            throws Exception {
        BaseAsyncSubagentSetup setup =
                (BaseAsyncSubagentSetup) ctx.getResource(RESOURCE_NAME, ResourceType.AGENT);
        SubagentFuture success = setup.submit(ctx, SUCCESS_PROMPT);
        SubagentFuture failure = setup.submit(ctx, FAILURE_PROMPT);
        List<SubagentResult> results = success.combine(failure).awaitAll();
        ctx.sendEvent(
                new OutputEvent(
                        results.get(0).isSuccess()
                                + "|"
                                + results.get(0).getResult()
                                + "||"
                                + results.get(1).isSuccess()
                                + "|"
                                + results.get(1).getErrorMessage()));
    }

    @Test
    void asyncModeCombineResolvesSuccessAndFailureTogether() throws Exception {
        assertThat(run(agent("asyncBatchSuccessAndFailure", asyncSetup()), false))
                .singleElement()
                .satisfies(
                        value -> {
                            String[] halves = value.split("\\|\\|");
                            assertSuccessfulEcho(halves[0], SUCCESS_PROMPT);
                            assertThat(halves[1])
                                    .startsWith("false|")
                                    .contains("mock agent failed on demand");
                        });
    }

    // ------------------------------------------------------------------------------------------
    // Mode 2: deferred execution through BaseDeferredSubagentSetup
    // ------------------------------------------------------------------------------------------

    /** Resolves one deferred handle with the success prompt, issued at resolve time. */
    @SuppressWarnings("unused")
    public static void deferredSubmitAndAwait(Event event, RunnerContext ctx) throws Exception {
        BaseDeferredSubagentSetup setup =
                (BaseDeferredSubagentSetup) ctx.getResource(RESOURCE_NAME, ResourceType.AGENT);
        SubagentResult result = setup.submit(ctx, SUCCESS_PROMPT).await();
        ctx.sendEvent(new OutputEvent(result.isSuccess() + "|" + result.getResult()));
    }

    @Test
    void deferredModeFetchesSuccessfulResult() throws Exception {
        assertThat(run(agent("deferredSubmitAndAwait", deferredSetup()), false))
                .singleElement()
                .satisfies(value -> assertSuccessfulEcho(value, SUCCESS_PROMPT));
    }

    /** Resolves one deferred handle with the failure prompt. */
    @SuppressWarnings("unused")
    public static void deferredSubmitFailingPrompt(Event event, RunnerContext ctx)
            throws Exception {
        BaseDeferredSubagentSetup setup =
                (BaseDeferredSubagentSetup) ctx.getResource(RESOURCE_NAME, ResourceType.AGENT);
        SubagentResult result = setup.submit(ctx, FAILURE_PROMPT).await();
        ctx.sendEvent(new OutputEvent(result.isSuccess() + "|" + result.getErrorMessage()));
    }

    @Test
    void deferredModeSurfacesARemoteFailure() throws Exception {
        assertRemoteFailure(run(agent("deferredSubmitFailingPrompt", deferredSetup()), false));
    }

    // ------------------------------------------------------------------------------------------
    // Mode 3: reconciliation across the crash window (idempotent resubmission)
    // ------------------------------------------------------------------------------------------

    /**
     * Simulates a failover after the POST landed but before its durable record was persisted: a
     * fresh setup instance, with no state from the crashed process, must find the original remote
     * task through the deterministic id, and its reconciler must not start a duplicate.
     */
    @Test
    void reconcileAfterCrashResumesTheOriginalTask() throws Exception {
        String sessionId = "reco-crash-" + UUID.randomUUID();
        String callId = "call-1";
        LOG.info("[test] reconcile after crash, session={}", sessionId);
        ExternalAgentClient client = new ExternalAgentClient(baseUrl);
        int tasksBefore = client.taskCount();

        ExternalAsyncSubagentSetup original = asyncSetup();
        original.callSubmitRequest(sessionId, callId, SUCCESS_PROMPT);
        assertThat(client.taskCount()).isEqualTo(tasksBefore + 1);

        // Failover: a brand-new setup instance with nothing in memory.
        ExternalAsyncSubagentSetup recovered = asyncSetup();
        assertThat(recovered.callQueryStatus(sessionId, callId).getState())
                .describedAs("the recovered setup must find the original task")
                .isIn(
                        BaseAsyncSubagentSetup.RunStatus.State.RUNNING,
                        BaseAsyncSubagentSetup.RunStatus.State.COMPLETED);

        // An existing task, whether running or completed, must not be submitted again.
        recovered.reconcileSubmitRequest(sessionId, callId, SUCCESS_PROMPT);
        assertThat(client.taskCount()).isEqualTo(tasksBefore + 1);

        // The recovered setup tracks the original task to its terminal result.
        BaseAsyncSubagentSetup.RunStatus probe = waitForTerminal(recovered, sessionId, callId);
        assertThat(probe.getState()).isEqualTo(BaseAsyncSubagentSetup.RunStatus.State.COMPLETED);
        SubagentResult result = recovered.callFetchResult(sessionId, callId);
        assertThat(result.isSuccess()).isTrue();
        assertSuccessfulEcho("true|" + result.getResult(), SUCCESS_PROMPT);
        assertThat(client.taskCount()).isEqualTo(tasksBefore + 1);
        LOG.info("[test] reconcile after crash done, original task resumed without duplication");
    }

    /**
     * Simulates a crash where the POST never landed: the reconciler's probe sees NOT_STARTED and
     * starts the run; a second reconciliation finds the existing task and adds no duplicate.
     */
    @Test
    void reconcileRepostsWhenThePostNeverLanded() throws Exception {
        String sessionId = "reco-lost-" + UUID.randomUUID();
        String callId = "call-1";
        LOG.info("[test] reconcile lost POST, session={}", sessionId);
        ExternalAgentClient client = new ExternalAgentClient(baseUrl);
        int tasksBefore = client.taskCount();

        ExternalAsyncSubagentSetup setup = asyncSetup();
        assertThat(setup.callQueryStatus(sessionId, callId).getState())
                .isEqualTo(BaseAsyncSubagentSetup.RunStatus.State.NOT_STARTED);

        // First reconciliation: nothing on the service, so the POST is (re)sent.
        setup.reconcileSubmitRequest(sessionId, callId, SUCCESS_PROMPT);
        assertThat(client.taskCount()).isEqualTo(tasksBefore + 1);
        assertThat(setup.callQueryStatus(sessionId, callId).getState())
                .isIn(
                        BaseAsyncSubagentSetup.RunStatus.State.RUNNING,
                        BaseAsyncSubagentSetup.RunStatus.State.COMPLETED);

        // Second reconciliation: the run exists now; nothing is repaired or duplicated.
        setup.reconcileSubmitRequest(sessionId, callId, SUCCESS_PROMPT);
        assertThat(client.taskCount()).isEqualTo(tasksBefore + 1);
        LOG.info("[test] reconcile lost POST done, task started exactly once");
    }

    /** Probes until the run reaches a terminal state; fails after 15 seconds. */
    private static BaseAsyncSubagentSetup.RunStatus waitForTerminal(
            ExternalAsyncSubagentSetup setup, String sessionId, String callId) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (true) {
            BaseAsyncSubagentSetup.RunStatus probe = setup.callQueryStatus(sessionId, callId);
            switch (probe.getState()) {
                case COMPLETED:
                case FAILED:
                    return probe;
                default:
                    if (System.currentTimeMillis() > deadline) {
                        throw new AssertionError(
                                "task of "
                                        + sessionId
                                        + "#"
                                        + callId
                                        + " never reached a"
                                        + " terminal state");
                    }
                    Thread.sleep(500);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void externalSubagentsWorkThroughToolDispatch(boolean parallel) throws Exception {
        try (ExternalAgentStubService service = ExternalAgentStubService.start(0)) {
            Agent agent = agent(service);
            agent.addResource(
                    "model",
                    ResourceType.CHAT_MODEL,
                    ResourceDescriptor.Builder.newBuilder(ToolCallingModel.class.getName())
                            .addInitialArgument("connection", "test")
                            .addInitialArgument(
                                    "tools", List.of("_subagent_deferred", "_subagent_async"))
                            .build());
            agent.addAction(
                    new String[] {InputEvent.EVENT_TYPE},
                    getClass().getMethod("request", Event.class, RunnerContext.class));
            assertThat(run(agent, parallel)).containsExactly("tools-done");
        }
    }

    @Test
    void externalSubagentsJoinOrdinaryDurableAndChatCalls() throws Exception {
        try (ExternalAgentStubService service = ExternalAgentStubService.start(0)) {
            Agent agent = agent(service);
            agent.addResource(
                    "model",
                    ResourceType.CHAT_MODEL,
                    ResourceDescriptor.Builder.newBuilder(Model.class.getName())
                            .addInitialArgument("connection", "test")
                            .build());
            agent.addAction(
                    new String[] {InputEvent.EVENT_TYPE},
                    getClass().getMethod("mixed", Event.class, RunnerContext.class));
            assertThat(run(agent, false)).containsExactly("done");
        }
    }

    private static Agent agent(ExternalAgentStubService service) throws Exception {
        Agent agent = new Agent();
        for (String name : List.of("deferred", "async")) {
            Class<?> type =
                    name.equals("deferred")
                            ? ExternalDeferredSubagentSetup.class
                            : ExternalAsyncSubagentSetup.class;
            agent.addResource(
                    name,
                    ResourceType.AGENT,
                    ResourceDescriptor.Builder.newBuilder(type.getName())
                            .addInitialArgument("base_url", service.baseUrl())
                            .addInitialArgument(
                                    SubagentSetup.FIELD_INPUT_SCHEMA, "{\"type\":\"object\"}")
                            .build());
        }
        return agent;
    }

    public static void request(Event event, RunnerContext ctx) throws Exception {
        ChatResult response = ctx.chat("model", List.of(ChatMessage.user("hello"))).await();
        ctx.sendEvent(new OutputEvent(response.getText()));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void mixed(Event event, RunnerContext ctx) throws Exception {
        SubagentSetup deferred = (SubagentSetup) ctx.getResource("deferred", ResourceType.AGENT);
        SubagentSetup async = (SubagentSetup) ctx.getResource("async", ResourceType.AGENT);
        List<AsyncFuture<Object>> calls =
                (List)
                        List.of(
                                ctx.executeAsync(() -> "ordinary"),
                                deferred.submit(ctx, "deferred"),
                                ctx.durableExecuteAsync(
                                        new DurableCallable<String>() {
                                            @Override
                                            public String getId() {
                                                return "durable";
                                            }

                                            @Override
                                            public Class<String> getResultClass() {
                                                return String.class;
                                            }

                                            @Override
                                            public String call() {
                                                return "durable-result";
                                            }
                                        }),
                                async.submit(ctx, "async"),
                                ctx.chat("model", List.of(ChatMessage.user("hello"))));
        List<Outcome<Object>> results = ctx.gather(calls).await();
        assertThat(results).allMatch(Outcome::isSuccess);
        assertThat(results.get(0).getValue()).isEqualTo("ordinary");
        assertThat(((SubagentResult) results.get(1).getValue()).getResult())
                .isEqualTo("[offline-mock] echo: deferred");
        assertThat(results.get(2).getValue()).isEqualTo("durable-result");
        assertThat(((SubagentResult) results.get(3).getValue()).getResult())
                .isEqualTo("[offline-mock] echo: async");
        assertThat(((ChatResult) results.get(4).getValue()).getText()).isEqualTo("chat-result");
        ctx.sendEvent(new OutputEvent("done"));
    }

    public static class Model extends BaseChatModelSetup {
        public Model(ResourceDescriptor descriptor, ResourceContext context) {
            super(descriptor, context);
        }

        @Override
        public void open() {}

        @Override
        public Map<String, Object> getParameters() {
            return Map.of();
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, Map<String, Object> args, Map<String, Object> params) {
            return new ChatResult(
                    ChatMessage.assistant("chat-result"), null, null, null, null, Map.of());
        }
    }

    /**
     * A deterministic model that delegates to both external agents, then consumes their results.
     */
    public static class ToolCallingModel extends Model {
        public ToolCallingModel(ResourceDescriptor descriptor, ResourceContext context) {
            super(descriptor, context);
        }

        @Override
        public ChatResult chat(
                List<ChatMessage> messages, Map<String, Object> args, Map<String, Object> params) {
            if (messages.size() == 1) {
                return new ChatResult(
                        ChatMessage.assistant(
                                List.of(
                                        new ToolCallBlock(
                                                "deferred-call",
                                                "_subagent_deferred",
                                                Map.of("prompt", "hello")),
                                        new ToolCallBlock(
                                                "async-call",
                                                "_subagent_async",
                                                Map.of("prompt", "hello")))));
            }
            List<ToolResultBlock> results =
                    messages.stream()
                            .flatMap(message -> message.getBlocks().stream())
                            .filter(ToolResultBlock.class::isInstance)
                            .map(ToolResultBlock.class::cast)
                            .collect(Collectors.toList());
            assertThat(results)
                    .extracting(ToolResultBlock::getCallId)
                    .containsExactlyInAnyOrder("deferred-call", "async-call");
            assertThat(results)
                    .allSatisfy(
                            result -> {
                                assertThat(result.isError()).isFalse();
                                assertThat(result.getText())
                                        .contains("[offline-mock] echo:", "hello");
                            });
            return new ChatResult(ChatMessage.assistant("tools-done"));
        }
    }

    // ------------------------------------------------------------------------------------------
    // Assertions and job execution
    // ------------------------------------------------------------------------------------------

    /**
     * Asserts a {@code true|<result>} output. The mock backend echoes deterministically, so its
     * answer is asserted exactly; a real LLM backend only needs a non-blank answer.
     */
    private static void assertSuccessfulEcho(String output, String prompt) {
        assertThat(output).startsWith("true|");
        String answer = output.substring("true|".length());
        if ("mock".equals(llmBackend)) {
            assertThat(answer).isEqualTo("[offline-mock] echo: " + prompt);
        } else {
            assertThat(answer).isNotBlank();
        }
    }

    /** An async-mode setup against the running service, with the configured probe interval. */
    private static ExternalAsyncSubagentSetup asyncSetup() {
        return new ExternalAsyncSubagentSetup(baseUrl, PROBE_INTERVAL_MILLIS);
    }

    /** A deferred-mode setup against the running service, with the configured probe interval. */
    private static ExternalDeferredSubagentSetup deferredSetup() {
        return new ExternalDeferredSubagentSetup(baseUrl, PROBE_INTERVAL_MILLIS);
    }

    private static Agent agent(String actionMethod, SubagentSetup setup) throws Exception {
        Agent agent = new Agent();
        agent.addResource(RESOURCE_NAME, ResourceType.AGENT, setup.getDescriptor());
        agent.addAction(
                new String[] {InputEvent.EVENT_TYPE},
                ExternalSubagentE2ETest.class.getMethod(
                        actionMethod, Event.class, RunnerContext.class));
        return agent;
    }

    private static void assertRemoteFailure(List<String> results) {
        assertThat(results)
                .singleElement()
                .satisfies(
                        output ->
                                assertThat(output)
                                        .startsWith("false|")
                                        .contains("mock agent failed on demand"));
    }

    /** Runs a bounded Flink job through the public API and collects its final outputs. */
    private static List<String> run(Agent agent, boolean parallelToolCalls) throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        AgentsExecutionEnvironment agentsEnv =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        agentsEnv.getConfig().set(AgentExecutionOptions.TOOL_CALL_ASYNC, parallelToolCalls);
        agentsEnv.getConfig().set(AgentExecutionOptions.NUM_ASYNC_THREADS, 8);
        agentsEnv.getConfig().set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 5);
        List<String> outputs = new ArrayList<>();
        try (CloseableIterator<Object> results =
                agentsEnv
                        .fromDataStream(
                                env.fromElements(1L), (KeySelector<Long, Long>) value -> value)
                        .apply(agent)
                        .toDataStream()
                        .collectAsync()) {
            agentsEnv.execute();
            results.forEachRemaining(value -> outputs.add(String.valueOf(value)));
        }
        return outputs;
    }
}
