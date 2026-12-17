################################################################################
#  Licensed to the Apache Software Foundation (ASF) under one
#  or more contributor license agreements.  See the NOTICE file
#  distributed with this work for additional information
#  regarding copyright ownership.  The ASF licenses this file
#  to you under the Apache License, Version 2.0 (the
#  "License"); you may not use this file except in compliance
#  with the License.  You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#  distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
# limitations under the License.
#################################################################################
import os
from datetime import timedelta
from enum import Enum
from typing import Annotated

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.configuration import ConfigOption, NumericRange
from flink_agents.api.react_loop_budget import BudgetMode
from flink_agents.api.stability import Experimental, experimental, stable
from flink_agents.api.trace_log import TraceLogLevel as TraceLogLevel
from flink_agents.api.trace_log import TraceLogScope as TraceLogScope
from flink_agents.api.trace_log import TraceLogTarget


class LoggerType(Enum):
    """Built-in trace log output types.

    Mirrors the Java ``LoggerType`` enum so Python users can configure the
    output via ``TraceLogOptions.OUTPUT_TYPE`` without using
    raw strings.
    """

    SLF4J = "slf4j"
    FILE = "file"

    @classmethod
    def _missing_(cls, value: object) -> "LoggerType | None":
        """Accept case-insensitive configuration values, matching Java."""
        if isinstance(value, str):
            for member in cls:
                if member.value.casefold() == value.casefold():
                    return member
        return None


class ConditionEvaluationFailureStrategy(Enum):
    """Behavior when evaluating an action trigger condition fails.

    Mirrors Java ``AgentExecutionOptions.ConditionEvaluationFailureStrategy``.
    """

    WARN_AND_SKIP = "WARN_AND_SKIP"
    FAIL = "FAIL"


