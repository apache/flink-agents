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

package org.apache.flink.agents.api.agents;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.ConfigOption;

import java.time.Duration;
import java.util.List;

/** Execution options for Flink Agents. */
@Stable(since = ApiVersions.V1_0_0)
public class AgentExecutionOptions {

    /** Behavior when a trigger condition throws or returns a non-Boolean value. */
    public enum ConditionEvaluationFailureStrategy {
        WARN_AND_SKIP,
        FAIL
    }

    public static final ConfigOption<ConditionEvaluationFailureStrategy>
            CONDITION_EVALUATION_FAILURE_STRATEGY =
                    ConfigOption.builder(
                                    "action.trigger-condition.evaluate-failure-strategy",
                                    ConditionEvaluationFailureStrategy.class)
                            .defaultValue(ConditionEvaluationFailureStrategy.WARN_AND_SKIP)
                            .description(
                                    "Behavior when evaluating a trigger condition for an Event fails. "
                                            + "WARN_AND_SKIP logs a warning and treats the condition as false. FAIL "
                                            + "fails the Flink task. Initialization failures are not affected.")
                            .build();

    public static final ConfigOption<String> JOB_IDENTIFIER =
            ConfigOption.builder("job-identifier", String.class)
                    .description(
                            "Stable job identifier used to scope Mem0 long-term memory. Keep an "
                                    + "explicit value unchanged across restores. If unset, the initial "
                                    + "Flink JobID is stored in operator state and reused when restoring a "
                                    + "checkpoint or savepoint.")
                    .build();

    @Experimental(inProgress = true)
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static final ConfigOption<List<String>> EVENT_LISTENERS =
            (ConfigOption)
                    ConfigOption.builder("event-listeners", List.class)
                            .description(
                                    "Fully qualified Java EventListener class names. Each class must "
                                            + "provide a public no-argument constructor. Python listener "
                                            + "implementations are not supported.")
                            .build();

    // Execution capacity.

    public static final ConfigOption<Integer> NUM_ASYNC_THREADS =
            ConfigOption.builder("num-async-threads", Integer.class)
                    .defaultValue(Runtime.getRuntime().availableProcessors() * 2)
                    .description(
                            "Controls the thread capacity for asynchronous execution per Agent "
                                    + "operator subtask. Must be positive. Increasing this value may improve "
                                    + "throughput for concurrent external calls, at the cost of higher "
                                    + "resource usage and load on external services. Use "
                                    + "max-in-flight-input-records to limit unfinished inputs and "
                                    + "async.batch.parallelism to limit concurrent calls within a batch.")
                    .build();

    /**
     * Maximum number of input records that may be in flight concurrently on each operator subtask.
     * Every admitted record, including one queued behind another record for the same key, consumes
     * one unit of budget; at the cap, admission of further records blocks until an in-flight record
     * retires. Must be positive.
     */
    public static final ConfigOption<Integer> MAX_IN_FLIGHT_INPUT_RECORDS =
            ConfigOption.builder("max-in-flight-input-records", Integer.class)
                    .defaultValue(100)
                    .description(
                            "Maximum unfinished input records per Agent operator subtask, including "
                                    + "records queued for a busy key. Must be positive. At the limit, the "
                                    + "operator waits for an input record to finish before admitting another, "
                                    + "applying backpressure upstream.")
                    .build();

    /**
     * Experimental fallback switch for the JDK&lt;21 parallel execution engine. Only consulted for
     * pure-Java agents without coroutine support; the JDK 21 coroutine engine and plans containing
     * Python actions never use the parallel engine regardless of this value. Set to {@code false}
     * to fall back to the serial engine.
     */
    @Experimental(since = ApiVersions.V1_0_0)
    public static final ConfigOption<Boolean> PARALLEL_EXECUTION_ENABLED =
            ConfigOption.builder("parallel-execution.enabled", Boolean.class)
                    .defaultValue(true)
                    .description(
                            "Enable the parallel engine for eligible plans with only Java Actions "
                                    + "when continuation-based execution is unavailable. Setting this to "
                                    + "false selects serial execution. Ignored by the continuation engine and "
                                    + "plans containing Python Actions. On JDK 11 to 20, Java ctx.chat and "
                                    + "internal sub-agent calls need this engine, and an internal child with "
                                    + "a non-Java Action fails the job when the operator opens.")
                    .build();

    // Built-in call execution.

    public static final ConfigOption<Boolean> CHAT_ASYNC =
            ConfigOption.builder("chat.async", Boolean.class)
                    .defaultValue(true)
                    .description(
                            "Enable durable async execution for built-in Chat model calls, "
                                    + "including routing judge calls. Setting this to false selects "
                                    + "synchronous execution.")
                    .build();

