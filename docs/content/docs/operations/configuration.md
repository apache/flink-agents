---
title: Configuration
weight: 3
type: docs
---
<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->

## How to configure Flink Agentic Streams

Set options through `AgentsExecutionEnvironment` or the `agent` section of a
Flink YAML configuration file. Values set on the environment override values loaded
from YAML.

Environment settings apply to Agents added to that environment. YAML settings apply
to jobs that load the same file.

### Setting via the AgentsExecutionEnvironment

Use `get` and `set` with a `ConfigOption` for typed configuration.
For dynamic keys, use `get_str` and `set_str` in Python or `getString` and `setString` in Java.

{{< tabs>}}
{{< tab "python" >}}

```python
# Get Flink Agentic Streams execution environment
env = StreamExecutionEnvironment.get_execution_environment()
agents_env = AgentsExecutionEnvironment.get_execution_environment(env)

# Get configuration object from the environment
config = agents_env.get_config()

config.set(ActionStateStoreOptions.KAFKA_NUM_PARTITIONS, 128)
config.set(AgentExecutionOptions.MODEL_MAX_RETRIES, 3)
retries = config.get(AgentExecutionOptions.MODEL_MAX_RETRIES)

config.set_str("tenant_id", "tenant-a")
tenant = config.get_str("tenant_id", "default")
```

{{< /tab >}}

{{< tab "java" >}}

```java
// Get Flink Agentic Streams execution environment
AgentsExecutionEnvironment agentsEnv = AgentsExecutionEnvironment.getExecutionEnvironment(env);

// Get configuration object
Configuration config = agentsEnv.getConfig();

config.set(ActionStateStoreOptions.KAFKA_NUM_PARTITIONS, 128);
config.set(AgentExecutionOptions.EVENT_LISTENERS, List.of(MyCustomListener.class.getName()));
config.set(AgentExecutionOptions.MODEL_MAX_RETRIES, 3);
int retries = config.get(AgentExecutionOptions.MODEL_MAX_RETRIES);

config.setString("tenant_id", "tenant-a");
String tenant = config.getString("tenant_id", "default");
```

{{< /tab >}}
{{< /tabs >}}

### Setting via the Flink YAML configuration file

Flink Agentic Streams reads its settings from the same configuration file used by Flink,
with agent-specific keys prefixed by `agent.`.

#### Format

In `config.yaml`, nest Flink Agentic Streams settings under the `agent` key:

```yaml
agent:
  # Agent-specific configurations
  model.max-retries: 3
  chat:
    async: true
```

Settings can also be written as flattened keys prefixed with `agent.`:

```yaml
agent.model.max-retries: 3
agent.chat.async: true
```

Keys are expanded in file order, following Flink. If nested and flattened
entries resolve to the same option, the later entry overrides the earlier one;
neither form has a fixed priority. For example, this sets `chat.async` to `false`:

```yaml
agent:
  chat:
    async: true
agent.chat.async: false
```

Moving `agent.chat.async: false` before the `agent` block makes the final value `true`.

#### Loading Behavior

When creating an `AgentsExecutionEnvironment` for a Flink job, Flink Agentic Streams loads
the `agent` section from the configuration directory specified by `FLINK_CONF_DIR`.
Set this environment variable before creating the environment:

```bash
export FLINK_CONF_DIR="/path/to/flink/conf"
```

`FLINK_CONF_DIR` points to a directory. The configuration file is selected following Flink's rules:

- [Flink 2.x](https://nightlies.apache.org/flink/flink-docs-release-2.0/docs/deployment/config/#flink-configuration-file)
  reads only `config.yaml`; `flink-conf.yaml` is no longer supported.
- [Flink 1.20](https://nightlies.apache.org/flink/flink-docs-release-1.20/docs/deployment/config/#usage)
  prefers `flink-conf.yaml` when present, otherwise it reads `config.yaml`.

The legacy `flink-conf.yaml` supports only flattened `agent.*` keys. Use `config.yaml`
for nested settings and list-valued options such as `event-listeners`.

An unknown version, for example when PyFlink is not installed, behaves like 1.20 and tries both
files, so a missing version never breaks a job. When the directory holds neither file, creating
the environment fails with an error naming the directory.

If `FLINK_CONF_DIR` is unset, no configuration file is loaded.

Settings applied through `AgentsExecutionEnvironment.getConfig()` override values
loaded from the configuration file.

### Duration values

- Java uses `java.time.Duration`; Python uses `datetime.timedelta`.
- Text supports values with units (`30 s`), unitless milliseconds (`1000`), and ISO-8601 durations (`PT30S`).
- Supported units are `ns`, `us`/`µs`, `ms`, `s`, `min`/`m`, `h`, and `d`, with longer forms such as `seconds` and `milliseconds`. `m` means minutes.
- Values must be whole microseconds: `1000 ns` is `1 us`, while `1 ns` is rejected. Parsing does not truncate precision.
- Negative durations are valid; their meaning depends on the configuration option.

## Built-in configuration options

<span id="core-options"></span>

### Observability

See [Monitoring]({{< ref "docs/operations/monitoring" >}}) for Trace Log output and
record selection, and [Memory Observability]({{< ref "docs/development/memory/memory_events" >}})
for the agent-run begin event and custom Event listeners.

<span id="trace-log-options"></span>

| Key | Default | Type | Description |
| --- | --- | --- | --- |
| `agent-run.begin-event` | false | boolean | Emit an `AgentRunBeginEvent` with a short-term memory value snapshot before running the Actions triggered by each input. Independent of `memory.generate-event`. |
| `event-listeners` | none | `List<String>` | **Experimental.** Fully qualified Java `EventListener` class names. Each class must provide a public no-argument constructor. Python listener implementations are not supported. |
| `trace-log.base-dir` | (none) | String | Directory for Trace Log files. A nonblank value selects `FILE`, overriding `trace-log.output-type`. When unset or blank, file output uses `${java.io.tmpdir}/flink-agents`. |
| `trace-log.output-type` | `SLF4J` | LoggerType | Trace Log destination: `SLF4J` uses the Trace Log logger; `FILE` writes one file per operator subtask. See [Output]({{< ref "docs/operations/monitoring#output" >}}) for logging configuration and file locations. |
| `trace-log.pretty-print` | false | boolean | Write multiline JSON when `true`, or compact single-line JSON when `false`. Applies to both output types. |
| `trace-log.standard.max-array-elements` | 20 | int | Maximum elements retained in each attribute array at `STANDARD` level. A non-positive value disables this limit. No effect at `VERBOSE`. |
| `trace-log.standard.max-depth` | 5 | int | Nesting depth at which attribute objects are summarized at `STANDARD` level. A non-positive value disables this limit. No effect at `VERBOSE`. |
| `trace-log.standard.max-string-length` | 2000 | int | Maximum characters retained in each attribute string at `STANDARD` level. A non-positive value disables this limit. No effect at `VERBOSE`. |
| `trace-log.targets` | `[{scope: EVENT_ONLY, level: STANDARD}, {scope: {agent_run: "*"}, level: STANDARD}]` | List of objects | Select Trace Log entities and their recording levels. Each target requires `scope` and may specify `level`; see [Trace log targets](#trace-log-targets). |

#### Trace log targets

`trace-log.targets` is a list of target objects. Omitting the option records Events
and Agent Runs at `STANDARD`. An explicit list replaces this default; an empty list
records nothing.

Each target has the following fields:

- `scope` (required): `EVENT_ONLY`, `ALL`, a category selector with exactly one of
  `event`, `agent_run`, `action`, `tool`, `llm`, `parser`, or `subagent`, or a generic
  selector with `entityType` and optional `entityName`. Do not mix category and generic
  fields. A category value of `"*"`, or a generic selector without `entityName`, selects
  the whole entity type. `EVENT_ONLY` is equivalent to `{event: "*"}`.
- `level` (optional): `OFF`, `STANDARD`, or `VERBOSE`. An omitted level inherits
  from matching scopes; it does not automatically mean `STANDARD`. In YAML, quote
  `level: "OFF"` so Python does not interpret it as a boolean.

Duplicate scopes may combine an omitted level with an explicit level or repeat the
same explicit level. Conflicting explicit levels for the same scope are rejected
when logging starts. This also applies to equivalent Event type selectors.

For YAML and API examples, entity naming, and level inheritance, see
[Recording Targets]({{< ref "docs/operations/monitoring#recording-targets" >}}).

The old `event-log.*`, `eventLoggerType`, `baseLogDir`, and `prettyPrint` keys are
unsupported and rejected at startup. Use `trace-log.targets`, `trace-log.standard.*`,
and the output options above.

### Condition handling

See [Condition Evaluation Failures]({{< ref "docs/development/create-agent/actions#condition-evaluation-failures" >}})
for trigger condition examples.

| Key | Default | Type | Description |
| --- | --- | --- | --- |
| `action.trigger-condition.evaluate-failure-strategy` | `WARN_AND_SKIP` | ConditionEvaluationFailureStrategy | Behavior when evaluating a trigger condition for an Event fails. `WARN_AND_SKIP` logs a warning and treats the condition as false; `FAIL` fails the Flink task. Initialization failures are not affected. See [Condition Evaluation Failures]({{< ref "docs/development/create-agent/actions#condition-evaluation-failures" >}}). |

### Model calls, tools, and retries

See [Chat]({{< ref "docs/development/calling-llms/chat#handle-success-and-failure" >}})
and [Decision Models]({{< ref "docs/development/decision_models#event-driven-calls" >}})
for model-call outcomes and retries, and [Context Retrieval]({{< ref "docs/development/vector-search/vector_stores#built-in-events-and-actions" >}})
for vector-store queries. See [Tool Use]({{< ref "docs/development/calling-llms/tool_use#parallel-tool-calls" >}})
for tool-call batches and timeout behavior, and [Execution Metrics]({{< ref "docs/operations/monitoring#execution-metrics" >}})
for retry metrics.

| Key | Default | Type | Description |
| --- | --- | --- | --- |
| `chat.async` | true | boolean | Enable durable async execution for built-in Chat model calls, including routing judge calls. `false` selects synchronous execution. |
| `decision.async` | true | boolean | **Experimental.** Enable durable async execution for built-in Decision Model calls. `false` selects synchronous execution. |
| `model.max-retries` | 0 | int | Maximum retries after the initial attempt of a built-in Chat or Decision Model call, including routing judge calls. Non-positive values disable retries. |
| `rag.async` | true | boolean | Enable durable async execution for vector-store queries made by the built-in context retrieval Action. `false` selects synchronous execution. |
| `react-loop.budget.max-time` | none | duration | Elapsed time since loop start, including recovery downtime (e.g. `60 s`); must be a positive whole number of milliseconds. Unlimited if unset. |
| `react-loop.budget.max-tokens` | none | long | Cumulative reported input and output tokens of the loop. Must be positive. Unlimited if unset. |
| `react-loop.budget.max-turns` | none | int | Maximum turns per chat request. Must be positive. Unlimited if unset. |
| `react-loop.budget.mode` | `soft` | enum | `soft` allows one extra turn with tools disabled; `hard` returns a failed chat response. See [Loop budgets]({{< ref "docs/development/calling-llms/chat#loop-budgets" >}}). |
| `model.retry-wait-interval` | `1 s` | duration | Initial wait between retries controlled by `model.max-retries`, doubled for each subsequent retry. Truncated to milliseconds. Non-positive values and values below `1 ms` retry without waiting. |
| `tool-call.async` | true | boolean | Enable asynchronous tool execution in the built-in Tool Call Action. With `false`, tool calls execute sequentially. See [Tool Use]({{< ref "docs/development/calling-llms/tool_use#parallel-tool-calls" >}}) for batch behavior. |

These async switches select how built-in calls execute. Synchronous calls still
use durable execution; saving outcomes for recovery requires an
[Action State Store]({{< ref "docs/operations/consistency#configure-an-action-state-store" >}}).
Built-in Chat and context retrieval calls, and Java Decision Model calls through
Python, fall back to synchronous execution when the runtime cannot support their
cross-language async call. See [Execution Requirements]({{< ref "docs/development/create-agent/actions#execution-requirements" >}})
for cross-language async requirements.

The `ErrorHandlingStrategy` API and `error-handling-strategy` option have been
removed. Configure retries with `model.max-retries`; see Chat for terminal failure handling.

### Context management

See [Context Management]({{< ref "docs/development/calling-llms/context_management" >}}).

| Key | Default | Type | Description |
| --- | --- | --- | --- |
| `context-management.tool-results.max-chars` | none | int | Maximum characters sent to the model per tool result. Longer results are truncated in the middle. Must be at least `100`. |

### Runtime and async execution

See [Execution Requirements]({{< ref "docs/development/create-agent/actions#execution-requirements" >}})
for JDK, scheduling, and cross-language requirements. Batch limits also apply to
the built-in [parallel tool calls]({{< ref "docs/development/calling-llms/tool_use#parallel-tool-calls" >}}).

| Key | Default | Type | Description |
| --- | --- | --- | --- |
| `async.batch.parallelism` | os cpu count | int | Maximum concurrent calls in a `ctx.gather(...)` or built-in tool-call batch. Values of `1` or less run calls sequentially. Available worker threads may further limit concurrency. |
| `async.batch.timeout` | `-1 ms` (disabled) | duration | Overall timeout for a `ctx.gather(...)` batch. Zero or negative values disable it. A timeout does not guarantee that running calls stop. |
| `job-identifier` | none | String | Stable, non-empty job identifier used to scope Mem0 long-term memory. Keep an explicit value unchanged across restores. If unset, the initial Flink JobID is stored in operator state and reused when restoring a checkpoint or savepoint. |
| `max-in-flight-input-records` | 100 | int | Maximum unfinished input records per Agent operator subtask, including records queued for a busy key. Must be positive. At the limit, the operator waits for an input record to finish before admitting another, applying backpressure upstream. See [Execution Requirements]({{< ref "docs/development/create-agent/actions#execution-requirements" >}}). |
| `num-async-threads` | os cpu count * 2 | int | Controls the thread capacity for asynchronous execution per Agent operator subtask. Must be positive. Increasing this value may improve throughput for concurrent external calls, at the cost of higher resource usage and load on external services. Use `max-in-flight-input-records` to limit unfinished inputs and `async.batch.parallelism` to limit concurrent calls within a batch. |
| `parallel-execution.enabled` | true | boolean | **Experimental.** Enable the parallel engine for eligible plans with only Java Actions when continuation-based execution is unavailable. `false` selects serial execution. Ignored by the continuation engine and plans containing Python Actions. On JDK 11–20, Java `ctx.chat` and internal sub-agent calls need this engine, and an internal child with a non-Java Action fails the job when the operator opens. See [Execution Requirements]({{< ref "docs/development/create-agent/actions#execution-requirements" >}}) for JDK and Python Resource requirements. |

### Skills

Use these options to limit the download size and extracted contents of skill ZIP
archives. ZIP archives can be loaded from URLs, local files, Java classpath resources,
or Python packages. See [Skill Sources]({{< ref "docs/development/calling-llms/skills#skill-sources" >}})
for supported sources and usage.

Each limit applies to one archive. Loading fails if any limit is exceeded. All values
must be positive; limits cannot be disabled. Increase the relevant limit if your
skills require larger archives.

| Key | Default | Type | Description |
| --- | --- | --- | --- |
| `skill.max-archive-entries` | 1000 | int | Maximum number of entries in one skill archive, including directory entries. |
| `skill.max-uncompressed-entry-bytes` | 67108864 (64 MiB) | long | Maximum uncompressed size of a single archive entry. |
| `skill.max-uncompressed-total-bytes` | 268435456 (256 MiB) | long | Maximum combined uncompressed size of all entries in one archive. |
| `skill.max-download-bytes` | 67108864 (64 MiB) | long | Maximum bytes downloaded for one skill archive over HTTP(S). |

### Memory

#### Memory events {#memory-event-options}

Memory event configuration is **experimental**.

An explicitly configured operation-specific switch overrides `memory.generate-event`.
If neither is set, the effective default below applies. See
[Memory Observability]({{< ref "docs/development/memory/memory_events" >}}) for event
payloads and subscription examples. The independent `agent-run.begin-event` switch
is listed under [Observability](#observability).

| Key | Raw default | Effective default | Type | Description |
| --- | --- | --- | --- | --- |
| `memory.generate-event` | unset | per-operation defaults | boolean | Fallback value for operation-specific memory-event switches that are unset. |
| `memory.generate-event.long-term-get` | unset | on | boolean | Emit Events describing long-term memory reads. |
| `memory.generate-event.long-term-search` | unset | on | boolean | Emit Events describing long-term memory searches. |
| `memory.generate-event.long-term-update` | unset | on | boolean | Emit Events describing long-term memory additions, updates, deletions, and memory-set deletion. |
| `memory.generate-event.sensory-read` | unset | off | boolean | Emit Events describing sensory memory reads. |
| `memory.generate-event.sensory-write` | unset | on | boolean | Emit Events describing sensory memory writes. |
| `memory.generate-event.short-term-read` | unset | off | boolean | Emit Events describing short-term memory reads. |
| `memory.generate-event.short-term-write` | unset | on | boolean | Emit Events describing short-term memory writes. |

#### Short-term memory TTL

See [Short-Term Memory TTL]({{< ref "docs/development/memory/sensory_and_short_term_memory#short-term-memory-2" >}})
for TTL behavior and setup examples.

| Key | Default | Type | Description |
| --- | --- | --- | --- |
| `short-term-memory.state-ttl` | `0 ms` | duration | Short-term memory TTL. Non-positive values disable expiration. Positive values must be at least `1 ms` and are truncated to milliseconds. |
| `short-term-memory.state-ttl.update-type` | `ON_READ_AND_WRITE` | TtlUpdate (Java) / ShortTermMemoryTtlUpdate (Python) | When TTL is enabled, refresh expiration on creation and writes (`ON_CREATE_AND_WRITE`), or also on reads (`ON_READ_AND_WRITE`). |
| `short-term-memory.state-ttl.visibility` | `NEVER_RETURN_EXPIRED` | TtlVisibility (Java) / ShortTermMemoryTtlVisibility (Python) | When TTL is enabled, never return expired state (`NEVER_RETURN_EXPIRED`), or allow it until cleanup (`RETURN_EXPIRED_IF_NOT_CLEANED_UP`). |

### Action consistency

<span id="action-state-store"></span>

For consistency modes, setup examples, and recovery behavior, see
[Consistency]({{< ref "docs/operations/consistency" >}}).

#### Common

| Key                          | Default          | Type    | Description                                                                              |
|------------------------------|------------------|---------|------------------------------------------------------------------------------------------|
| `action-state-store.backend` | (none) | String | Action State Store backend: `"kafka"` or `"fluss"` (case-insensitive). When unset, no external Action State Store is enabled. An unknown backend fails initialization. |

#### Kafka-based Action State Store

Dedicate one topic to each logical Agent operator, shared by that operator's
subtasks. Separate operators in the same job need separate topics.

The store creates the configured topic if it does not exist, and reuses an existing
topic without changing its settings. The partition-count and replication-factor
options apply only when creating a topic.

The Kafka Action State Store, its cleanup coordinator, and the cleanup tool accept
Kafka client properties through the map-valued option
`action-state-store.kafka.properties`. Each entry is passed to every Kafka client
they create, so settings such as `security.protocol`, `sasl.mechanism`, and
`sasl.jaas.config` work for SASL/SSL clusters. Values are passed as strings.
`action-state-store.kafka.bootstrap-servers` takes precedence over an entry named
`bootstrap.servers`, and settings managed by the store itself (serializers,
partitioning, producer acks, and consumer group and offset handling) cannot be
overridden.

```yaml
agent:
  action-state-store:
    backend: kafka
    kafka:
      topic: my-topic
      properties:
        security.protocol: SASL_SSL
        sasl.mechanism: PLAIN
        sasl.jaas.config: >-
          org.apache.kafka.common.security.plain.PlainLoginModule required
          username="app" password="secret";
```

Flattened keys under the same prefix, such as
`action-state-store.kafka.properties.security.protocol`, are also accepted.

| Key                                 | Default                  | Type    | Description                                                                 |
|-------------------------------------|--------------------------|---------|-----------------------------------------------------------------------------|
| `action-state-store.kafka.cleanup-control-topic` | (none) | String | Separate topic containing committed checkpoint-aligned cleanup boundaries. When configured, recovery rejects points requiring data below the boundary. Mutually exclusive with `action-state-store.kafka.tombstone-enabled=true`. See [Checkpoint-aligned Kafka cleanup]({{< ref "docs/operations/consistency#checkpoint-aligned-kafka-cleanup" >}}) for prerequisites and procedure. |
| `action-state-store.kafka.tombstone-enabled` | false | Boolean | Write deletion markers for execution records covered by completed checkpoints. Enabling this may cause completed Actions to run again when restoring older checkpoints or savepoints. Mutually exclusive with `action-state-store.kafka.cleanup-control-topic`. See [Kafka retention and cleanup]({{< ref "docs/operations/consistency#kafka-retention-and-cleanup" >}}) for the recovery trade-off. |
| `action-state-store.kafka.topic` | (none) | String | Topic storing Action state. Required when `action-state-store.backend` is `kafka`. |
| `action-state-store.kafka.num-partitions` | 64 | Integer | Partition count for a new Kafka data topic. Use `-1` for the broker default or a positive integer. Does not change an existing topic. |
| `action-state-store.kafka.replication-factor` | 1 | Integer | Replication factor for a new data topic. Use `-1` for the broker default or `1` to `32767`. Creating a cleanup control topic requires a positive value. Does not change an existing topic. |
| `action-state-store.kafka.bootstrap-servers` | "localhost:9092" | String | Bootstrap servers for the Kafka Action State Store. |
| `action-state-store.kafka.properties` | `{}` | Map<String, String> | Kafka client properties passed to the Kafka Action State Store and cleanup clients. Use for SASL/SSL settings. Store-managed settings take precedence. |

##### Changes to an existing Kafka store

When reusing checkpoints or savepoints with this store:

- Keep the original topic and partition count. Increasing the partition count
  prevents recovery from existing snapshots and causes checkpoints of the running
  job to fail. Do not delete and recreate the topic or switch to a replacement,
  even if it has the same name and partition count.
- Retention changes and manual deletion must preserve the records needed by every
  recovery point you intend to retain. See
  [Kafka retention and cleanup]({{< ref "docs/operations/consistency" >}}#kafka-retention-and-cleanup).

#### Fluss-based Action State Store

Dedicate one table to each logical Agent operator, shared by that operator's
subtasks. Separate operators in the same job need separate tables.

The store creates the configured database and append-only log table if they do not
exist, and reuses an existing table. The bucket-count option applies only when
creating a table. SASL options apply when `action-state-store.fluss.security-protocol` is `SASL`; they
are ignored for `PLAINTEXT`.

| Key                          | Default          | Type    | Description                                                                              |
|------------------------------|------------------|---------|------------------------------------------------------------------------------------------|
| `action-state-store.fluss.database` | "flink_agents" | String | Database containing the Action State Store table. |
| `action-state-store.fluss.table` | (none) | String | Append-only log table storing Action state. Required when `action-state-store.backend` is `fluss`. |
| `action-state-store.fluss.num-buckets` | 64 | Integer | Positive number of buckets when creating the table. Does not change an existing table. |
| `action-state-store.fluss.bootstrap-servers` | "localhost:9123" | String | Bootstrap servers for the Fluss Action State Store. |
| `action-state-store.fluss.sasl.jaas-config` | (none) | String | JAAS configuration for Fluss SASL authentication. Takes precedence over `action-state-store.fluss.sasl.username` and `action-state-store.fluss.sasl.password`. |
| `action-state-store.fluss.sasl.mechanism` | "PLAIN" | String | SASL mechanism used when `action-state-store.fluss.security-protocol` is `SASL`. Use `PLAIN` for SASL/PLAIN authentication. |
| `action-state-store.fluss.sasl.password` | (none) | String | Password for SASL/PLAIN authentication. Set together with `action-state-store.fluss.sasl.username` when `action-state-store.fluss.sasl.jaas-config` is unset. |
| `action-state-store.fluss.sasl.username` | (none) | String | Username for SASL/PLAIN authentication. Set together with `action-state-store.fluss.sasl.password` when `action-state-store.fluss.sasl.jaas-config` is unset. |
| `action-state-store.fluss.security-protocol` | "PLAINTEXT" | String | Fluss client authentication protocol: `PLAINTEXT` (no authentication) or `SASL` (SASL/PLAIN authentication), case-insensitive. |

##### Changes to an existing Fluss store

When reusing checkpoints or savepoints with this store:

- Keep the original cluster, database, table, and bucket layout. Do not change the
  bucket count, recreate the table, or switch to a replacement table. A replacement
  with the same name and bucket count may not be detected during recovery.
- Preserve the append-only log table type and the schema used by Flink Agentic Streams,
  including column types and order.
- Log retention changes and manual truncation must preserve the records needed
  by every recovery point you intend to retain. See
  [Fluss retention]({{< ref "docs/operations/consistency" >}}#fluss-retention).