class ActionStateStoreOptions:
    """External action state store configuration."""

    BACKEND = ConfigOption(
        key="action-state-store.backend",
        config_type=str,
        default=None,
        description=(
            "Action State Store backend. Use kafka or fluss (case-insensitive). "
            "When unset, no external Action State Store is enabled. An unknown "
            "backend fails initialization."
        ),
    )

    KAFKA_BOOTSTRAP_SERVERS = ConfigOption(
        key="action-state-store.kafka.bootstrap-servers",
        config_type=str,
        default="localhost:9092",
        description="Bootstrap servers for the Kafka Action State Store.",
    )

    KAFKA_TOPIC = ConfigOption(
        key="action-state-store.kafka.topic",
        config_type=str,
        default=None,
        description=(
            "Topic storing Action state. Required when action-state-store.backend is "
            "kafka."
        ),
    )

    KAFKA_NUM_PARTITIONS = ConfigOption(
        key="action-state-store.kafka.num-partitions",
        config_type=int,
        default=64,
        description=(
            "Partition count for a new Kafka data topic. Use -1 for the broker "
            "default or a positive integer. Does not change an existing topic."
        ),
    )

    KAFKA_REPLICATION_FACTOR = ConfigOption(
        key="action-state-store.kafka.replication-factor",
        config_type=int,
        default=1,
        description=(
            "Replication factor for a new data topic. Use -1 for the broker "
            "default or 1 to 32767. Creating a cleanup control topic requires a "
            "positive value. Does not change an existing topic."
        ),
    )

    KAFKA_TOMBSTONE_ENABLED = ConfigOption(
        key="action-state-store.kafka.tombstone-enabled",
        config_type=bool,
        default=False,
        description=(
            "Write deletion markers for execution records covered by completed "
            "checkpoints. Enabling this may cause completed Actions to run again "
            "when restoring older checkpoints or savepoints. Mutually exclusive "
            "with action-state-store.kafka.cleanup-control-topic."
        ),
    )

    KAFKA_CLEANUP_CONTROL_TOPIC = ConfigOption(
        key="action-state-store.kafka.cleanup-control-topic",
        config_type=str,
        default=None,
        description=(
            "Separate topic containing committed checkpoint-aligned cleanup "
            "boundaries. When configured, recovery rejects points requiring data "
            "below the boundary. Mutually exclusive with "
            "action-state-store.kafka.tombstone-enabled=true. Use a compacted "
            "topic with one partition, distinct from the data topic."
        ),
    )

    FLUSS_BOOTSTRAP_SERVERS = ConfigOption(
        key="action-state-store.fluss.bootstrap-servers",
        config_type=str,
        default="localhost:9123",
        description="Bootstrap servers for the Fluss Action State Store.",
    )

    FLUSS_DATABASE = ConfigOption(
        key="action-state-store.fluss.database",
        config_type=str,
        default="flink_agents",
        description="Database containing the Action State Store table.",
    )

    FLUSS_TABLE = ConfigOption(
        key="action-state-store.fluss.table",
        config_type=str,
        default=None,
        description=(
            "Append-only log table storing Action state. Required when "
            "action-state-store.backend is fluss."
        ),
    )

    FLUSS_NUM_BUCKETS = ConfigOption(
        key="action-state-store.fluss.num-buckets",
        config_type=int,
        default=64,
        description=(
            "Positive number of buckets when creating the table. Does not change "
            "an existing table."
        ),
        constraint=NumericRange.at_least(1),
    )

    FLUSS_SECURITY_PROTOCOL = ConfigOption(
        key="action-state-store.fluss.security-protocol",
        config_type=str,
        default="PLAINTEXT",
        description=(
            "Fluss client authentication protocol: PLAINTEXT (no authentication) or SASL "
            "(SASL/PLAIN authentication), case-insensitive."
        ),
    )

    FLUSS_SASL_MECHANISM = ConfigOption(
        key="action-state-store.fluss.sasl.mechanism",
        config_type=str,
        default="PLAIN",
        description=(
            "SASL mechanism used when action-state-store.fluss.security-protocol is SASL. "
            "Use PLAIN for SASL/PLAIN authentication."
        ),
    )

    FLUSS_SASL_JAAS_CONFIG = ConfigOption(
        key="action-state-store.fluss.sasl.jaas-config",
        config_type=str,
        default=None,
        description=(
            "JAAS configuration for Fluss SASL authentication. Takes precedence over "
            "action-state-store.fluss.sasl.username and "
            "action-state-store.fluss.sasl.password."
        ),
    )

    FLUSS_SASL_USERNAME = ConfigOption(
        key="action-state-store.fluss.sasl.username",
        config_type=str,
        default=None,
        description=(
            "Username for SASL/PLAIN authentication. Set together with "
            "action-state-store.fluss.sasl.password when "
            "action-state-store.fluss.sasl.jaas-config is unset."
        ),
    )

    FLUSS_SASL_PASSWORD = ConfigOption(
        key="action-state-store.fluss.sasl.password",
        config_type=str,
        default=None,
        description=(
            "Password for SASL/PLAIN authentication. Set together with "
            "action-state-store.fluss.sasl.username when "
            "action-state-store.fluss.sasl.jaas-config is unset."
        ),
    )


class TraceLogOptions:
    """Trace log output, target selection and attribute limits."""

    OUTPUT_TYPE = ConfigOption(
        key="trace-log.output-type",
        config_type=LoggerType,
        default=LoggerType.SLF4J,
        description=(
            "Trace Log destination. SLF4J uses the Trace Log logger. FILE writes "
            "one file per operator subtask. A nonblank trace-log.base-dir selects "
            "FILE."
        ),
    )

    BASE_DIR = ConfigOption(
        key="trace-log.base-dir",
        config_type=str,
        default=None,
        description=(
            "Directory for Trace Log files. A nonblank value selects FILE, "
            "overriding trace-log.output-type. When unset or blank, file output uses "
            "${java.io.tmpdir}/flink-agents."
        ),
    )

    PRETTY_PRINT = ConfigOption(
        key="trace-log.pretty-print",
        config_type=bool,
        default=False,
        description=(
            "Write multiline JSON when true, or compact single-line JSON when false. "
            "Applies to both output types."
        ),
    )

    TARGETS = ConfigOption(
        key="trace-log.targets",
        config_type=list,
        default=[TraceLogTarget.events(TraceLogLevel.STANDARD)],
        description=(
            "Select Trace Log entities and their recording levels. Each target "
            "requires scope and may specify level. Defaults to events at STANDARD "
            "level. An explicit list replaces the default. An empty list disables "
            "recording."
        ),
    )

    MAX_STRING_LENGTH = ConfigOption(
        key="trace-log.standard.max-string-length",
        config_type=int,
        default=2000,
        description=(
            "Maximum characters retained in each attribute string at STANDARD level. A "
            "non-positive value disables this limit. No effect at VERBOSE."
        ),
    )

    MAX_ARRAY_ELEMENTS = ConfigOption(
        key="trace-log.standard.max-array-elements",
        config_type=int,
        default=20,
        description=(
            "Maximum elements retained in each attribute array at STANDARD level. A "
            "non-positive value disables this limit. No effect at VERBOSE."
        ),
    )

    MAX_DEPTH = ConfigOption(
        key="trace-log.standard.max-depth",
        config_type=int,
        default=5,
        description=(
            "Nesting depth at which attribute objects are summarized at STANDARD level. A "
            "non-positive value disables this limit. No effect at VERBOSE."
        ),
    )