    /** Whether the built-in decision-model action uses durable asynchronous execution. */
    @Experimental(since = ApiVersions.V1_0_0)
    public static final ConfigOption<Boolean> DECISION_ASYNC =
            ConfigOption.builder("decision.async", Boolean.class)
                    .defaultValue(true)
                    .description(
                            "Enable durable async execution for built-in Decision Model calls. "
                                    + "Setting this to false selects synchronous execution.")
                    .build();

    /** Whether the built-in tool-call action runs each tool via durable async execution. */
    public static final ConfigOption<Boolean> TOOL_CALL_ASYNC =
            ConfigOption.builder("tool-call.async", Boolean.class)
                    .defaultValue(true)
                    .description(
                            "Enable asynchronous tool execution in the built-in Tool Call Action. "
                                    + "With false, tool calls execute sequentially.")
                    .build();

    public static final ConfigOption<Boolean> RAG_ASYNC =
            ConfigOption.builder("rag.async", Boolean.class)
                    .defaultValue(true)
                    .description(
                            "Enable durable async execution for vector-store queries made by the "
                                    + "built-in context retrieval Action. Setting this to false selects "
                                    + "synchronous execution.")
                    .build();

    // Model retries.

    /**
     * Maximum framework retries after the initial Chat or Decision Model call, including routing
     * judge calls. Non-positive values disable retries. Model SDK retries are configured
     * separately.
     */
    public static final ConfigOption<Integer> MODEL_MAX_RETRIES =
            ConfigOption.builder("model.max-retries", Integer.class)
                    .defaultValue(0)
                    .description(
                            "Maximum retries after the initial attempt of a built-in Chat or "
                                    + "Decision Model call, including routing judge calls. Non-positive "
                                    + "values disable retries.")
                    .build();

    /**
     * Initial wait between retries controlled by {@link #MODEL_MAX_RETRIES}, doubled for each
     * subsequent retry. The interval is truncated to milliseconds. Non-positive values and values
     * below 1 ms retry without waiting.
     */
    public static final ConfigOption<Duration> MODEL_RETRY_WAIT_INTERVAL =
            ConfigOption.builder("model.retry-wait-interval", Duration.class)
                    .defaultValue(Duration.ofSeconds(1))
                    .description(
                            "Initial wait between retries controlled by model.max-retries, doubled "
                                    + "for each subsequent retry. Truncated to milliseconds. Non-positive "
                                    + "values and values below 1 ms retry without waiting.")
                    .build();

    // Async batches.

    /**
     * Maximum in-flight calls in one async batch composed with RunnerContext.gather, including
     * ordinary, durable, and built-in tool calls.
     *
     * <p>The default is {@code availableProcessors()}; values of {@code 1} or less run calls
     * serially. The shared {@link #NUM_ASYNC_THREADS} pool also limits actual concurrency. Lower
     * this per-batch limit to leave capacity for other calls on the same operator subtask.
     */
    public static final ConfigOption<Integer> ASYNC_BATCH_PARALLELISM =
            ConfigOption.builder("async.batch.parallelism", Integer.class)
                    .defaultValue(Runtime.getRuntime().availableProcessors())
                    .description(
                            "Maximum concurrent calls in a ctx.gather(...) or built-in tool-call "
                                    + "batch. Values of 1 or less run calls sequentially. Available worker "
                                    + "threads may further limit concurrency.")
                    .build();

    /**
     * Overall timeout for one {@code RunnerContext.gather} batch, with microsecond precision. A
     * non-positive duration disables the timeout. Completed results are retained; unfinished calls
     * receive timeout failures. A timeout cannot interrupt running callbacks or undo their external
     * effects.
     */
    public static final ConfigOption<Duration> ASYNC_BATCH_TIMEOUT =
            ConfigOption.builder("async.batch.timeout", Duration.class)
                    .defaultValue(Duration.ofMillis(-1))
                    .description(
                            "Overall timeout for a ctx.gather(...) batch. Zero or negative values "
                                    + "disable it. A timeout does not guarantee that running calls stop.")
                    .build();

    // Lifecycle events.

    /** Opt-in lifecycle event emitted at the beginning of each agent run. */
    @Experimental(since = ApiVersions.V1_0_0)
    public static final ConfigOption<Boolean> AGENT_RUN_BEGIN_EVENT =
            ConfigOption.builder("agent-run.begin-event", Boolean.class)
                    .defaultValue(false)
                    .description(
                            "Emit an AgentRunBeginEvent with a short-term memory value snapshot "
                                    + "before running the Actions triggered by each input. Independent of "
                                    + "memory.generate-event.")
                    .build();
}
