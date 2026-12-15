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
package org.apache.flink.agents.integration.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.flink.FlinkVersion;
import org.apache.flink.agents.api.AgentsExecutionEnvironment;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.apache.flink.agents.api.yaml.YamlLoader;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.plan.Function;
import org.apache.flink.agents.plan.JavaFunction;
import org.apache.flink.agents.plan.PythonFunction;
import org.apache.flink.agents.plan.actions.Action;
import org.apache.flink.agents.runtime.CompileUtils;
import org.apache.flink.agents.runtime.operator.ActionExecutionOperator;
import org.apache.flink.agents.runtime.operator.ActionExecutionOperatorCoordinator;
import org.apache.flink.agents.runtime.operator.planupdate.ExternalCoordinationSupport;
import org.apache.flink.api.common.JobID;
import org.apache.flink.api.common.JobStatus;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.functions.MapFunction;
import org.apache.flink.api.common.state.ListState;
import org.apache.flink.api.common.state.ListStateDescriptor;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.configuration.CheckpointingOptions;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.RestOptions;
import org.apache.flink.configuration.RestartStrategyOptions;
import org.apache.flink.connector.file.src.FileSource;
import org.apache.flink.connector.file.src.reader.TextLineInputFormat;
import org.apache.flink.core.execution.CheckpointType;
import org.apache.flink.core.execution.SavepointFormatType;
import org.apache.flink.python.PythonOptions;
import org.apache.flink.runtime.checkpoint.CheckpointException;
import org.apache.flink.runtime.checkpoint.CheckpointFailureReason;
import org.apache.flink.runtime.jobgraph.JobGraph;
import org.apache.flink.runtime.jobgraph.OperatorID;
import org.apache.flink.runtime.jobgraph.SavepointRestoreSettings;
import org.apache.flink.runtime.minicluster.MiniCluster;
import org.apache.flink.runtime.minicluster.MiniClusterConfiguration;
import org.apache.flink.runtime.state.FunctionInitializationContext;
import org.apache.flink.runtime.state.FunctionSnapshotContext;
import org.apache.flink.streaming.api.checkpoint.CheckpointedFunction;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.KeyedStream;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.functions.sink.v2.DiscardingSink;
import org.apache.flink.streaming.api.operators.AbstractStreamOperatorFactory;
import org.apache.flink.streaming.api.operators.ChainingStrategy;
import org.apache.flink.streaming.api.operators.OneInputStreamOperatorFactory;
import org.apache.flink.streaming.api.operators.StreamOperator;
import org.apache.flink.streaming.api.operators.StreamOperatorParameters;
import org.apache.flink.test.util.TestUtils;
import org.apache.flink.util.ExceptionUtils;
import org.apache.flink.util.function.SupplierWithException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.annotation.Nullable;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.apache.flink.runtime.testutils.CommonTestUtils.waitUntilCondition;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Verifies that plan updates submitted over REST take effect after a checkpoint. */
class AgentPlanUpdateE2ETest {
    private static final ObjectMapper JSON = JacksonMapperFactory.builder().build();
    private static final BigDecimal AMOUNT = new BigDecimal("1.000000000000000000001");
    private static final String UID = "agent/plan+update";
    private static final Set<String> OUTPUTS = ConcurrentHashMap.newKeySet();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static volatile CountDownLatch oldActionStarted;
    private static volatile CountDownLatch releaseOldAction;
    private static volatile CountDownLatch oldActionStopped;
    private static final AtomicBoolean BLOCK_NEXT_ACTION = new AtomicBoolean();
    private static volatile CompletableFuture<List<String>> recoveredOutputs;