class MemoryEventOptions:
    """Memory observation events. An operation setting overrides the master switch."""

    MEMORY_GENERATE_EVENT = ConfigOption(
        key="memory.generate-event",
        config_type=bool,
        default=None,
        description=(
            "Fallback value for operation-specific memory-event switches that are unset."
        ),
    )

    SHORT_TERM_WRITE = ConfigOption(
        key="memory.generate-event.short-term-write",
        config_type=bool,
        default=None,
        description=(
            "Emit Events describing short-term memory writes. Overrides "
            "memory.generate-event. If both are unset, defaults to on."
        ),
    )

    SHORT_TERM_READ = ConfigOption(
        key="memory.generate-event.short-term-read",
        config_type=bool,
        default=None,
        description=(
            "Emit Events describing short-term memory reads. Overrides "
            "memory.generate-event. If both are unset, defaults to off."
        ),
    )

    SENSORY_WRITE = ConfigOption(
        key="memory.generate-event.sensory-write",
        config_type=bool,
        default=None,
        description=(
            "Emit Events describing sensory memory writes. Overrides "
            "memory.generate-event. If both are unset, defaults to on."
        ),
    )

    SENSORY_READ = ConfigOption(
        key="memory.generate-event.sensory-read",
        config_type=bool,
        default=None,
        description=(
            "Emit Events describing sensory memory reads. Overrides "
            "memory.generate-event. If both are unset, defaults to off."
        ),
    )

    LONG_TERM_UPDATE = ConfigOption(
        key="memory.generate-event.long-term-update",
        config_type=bool,
        default=None,
        description=(
            "Emit Events describing long-term memory additions, updates, deletions, and "
            "memory-set deletion. Overrides memory.generate-event. If both are unset, "
            "defaults to on."
        ),
    )

    LONG_TERM_GET = ConfigOption(
        key="memory.generate-event.long-term-get",
        config_type=bool,
        default=None,
        description=(
            "Emit Events describing long-term memory reads. Overrides "
            "memory.generate-event. If both are unset, defaults to on."
        ),
    )

    LONG_TERM_SEARCH = ConfigOption(
        key="memory.generate-event.long-term-search",
        config_type=bool,
        default=None,
        description=(
            "Emit Events describing long-term memory searches. Overrides "
            "memory.generate-event. If both are unset, defaults to on."
        ),
    )


@stable(since=V1_0_0)
class AgentExecutionOptions:
    """Execution options for Flink Agents."""

    CONDITION_EVALUATION_FAILURE_STRATEGY = ConfigOption(
        key="action.trigger-condition.evaluate-failure-strategy",
        config_type=ConditionEvaluationFailureStrategy,
        default=ConditionEvaluationFailureStrategy.WARN_AND_SKIP,
        description=(
            "Behavior when evaluating a trigger condition for an Event fails. "
            "WARN_AND_SKIP logs a warning and treats the condition as false. FAIL "
            "fails the Flink task. Initialization failures are not affected."
        ),
    )

    JOB_IDENTIFIER = ConfigOption(
        key="job-identifier",
        config_type=str,
        default=None,
        description=(
            "Stable job identifier used to scope Mem0 long-term memory. Keep an "
            "explicit value unchanged across restores. If unset, the initial "
            "Flink JobID is stored in operator state and reused when restoring a "
            "checkpoint or savepoint."
        ),
    )

    EVENT_LISTENERS = ConfigOption(
        key="event-listeners",
        config_type=list,
        default=None,
        description=(
            "Fully qualified Java EventListener class names. Each class must "
            "provide a public no-argument constructor. Python listener "
            "implementations are not supported."
        ),
    )

    # Execution capacity.

    NUM_ASYNC_THREADS = ConfigOption(
        key="num-async-threads",
        config_type=int,
        default=os.cpu_count() * 2,
    )

    # Maximum number of input records that may be in flight concurrently on
    # each operator subtask, including records queued behind another record
    # for the same key. Must be positive. At the cap, admission waits until an
    # in-flight record retires.
    MAX_IN_FLIGHT_INPUT_RECORDS = ConfigOption(
        key="max-in-flight-input-records",
        config_type=int,
        default=100,
    )

    # Experimental fallback switch for the Java JDK<21 parallel execution engine.
    # Only consulted for pure-Java agents without coroutine support; plans
    # containing Python actions never use the parallel engine regardless of
    # this value.
    PARALLEL_EXECUTION_ENABLED: Annotated[
        ConfigOption[bool], Experimental(since=V1_0_0)
    ] = ConfigOption(
        key="parallel-execution.enabled",
        config_type=bool,
        default=True,
    )

    # Built-in call execution.

    CHAT_ASYNC = ConfigOption(
        key="chat.async",
        config_type=bool,
        default=True,
    )

    DECISION_ASYNC = ConfigOption(
        key="decision.async",
        config_type=bool,
        default=True,
    )

    TOOL_CALL_ASYNC = ConfigOption(
        key="tool-call.async",
        config_type=bool,
        default=True,
    )

    RAG_ASYNC = ConfigOption(
        key="rag.async",
        config_type=bool,
        default=True,
    )

    # Model retries.

    # Maximum framework retries after the initial Chat or Decision Model call,
    # including routing judge calls. Non-positive values disable retries.
    # Model SDK retries are configured separately.
    MODEL_MAX_RETRIES = ConfigOption(
        key="model.max-retries",
        config_type=int,
        default=0,
    )

    # Initial retry wait, doubled for each subsequent retry. Truncated to
    # milliseconds; non-positive values and values below 1 ms do not wait.
    MODEL_RETRY_WAIT_INTERVAL = ConfigOption(
        key="model.retry-wait-interval",
        config_type=timedelta,
        default=timedelta(seconds=1),
    )

    # Async batches.

    # Maximum in-flight calls per ctx.gather batch, including ordinary, durable,
    # and built-in tool calls. The shared num-async-threads pool also limits actual
    # concurrency. Values of 1 or less run calls serially. Lower this limit to
    # leave capacity for other calls on the subtask.
    ASYNC_BATCH_PARALLELISM = ConfigOption(
        key="async.batch.parallelism",
        config_type=int,
        default=os.cpu_count() or 1,
    )

    # Overall timeout for one ctx.gather batch, with microsecond precision.
    # Non-positive values disable it. Completed results are retained; unfinished
    # calls receive timeout failures. Running callbacks cannot be interrupted
    # and their external effects cannot be undone.
    ASYNC_BATCH_TIMEOUT = ConfigOption(
        key="async.batch.timeout",
        config_type=timedelta,
        default=timedelta(milliseconds=-1),
    )

    # Lifecycle events.

    AGENT_RUN_BEGIN_EVENT: Annotated[ConfigOption[bool], Experimental(since=V1_0_0)] = (
        ConfigOption(key="agent-run.begin-event", config_type=bool, default=False)
    )


@experimental(since=V1_0_0)
class ReActLoopBudgetOptions:
    """Job-level defaults for per-chat loop budgets."""

    LOOP_MAX_TURNS = ConfigOption(
        key="react-loop.budget.max-turns",
        config_type=int,
        default=None,
    )

    LOOP_MAX_TOKENS = ConfigOption(
        key="react-loop.budget.max-tokens",
        config_type=int,
        default=None,
    )

    LOOP_MAX_TIME = ConfigOption(
        key="react-loop.budget.max-time",
        config_type=timedelta,
        default=None,
    )

    LOOP_BUDGET_MODE = ConfigOption(
        key="react-loop.budget.mode",
        config_type=BudgetMode,
        default=BudgetMode.SOFT,
    )