    private static final class ObserveRecovery
            implements MapFunction<Object, String>, CheckpointedFunction {
        private transient ListState<String> seen;
        private transient boolean restored;

        @Override
        public void initializeState(FunctionInitializationContext context) throws Exception {
            seen =
                    context.getOperatorStateStore()
                            .getListState(new ListStateDescriptor<>("seen", String.class));
            restored = context.isRestored();
        }

        @Override
        public void snapshotState(FunctionSnapshotContext context) {}

        @Override
        public String map(Object value) throws Exception {
            final String result = String.valueOf(value);
            if (!restored && result.equals("count:3")) {
                throw new IOException("Fail after the completed checkpoint");
            }
            seen.add(result);
            OUTPUTS.add(result);
            if (restored && result.equals("count:3")) {
                final List<String> history = new ArrayList<>();
                seen.get().forEach(history::add);
                recoveredOutputs.complete(history);
            }
            return result;
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    @Timeout(90)
    void recoverDownstreamOutput(boolean enabled, boolean update, @TempDir Path directory)
            throws Exception {
        assumeTrue(
                !enabled || FlinkVersion.byCode("2.5").isPresent(),
                "Updates require Flink 2.5 or later.");
        final Path input = Files.createDirectory(directory.resolve("input"));
        final Configuration config = new Configuration();
        config.set(RestartStrategyOptions.RESTART_STRATEGY, "fixed-delay");
        config.set(RestartStrategyOptions.RESTART_STRATEGY_FIXED_DELAY_ATTEMPTS, 1);
        config.set(RestartStrategyOptions.RESTART_STRATEGY_FIXED_DELAY_DELAY, Duration.ZERO);
        recoveredOutputs = new CompletableFuture<>();
        oldActionStarted = new CountDownLatch(1);
        oldActionStopped = new CountDownLatch(1);
        releaseOldAction = new CountDownLatch(1);
        final StreamExecutionEnvironment env =
                StreamExecutionEnvironment.getExecutionEnvironment(config);
        env.setParallelism(1);
        env.enableCheckpointing(Duration.ofHours(1).toMillis());
        final FileSource<String> source =
                FileSource.forRecordStreamFormat(
                                new TextLineInputFormat(),
                                new org.apache.flink.core.fs.Path(input.toUri()))
                        .monitorContinuously(Duration.ofMillis(50))
                        .build();
        final KeyedStream<String, String> keyed =
                env.fromSource(source, WatermarkStrategy.noWatermarks(), "input")
                        .keyBy(value -> value);
        final AgentPlan initial = plan(false, "countWithBlockedRun");
        // Keep the observer in a separate task so the checkpoint barrier crosses a network edge.
        CompileUtils.connectToAgent(keyed, initial, TypeInformation.of(Object.class), UID, enabled)
                .rebalance()
                .map(new ObserveRecovery())
                .uid("observer")
                .sinkTo(new DiscardingSink<>());
        final JobGraph job = env.getStreamGraph().getJobGraph();
        final JobID jobId = job.getJobID();
        try (MiniCluster cluster =
                new MiniCluster(
                        new MiniClusterConfiguration.Builder()
                                .withRandomPorts()
                                .setNumSlotsPerTaskManager(3)
                                .build())) {
            cluster.start();
            final URI rest = cluster.getRestAddress().get(20, TimeUnit.SECONDS);
            cluster.submitJob(job).get(20, TimeUnit.SECONDS);
            writeInput(directory, input, "one", "same-key");
            awaitOutput("count:1");
            BLOCK_NEXT_ACTION.set(true);
            writeInput(directory, input, "two", "same-key");
            assertThat(oldActionStarted.await(20, TimeUnit.SECONDS)).isTrue();
            String id = null;
            if (update) {
                final JsonNode replacement = JSON.valueToTree(plan(false, "count"));
                id = submit(rest, jobId, replacement).path("planId").asText();
                assertThat(id).hasSize(64);
                awaitStatus(rest, jobId, "phase", "WAITING_FOR_CHECKPOINT");
            }
            final CompletableFuture<Long> checkpoint =
                    cluster.triggerCheckpoint(jobId, CheckpointType.CONFIGURED);
            if (update) {
                awaitActivationCheckpoint();
                assertThat(checkpoint).isNotDone();
            } else {
                checkpoint.get(20, TimeUnit.SECONDS);
            }
            releaseOldAction.countDown();
            final long completed = checkpoint.get(20, TimeUnit.SECONDS);
            awaitOutput("count:2");
            if (update) {
                awaitStatus(rest, jobId, "activePlanId", id);
            }
            writeInput(directory, input, "three", "same-key");
            final List<String> history = recoveredOutputs.get(20, TimeUnit.SECONDS);
            assertRestoredCheckpoint(rest, jobId, completed);
            cluster.cancelJob(jobId).get(20, TimeUnit.SECONDS);
            assertThat(history)
                    .as("enabled=%s, update=%s, restored checkpoint=%s", enabled, update, completed)
                    .containsExactly("count:1", "count:2", "count:3");
        } finally {
            releaseOldAction.countDown();
            BLOCK_NEXT_ACTION.set(false);
        }
    }

    @AfterEach
    void clearOutputs() {
        OUTPUTS.clear();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(90)
    void changesActionsAndRestoresTheCommittedPlan(boolean python, @TempDir Path directory)
            throws Exception {
        assumeTrue(FlinkVersion.byCode("2.5").isPresent(), "Requires Flink 2.5 or later.");
        assertThat(ExternalCoordinationSupport.isAvailable())
                .as("external coordination is available in the Flink 2.5 distribution")
                .isTrue();

        final Path input = Files.createDirectory(directory.resolve("input"));
        final Path pyFile = python ? writePythonActions(directory) : null;
        final Configuration configuration = new Configuration();
        configuration.set(RestOptions.BIND_PORT, "0");
        final AgentPlan initial = plan(python, "first");
        final AgentPlan replacement = plan(python, "second");
        oldActionStarted = new CountDownLatch(1);
        releaseOldAction = new CountDownLatch(1);

        try (MiniCluster cluster =
                new MiniCluster(
                        new MiniClusterConfiguration.Builder()
                                .withRandomPorts()
                                .setConfiguration(configuration)
                                .setNumSlotsPerTaskManager(6)
                                .build())) {
            cluster.start();
            final URI rest = cluster.getRestAddress().get(20, TimeUnit.SECONDS);
            final JobGraph original = jobGraph(input, pyFile, initial, 2, true, false);
            final JobID jobId = original.getJobID();
            cluster.submitJob(original).get(20, TimeUnit.SECONDS);
            writeInput(directory, input, "one");
            awaitOutput("first:initial:one");

            final HttpResponse<String> invalidOperation =
                    send(rest, jobId, JSON.createObjectNode().put("operation", "invalid"));
            assertThat(invalidOperation.statusCode()).as(invalidOperation.body()).isEqualTo(400);
            assertThat(invalidOperation.body()).contains("operation must be submit or status");

            final ObjectNode invalidPlan = JSON.valueToTree(replacement);
            invalidPlan.put("agent_name", "other");
            final JsonNode invalid = submit(rest, jobId, invalidPlan);
            assertThat(invalid.path("planId").asText()).isNotEmpty();
            awaitStatus(rest, jobId, "rejectedPlanId", invalid.path("planId").asText());

            final JsonNode incompatible =
                    submit(rest, jobId, JSON.valueToTree(plan(!python, "second")));
            final String rejectedId = incompatible.path("planId").asText();
            assertThat(rejectedId).isNotEmpty();
            awaitStatus(rest, jobId, "rejectedPlanId", rejectedId);
            assertThat(status(rest, jobId).path("rejectionReason").asText()).isNotBlank();
            writeInput(directory, input, "after-rejection");
            awaitOutput("first:initial:after-rejection");

            if (python) {
                final JsonNode invalidSignature =
                        submit(rest, jobId, JSON.valueToTree(plan(true, "bad_signature")));
                assertThat(invalidSignature.path("planId").asText()).hasSize(64);
                awaitStatus(
                        rest, jobId, "rejectedPlanId", invalidSignature.path("planId").asText());
            }

            final JsonNode accepted = submit(rest, jobId, JSON.valueToTree(replacement));
            final String id = accepted.path("planId").asText();
            assertThat(id).hasSize(64);
            assertThat(submit(rest, jobId, JSON.valueToTree(replacement)).path("planId").asText())
                    .isEqualTo(id);
            awaitStatus(rest, jobId, "phase", "WAITING_FOR_CHECKPOINT");

            writeInput(directory, input, "two");
            final CompletableFuture<?> activation;
            if (python) {
                awaitOutput("first:initial:two");
                activation = cluster.triggerCheckpoint(jobId, CheckpointType.CONFIGURED);
            } else {
                assertThat(oldActionStarted.await(20, TimeUnit.SECONDS)).isTrue();
                try {
                    activation = cluster.triggerCheckpoint(jobId, CheckpointType.CONFIGURED);
                    awaitStatus(rest, jobId, "phase", "ACTIVATING");
                    assertThat(activation).isNotDone();
                } finally {
                    releaseOldAction.countDown();
                }
                awaitOutput("first:initial:two");
            }
            activation.get(25, TimeUnit.SECONDS);
            awaitStatus(rest, jobId, "activePlanId", id);
            writeInput(directory, input, "three");
            awaitOutput("second:revised:three");
            assertThat(OUTPUTS).doesNotContain("first:initial:three");

            final String savepoint = savepointWithSinglePlan(cluster, original, directory);
            cluster.cancelJob(jobId).get(20, TimeUnit.SECONDS);
            final JobGraph restored = jobGraph(input, pyFile, initial, 3, true, false);
            restored.setSavepointRestoreSettings(SavepointRestoreSettings.forPath(savepoint));
            cluster.submitJob(restored).get(20, TimeUnit.SECONDS);
            writeInput(directory, input, "four");
            awaitOutput("second:revised:four");
            assertThat(status(rest, restored.getJobID()).path("activePlanId").asText())
                    .isEqualTo(id);
            assertThat(cluster.getJobStatus(restored.getJobID()).get(20, TimeUnit.SECONDS))
                    .isEqualTo(JobStatus.RUNNING);
            final String rescaledSavepoint = savepointWithSinglePlan(cluster, restored, directory);
            cluster.cancelJob(restored.getJobID()).get(20, TimeUnit.SECONDS);

            final JobGraph restoredWithUpdatesDisabled =
                    jobGraph(input, pyFile, initial, 2, false, false);
            restoredWithUpdatesDisabled.setSavepointRestoreSettings(
                    SavepointRestoreSettings.forPath(rescaledSavepoint));
            cluster.submitJob(restoredWithUpdatesDisabled).get(20, TimeUnit.SECONDS);
            writeInput(directory, input, "five");
            awaitOutput("second:revised:five");
            assertUpdatesDisabled(rest, restoredWithUpdatesDisabled.getJobID());
            cluster.cancelJob(restoredWithUpdatesDisabled.getJobID()).get(20, TimeUnit.SECONDS);
        }
    }

    private static String savepointWithSinglePlan(MiniCluster cluster, JobGraph job, Path directory)
            throws Exception {
        final String savepoint =
                cluster.triggerSavepoint(
                                job.getJobID(),
                                directory.toString(),
                                false,
                                SavepointFormatType.CANONICAL)
                        .get(25, TimeUnit.SECONDS);
        final OperatorID operatorId = agentCoordinatorId(job).orElseThrow();
        final var state =
                TestUtils.loadCheckpointMetadata(savepoint).getOperatorStates().stream()
                        .filter(operator -> operatorId.equals(operator.getOperatorID()))
                        .findFirst()
                        .orElseThrow();
        for (int i = 0; i < state.getParallelism(); i++) {
            final int copies =
                    state.getState(i).getManagedOperatorState().stream()
                            .map(
                                    handle ->
                                            handle.getStateNameToPartitionOffsets()
                                                    .get("agent-plan-revision-v1"))
                            .filter(Objects::nonNull)
                            .mapToInt(meta -> meta.getOffsets().length)
                            .sum();
            assertThat(copies).as("AgentPlan copies in subtask %s", i).isEqualTo(i == 0 ? 1 : 0);
        }
        return savepoint;
    }

    @Test
    @Timeout(90)
    void activationCheckpointTimeoutCancelsTheBlockedAttemptAndRestoresThePreviousCheckpoint(
            @TempDir Path directory) throws Exception {
        assumeTrue(FlinkVersion.byCode("2.5").isPresent(), "Requires Flink 2.5 or later.");
        final Path input = Files.createDirectory(directory.resolve("input"));
        final Configuration configuration = new Configuration();
        configuration.set(CheckpointingOptions.CHECKPOINTING_TIMEOUT, Duration.ofSeconds(5));
        // Let the activation coordinator handle the abort even when Flink tolerates the timeout.
        configuration.set(CheckpointingOptions.TOLERABLE_FAILURE_NUMBER, 1);
        configuration.set(RestartStrategyOptions.RESTART_STRATEGY, "fixed-delay");
        configuration.set(RestartStrategyOptions.RESTART_STRATEGY_FIXED_DELAY_ATTEMPTS, 1);
        configuration.set(RestartStrategyOptions.RESTART_STRATEGY_FIXED_DELAY_DELAY, Duration.ZERO);
        oldActionStarted = new CountDownLatch(1);
        oldActionStopped = new CountDownLatch(1);
        releaseOldAction = new CountDownLatch(1);

        try (MiniCluster cluster =
                new MiniCluster(
                        new MiniClusterConfiguration.Builder()
                                .withRandomPorts()
                                .setNumSlotsPerTaskManager(3)
                                .build())) {
            cluster.start();
            final URI rest = cluster.getRestAddress().get(20, TimeUnit.SECONDS);
            final JobGraph job =
                    jobGraph(
                            input,
                            null,
                            plan(false, "countWithBlockedRun"),
                            1,
                            true,
                            false,
                            configuration);
            final JobID jobId = job.getJobID();
            cluster.submitJob(job).get(20, TimeUnit.SECONDS);
            writeInput(directory, input, "committed", "same-key");
            awaitOutput("count:1");
            final long previousCheckpoint =
                    cluster.triggerCheckpoint(jobId, CheckpointType.CONFIGURED)
                            .get(20, TimeUnit.SECONDS);

            BLOCK_NEXT_ACTION.set(true);
            writeInput(directory, input, "blocked", "same-key");
            assertThat(oldActionStarted.await(20, TimeUnit.SECONDS)).isTrue();

            submit(rest, jobId, JSON.valueToTree(plan(false, "second")));
            awaitStatus(rest, jobId, "phase", "WAITING_FOR_CHECKPOINT");
            final CompletableFuture<Long> activation =
                    cluster.triggerCheckpoint(jobId, CheckpointType.CONFIGURED);
            awaitActivationCheckpoint();

            final Throwable failure = catchThrowable(() -> activation.get(20, TimeUnit.SECONDS));
            final CheckpointException checkpointFailure =
                    ExceptionUtils.findThrowable(failure, CheckpointException.class)
                            .orElseThrow(() -> new AssertionError(failure));
            assertThat(checkpointFailure.getCheckpointFailureReason())
                    .isEqualTo(CheckpointFailureReason.CHECKPOINT_EXPIRED);
            assertThat(oldActionStopped.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(releaseOldAction.getCount()).isEqualTo(1);

            awaitOutput("count:2");
            assertRestoredCheckpoint(rest, jobId, previousCheckpoint);
            final JsonNode status = status(rest, jobId);
            assertThat(status.path("activePlanId").isNull()).isTrue();
            assertThat(status.has("pendingPlanId")).isFalse();
            cluster.cancelJob(jobId).get(20, TimeUnit.SECONDS);
        } finally {
            releaseOldAction.countDown();
            BLOCK_NEXT_ACTION.set(false);
        }
    }

    private static void assertRestoredCheckpoint(URI rest, JobID jobId, long expected)
            throws Exception {
        final URI checkpoints = rest.resolve("/jobs/" + jobId + "/checkpoints");
        final HttpRequest statsRequest =
                HttpRequest.newBuilder(checkpoints).timeout(Duration.ofSeconds(10)).build();
        final HttpResponse<String> response =
                CLIENT.send(statsRequest, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).at("/latest/restored/id").asLong(-1))
                .isEqualTo(expected);
    }

    private static void awaitActivationCheckpoint() throws Exception {
        // Release the blocked Action only once the operator is processing the checkpoint.
        waitUntilCondition(
                () ->
                        Thread.getAllStackTraces().values().stream()
                                .flatMap(Arrays::stream)
                                .filter(
                                        frame ->
                                                frame.getClassName()
                                                        .equals(
                                                                ActionExecutionOperator.class
                                                                        .getName()))
                                .map(StackTraceElement::getMethodName)
                                .anyMatch(
                                        name ->
                                                name.equals("prepareSnapshotPreBarrier")
                                                        || name.equals("snapshotState")),
                20L,
                250);
    }

    @Test
    @Timeout(60)
    void yamlAndBuilderConfigureIndependentOperators(@TempDir Path directory) throws Exception {
        assumeTrue(FlinkVersion.byCode("2.5").isPresent(), "Requires Flink 2.5 or later.");
        final StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(1);
        final AgentsExecutionEnvironment agents =
                AgentsExecutionEnvironment.getExecutionEnvironment(env);
        final String definition =
                "agents:\n  - name: test-agent\n    operator: {uid: "
                        + UID
                        + "}\n"
                        + "    actions:\n      - name: emit\n        type: java\n        function: "
                        + FixtureActions.class.getName()
                        + ":first\n        trigger_conditions: [_input_event]\n"
                        + "        config: {prefix: initial}\n";
        agents.loadYaml(Files.writeString(directory.resolve("agent.yaml"), definition));
        final Path input = Files.createDirectory(directory.resolve("input"));
        final FileSource<String> source =
                FileSource.forRecordStreamFormat(
                                new TextLineInputFormat(),
                                new org.apache.flink.core.fs.Path(input.toUri()))
                        .monitorContinuously(Duration.ofMillis(50))
                        .build();
        final KeyedStream<String, String> keyed =
                env.fromSource(source, WatermarkStrategy.noWatermarks(), "input")
                        .keyBy(value -> value);
        assertThatThrownBy(
                        () ->
                                agents.fromDataStream(keyed)
                                        .apply("test-agent")
                                        .enablePlanUpdates()
                                        .toDataStream())
                .hasMessageContaining("aligned exactly-once checkpointing");
        env.enableCheckpointing(Duration.ofHours(1).toMillis());
        agents.fromDataStream(keyed)
                .apply("test-agent", "disabled")
                .toDataStream()
                .sinkTo(new DiscardingSink<>());
        agents.fromDataStream(keyed)
                .apply("test-agent")
                .enablePlanUpdates()
                .toDataStream()
                .map(new CollectResult())
                .sinkTo(new DiscardingSink<>());
        final JobGraph job = env.getStreamGraph().getJobGraph();
        try (MiniCluster cluster =
                new MiniCluster(
                        new MiniClusterConfiguration.Builder()
                                .withRandomPorts()
                                .setNumSlotsPerTaskManager(2)
                                .build())) {
            cluster.start();
            final URI rest = cluster.getRestAddress().get(20, TimeUnit.SECONDS);
            cluster.submitJob(job).get(20, TimeUnit.SECONDS);
            writeInput(directory, input, "one");
            awaitOutput("first:initial:one");
            assertThat(status(rest, job.getJobID()).path("phase").asText()).isEqualTo("IDLE");
            final HttpResponse<String> response =
                    send(
                            rest,
                            job.getJobID(),
                            "disabled",
                            JSON.createObjectNode().put("operation", "status"));
            assertThat(response.statusCode()).isEqualTo(404);
            assertThat(response.body()).contains("AgentPlan updates are disabled");
            final Path revised =
                    Files.writeString(
                            directory.resolve("revised.yaml"),
                            definition.replace("prefix: initial", "prefix: revised"));
            final AgentPlan replacement =
                    new AgentPlan(
                            YamlLoader.buildAgents(revised).getAgents().get("test-agent"),
                            (AgentConfiguration) agents.getConfig(),
                            "test-agent");
            final JsonNode planJson = JSON.valueToTree(replacement);
            assertThat(planJson.has("operator")).isFalse();
            final String id = submit(rest, job.getJobID(), planJson).path("planId").asText();
            assertThat(id).hasSize(64);
            awaitStatus(rest, job.getJobID(), "phase", "WAITING_FOR_CHECKPOINT");
            cluster.triggerCheckpoint(job.getJobID(), CheckpointType.CONFIGURED)
                    .get(20, TimeUnit.SECONDS);
            awaitStatus(rest, job.getJobID(), "activePlanId", id);
            writeInput(directory, input, "after");
            waitUntilCondition(
                    () -> OUTPUTS.stream().anyMatch(value -> value.endsWith(":after")), 50L, 400);
            assertThat(OUTPUTS)
                    .contains("first:revised:after")
                    .doesNotContain("first:initial:after");
            cluster.cancelJob(job.getJobID()).get(20, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectsEnablingUpdatesOnFlinkWithoutExternalCoordination(@TempDir Path directory)
            throws Exception {
        assumeFalse(FlinkVersion.byCode("2.5").isPresent(), "Requires a pre-2.5 Flink runtime.");
        final AgentPlan enabled = plan(false, "count");
        assertThatThrownBy(() -> jobGraph(directory, null, enabled, 1, true, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "AgentPlan updates require Flink with external operator coordination and a matching Flink Agents distribution.");
    }

    @Test
    @Timeout(60)
    void restoresStateFromSavepointWithoutAgentCoordinator(@TempDir Path directory)
            throws Exception {
        final Path input = Files.createDirectory(directory.resolve("input"));
        final AgentPlan plan = plan(false, "count");
        final JobGraph legacy = jobGraph(input, null, plan, 2, false, true);
        final JobGraph updated = jobGraph(input, null, plan, 3, false, false);
        assertThat(agentCoordinatorId(legacy)).isEmpty();
        assertThat(agentCoordinatorId(updated)).isPresent();

        try (MiniCluster cluster =
                new MiniCluster(
                        new MiniClusterConfiguration.Builder()
                                .withRandomPorts()
                                .setNumSlotsPerTaskManager(6)
                                .build())) {
            cluster.start();
            cluster.submitJob(legacy).get(20, TimeUnit.SECONDS);
            writeInput(directory, input, "legacy", "same-key");
            awaitOutput("count:1");
            final String savepoint =
                    cluster.triggerSavepoint(
                                    legacy.getJobID(),
                                    directory.toString(),
                                    false,
                                    SavepointFormatType.CANONICAL)
                            .get(25, TimeUnit.SECONDS);
            cluster.cancelJob(legacy.getJobID()).get(20, TimeUnit.SECONDS);

            updated.setSavepointRestoreSettings(SavepointRestoreSettings.forPath(savepoint));
            cluster.submitJob(updated).get(20, TimeUnit.SECONDS);
            writeInput(directory, input, "after-restore", "same-key");
            awaitOutput("count:2");
            final URI rest = cluster.getRestAddress().get(20, TimeUnit.SECONDS);
            if (FlinkVersion.byCode("2.5").isPresent()) {
                assertUpdatesDisabled(rest, updated.getJobID());
            } else {
                assertThat(
                                send(
                                                rest,
                                                updated.getJobID(),
                                                JSON.createObjectNode().put("operation", "status"))
                                        .statusCode())
                        .isEqualTo(404);
            }
            cluster.cancelJob(updated.getJobID()).get(20, TimeUnit.SECONDS);
        }
    }

    private static Optional<OperatorID> agentCoordinatorId(JobGraph job) throws Exception {
        final var classLoader = AgentPlanUpdateE2ETest.class.getClassLoader();
        for (var vertex : job.getVertices()) {
            for (var provider : vertex.getOperatorCoordinators()) {
                final var coordinator = provider.deserializeValue(classLoader);
                if (coordinator instanceof ActionExecutionOperatorCoordinator.Provider) {
                    return Optional.of(coordinator.getOperatorId());
                }
            }
        }
        return Optional.empty();
    }

    private static void assertUpdatesDisabled(URI rest, JobID jobId) throws Exception {
        final ObjectNode submission = JSON.createObjectNode().put("operation", "submit");
        submission.putObject("plan").putObject("actions");
        for (ObjectNode body :
                List.of(JSON.createObjectNode().put("operation", "status"), submission)) {
            final HttpResponse<String> response = send(rest, jobId, body);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(404);
            assertThat(response.body()).contains("AgentPlan updates are disabled");
        }
    }

    private static JobGraph jobGraph(
            Path input,
            @Nullable Path pyFile,
            AgentPlan initial,
            int parallelism,
            boolean planUpdatesEnabled,
            boolean legacy) {
        final Configuration configuration = new Configuration();
        configuration.set(RestartStrategyOptions.RESTART_STRATEGY, "none");
        return jobGraph(
                input, pyFile, initial, parallelism, planUpdatesEnabled, legacy, configuration);
    }

    private static JobGraph jobGraph(
            Path input,
            @Nullable Path pyFile,
            AgentPlan initial,
            int parallelism,
            boolean planUpdatesEnabled,
            boolean legacy,
            Configuration configuration) {
        if (pyFile != null) {
            configuration.set(
                    PythonOptions.PYTHON_FILES_DISTRIBUTED_CACHE_INFO,
                    Map.of("actions", pyFile.getFileName().toString()));
        }
        final StreamExecutionEnvironment env =
                StreamExecutionEnvironment.getExecutionEnvironment(configuration);
        if (pyFile != null) {
            env.registerCachedFile(pyFile.toUri().toString(), "actions");
        }
        env.setParallelism(parallelism);
        env.enableCheckpointing(Duration.ofHours(1).toMillis());
        final FileSource<String> source =
                FileSource.forRecordStreamFormat(
                                new TextLineInputFormat(),
                                new org.apache.flink.core.fs.Path(input.toUri()))
                        .monitorContinuously(Duration.ofMillis(50))
                        .build();
        final DataStream<String> stream =
                env.fromSource(source, WatermarkStrategy.noWatermarks(), "input").uid("input");
        final KeyedStream<String, String> keyed = stream.keyBy(value -> value);
        final DataStream<Object> output =
                legacy
                        ? keyed.transform(
                                        initial.getAgentName(),
                                        TypeInformation.of(Object.class),
                                        new LegacyAgentOperatorFactory(initial))
                                .uid(UID)
                        : CompileUtils.connectToAgent(
                                keyed,
                                initial,
                                TypeInformation.of(Object.class),
                                UID,
                                planUpdatesEnabled);
        output.map(new CollectResult()).uid("collect").sinkTo(new DiscardingSink<>()).uid("sink");
        return env.getStreamGraph().getJobGraph();
    }

    private static AgentPlan plan(boolean python, String actionName) throws Exception {
        final Function function =
                python
                        ? new PythonFunction("plan_update_actions", actionName)
                        : new JavaFunction(
                                FixtureActions.class,
                                actionName,
                                new Class<?>[] {Event.class, RunnerContext.class});
        final String prefix = actionName.equals("first") ? "initial" : "revised";
        final Map<String, Object> actionConfig =
                python || actionName.equals("first")
                        ? Map.of("prefix", prefix)
                        : Map.of("prefix", prefix, "amount", AMOUNT);
        final Action action =
                new Action("emit", function, List.of(InputEvent.EVENT_TYPE), actionConfig);
        return new AgentPlan(
                Map.of("emit", action), Map.of(), new AgentConfiguration(), "test-agent");
    }

    private static Path writePythonActions(Path directory) throws Exception {
        return Files.writeString(
                directory.resolve("plan_update_actions.py"),
                String.join(
                        "\n",
                        "from flink_agents.api.events.event import Event, InputEvent, OutputEvent",
                        "from flink_agents.api.runner_context import RunnerContext",
                        "def first(event: Event, ctx: RunnerContext) -> None:",
                        "    ctx.send_event(OutputEvent('first:' + ctx.get_action_config_value('prefix') + ':' + str(InputEvent.from_event(event).input)))",
                        "def second(event: Event, ctx: RunnerContext) -> None:",
                        "    ctx.send_event(OutputEvent('second:' + ctx.get_action_config_value('prefix') + ':' + str(InputEvent.from_event(event).input)))",
                        "def bad_signature(event: str, ctx: RunnerContext) -> None:",
                        "    pass",
                        ""));
    }

    private static void writeInput(Path directory, Path input, String value) throws Exception {
        writeInput(directory, input, value, value);
    }

    private static void writeInput(Path directory, Path input, String name, String value)
            throws Exception {
        final Path temp = Files.writeString(directory.resolve(name + ".tmp"), value + "\n");
        Files.move(temp, input.resolve(name + ".txt"), StandardCopyOption.ATOMIC_MOVE);
    }

    private static void awaitOutput(String output) throws Exception {
        waitUntilCondition(() -> OUTPUTS.contains(output), 50L, 400);
    }

    private static void awaitStatus(URI rest, JobID jobId, String field, String expected)
            throws Exception {
        final SupplierWithException<Boolean, Exception> matches =
                () -> expected.equals(status(rest, jobId).path(field).asText());
        waitUntilCondition(matches, 50L, 400);
    }

    private static JsonNode submit(URI rest, JobID jobId, JsonNode plan) throws Exception {
        final ObjectNode request = JSON.createObjectNode().put("operation", "submit");
        request.set("plan", plan);
        return post(rest, jobId, request);
    }

    private static JsonNode status(URI rest, JobID jobId) throws Exception {
        return post(rest, jobId, JSON.createObjectNode().put("operation", "status"));
    }

    private static JsonNode post(URI rest, JobID jobId, ObjectNode body) throws Exception {
        final HttpResponse<String> response = send(rest, jobId, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static HttpResponse<String> send(URI rest, JobID jobId, ObjectNode body)
            throws Exception {
        return send(rest, jobId, "agent%2Fplan+update", body);
    }

    private static HttpResponse<String> send(
            URI rest, JobID jobId, String encodedUid, ObjectNode body) throws Exception {
        final URI endpoint =
                rest.resolve("/jobs/" + jobId + "/coordinators/" + encodedUid + "/external");
        final HttpRequest request =
                HttpRequest.newBuilder(endpoint)
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    public static class FixtureActions {
        public static void first(Event event, RunnerContext ctx) throws Exception {
            if ("two".equals(InputEvent.fromEvent(event).getInput())) {
                ctx.executeAsync(
                                () -> {
                                    oldActionStarted.countDown();
                                    assertThat(releaseOldAction.await(30, TimeUnit.SECONDS))
                                            .isTrue();
                                    return null;
                                })
                        .await();
            }
            emit("first", event, ctx);
        }

        public static void second(Event event, RunnerContext ctx) {
            assertThat(ctx.getActionConfigValue("amount")).isEqualTo(AMOUNT);
            emit("second", event, ctx);
        }

        public static void countWithBlockedRun(Event event, RunnerContext ctx) throws Exception {
            if (BLOCK_NEXT_ACTION.compareAndSet(true, false)) {
                ctx.executeAsync(
                                () -> {
                                    oldActionStarted.countDown();
                                    try {
                                        releaseOldAction.await();
                                    } finally {
                                        oldActionStopped.countDown();
                                    }
                                    return null;
                                })
                        .await();
            }
            count(event, ctx);
        }

        public static void count(Event event, RunnerContext ctx) throws Exception {
            final MemoryObject memory = ctx.getShortTermMemory();
            final int count =
                    memory.isExist("count") ? (Integer) memory.get("count").getValue() : 0;
            memory.set("count", count + 1);
            ctx.sendEvent(new OutputEvent("count:" + (count + 1)));
        }

        private static void emit(String action, Event event, RunnerContext ctx) {
            ctx.sendEvent(
                    new OutputEvent(
                            action
                                    + ":"
                                    + ctx.getActionConfigValue("prefix")
                                    + ":"
                                    + InputEvent.fromEvent(event).getInput()));
        }
    }

    private static final class LegacyAgentOperatorFactory
            extends AbstractStreamOperatorFactory<Object>
            implements OneInputStreamOperatorFactory<String, Object> {
        private final AgentPlan plan;

        private LegacyAgentOperatorFactory(AgentPlan plan) {
            this.plan = plan;
            this.chainingStrategy = ChainingStrategy.ALWAYS;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T extends StreamOperator<Object>> T createStreamOperator(
                StreamOperatorParameters<Object> parameters) {
            final ActionExecutionOperator<String, Object> operator =
                    new ActionExecutionOperator<>(
                            plan,
                            true,
                            false,
                            parameters.getProcessingTimeService(),
                            parameters.getMailboxExecutor(),
                            null,
                            null);
            operator.setup(
                    parameters.getContainingTask(),
                    parameters.getStreamConfig(),
                    parameters.getOutput());
            return (T) operator;
        }

        @Override
        public Class<? extends StreamOperator> getStreamOperatorClass(ClassLoader classLoader) {
            return ActionExecutionOperator.class;
        }
    }

    private static final class CollectResult implements MapFunction<Object, String> {
        @Override
        public String map(Object value) {
            final String result = String.valueOf(value);
            OUTPUTS.add(result);
            return result;
        }
    }
}
