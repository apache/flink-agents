---
title: Consistency
weight: 2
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

When a Flink job recovers from a checkpoint, it restores its state and replays the
input received since that checkpoint. An Agent may therefore call a model, invoke
a tool, or update an external system again. The consistency mode you choose
determines what state must remain available for recovery and which work can be
reused.

## Choose a consistency mode

With exactly-once checkpointing and the required source and sink guarantees,
each input affects the job's state and output once, even if recovery processes it
again. Flink Agentic Streams calls this **exactly-once output consistency**.

Checkpoint recovery may still rerun Actions and external calls, so you can add an
external Action State Store to reuse saved Action completions and durable call
outcomes. Flink Agentic Streams calls this **exactly-once action consistency**.

| Configuration | Behavior after a failure | Requirements and trade-offs |
| --- | --- | --- |
| No checkpointing | The job restarts from the source's configured starting positions without restoring Agent state or progress from a checkpoint. | Suitable when the application can accept lost progress or repeated work. |
| Flink checkpointing | Flink restores checkpointed state and replays subsequent input. Actions and external calls may repeat, and models or queries may return different results. | Enable exactly-once checkpointing with durable checkpoint storage and the required source and sink guarantees. External calls must tolerate repetition. |
| Flink checkpointing + Action State Store | Recovery replays saved completions without rerunning Action bodies. Unfinished Actions may run again, reusing saved durable call outcomes. | Add a Kafka or Fluss Action State Store. Saving Action completions and durable call outcomes requires synchronous backend writes. Retain both checkpoints and the backend records needed for recovery. |

## Required setup

Enable exactly-once checkpointing for the Flink or PyFlink job, and use source
and sink connectors with the required
[fault tolerance guarantees](https://nightlies.apache.org/flink/flink-docs-release-1.20/docs/connectors/datastream/guarantees/).
Follow Flink's [checkpointing guide](https://nightlies.apache.org/flink/flink-docs-release-1.20/docs/dev/datastream/fault-tolerance/checkpointing/)
for configuration and checkpoint storage, and
[checkpoint recovery guide](https://nightlies.apache.org/flink/flink-docs-release-1.20/docs/ops/state/checkpoints/#resuming-from-a-retained-checkpoint)
for restore procedures. Use the Flink documentation for the version you deploy.

### Configure an Action State Store

Before building the Agent pipeline, configure Kafka or Fluss as the Action State
Store backend. Each logical Agent operator needs its **own Kafka topic or Fluss
table**, shared only by that operator's subtasks.

The Python and Java examples below use `agents_env` and `agentsEnv`, respectively,
created as described in [Integrate with Flink]({{< ref "docs/development/integrate_with_flink" >}}).
The YAML examples show the same settings in the `agent:` section of the job's
Flink configuration.

#### Kafka

Set the backend to `kafka` and provide the broker address and a dedicated topic:

{{< tabs "Kafka Action State Store" >}}
{{< tab "Python" >}}
```python
from flink_agentic_streams.api.core_options import ActionStateStoreOptions

config = agents_env.get_config()
config.set(ActionStateStoreOptions.BACKEND, "kafka")
config.set(ActionStateStoreOptions.KAFKA_BOOTSTRAP_SERVERS, "kafka:9092")
config.set(ActionStateStoreOptions.KAFKA_TOPIC, "orders-agent-action-state")
```
{{< /tab >}}
{{< tab "Java" >}}
```java
import org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions;
import org.apache.flink.agenticstreams.api.configuration.Configuration;

Configuration config = agentsEnv.getConfig();
config.set(ActionStateStoreOptions.BACKEND, "kafka");
config.set(ActionStateStoreOptions.KAFKA_BOOTSTRAP_SERVERS, "kafka:9092");
config.set(ActionStateStoreOptions.KAFKA_TOPIC, "orders-agent-action-state");
```
{{< /tab >}}
{{< tab "YAML" >}}
```yaml
agent:
  action-state-store.backend: kafka
  action-state-store.kafka.bootstrap-servers: "kafka:9092"
  action-state-store.kafka.topic: orders-agent-action-state
```
{{< /tab >}}
{{< /tabs >}}

If the topic does not exist, the store creates it with 64 partitions and a
replication factor of 1 by default. Otherwise, it reuses the existing topic without
changing its settings.
For retention requirements and cleanup options, see
[Kafka retention and cleanup](#kafka-retention-and-cleanup).

The Flink Agentic Streams distribution JARs (`flink-agentic-streams-dist`)
relocate the bundled `org.apache.kafka` classes under
`org.apache.flink.agenticstreams.shaded.org.apache.kafka` to prevent classpath
conflicts with user jobs:

- **Bundle your own `kafka-clients` for connectors:** If your Flink job uses
  Flink's Kafka connector or other Kafka client code, include `kafka-clients` in
  your job JAR (or provide it on the classpath) instead of relying on the
  distribution JAR.
- **Relocated class names in Kafka client properties:** When passing
  `org.apache.kafka.*` class names in Kafka client properties (such as a login
  module in `sasl.jaas.config`) while running with the distribution JARs, use the
  relocated prefix `org.apache.flink.agenticstreams.shaded.org.apache.kafka`
  (for example,
  `org.apache.flink.agenticstreams.shaded.org.apache.kafka.common.security.plain.PlainLoginModule`),
  unless your job JAR already provides the unrelocated class on the classpath.

#### Fluss

Set the backend to `fluss` and provide the server address and a dedicated table:

{{< tabs "Fluss Action State Store" >}}
{{< tab "Python" >}}
```python
from flink_agentic_streams.api.core_options import ActionStateStoreOptions

config = agents_env.get_config()
config.set(ActionStateStoreOptions.BACKEND, "fluss")
config.set(ActionStateStoreOptions.FLUSS_BOOTSTRAP_SERVERS, "fluss:9123")
config.set(ActionStateStoreOptions.FLUSS_DATABASE, "flink_agents")
config.set(ActionStateStoreOptions.FLUSS_TABLE, "orders_agent_action_state")
```
{{< /tab >}}
{{< tab "Java" >}}
```java
import org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions;
import org.apache.flink.agenticstreams.api.configuration.Configuration;

Configuration config = agentsEnv.getConfig();
config.set(ActionStateStoreOptions.BACKEND, "fluss");
config.set(ActionStateStoreOptions.FLUSS_BOOTSTRAP_SERVERS, "fluss:9123");
config.set(ActionStateStoreOptions.FLUSS_DATABASE, "flink_agents");
config.set(ActionStateStoreOptions.FLUSS_TABLE, "orders_agent_action_state");
```
{{< /tab >}}
{{< tab "YAML" >}}
```yaml
agent:
  action-state-store.backend: fluss
  action-state-store.fluss.bootstrap-servers: "fluss:9123"
  action-state-store.fluss.database: flink_agents
  action-state-store.fluss.table: orders_agent_action_state
```
{{< /tab >}}
{{< /tabs >}}

The store creates the database and append-only log table if needed. By default,
it uses the `flink_agents` database and creates new tables with 64 buckets.

The store does not set log retention when creating a table, so configure retention
to preserve the records required by your recovery points. If the cluster requires
authentication, configure the Fluss authentication options as well. See
[Configuration]({{< ref "docs/operations/configuration" >}}) for these settings,
option defaults, and configuration loading and precedence.

## Recovery guarantees and user responsibilities

### Recovery flow

When restoring a checkpoint or savepoint with its corresponding Action State
Store, Flink Agentic Streams handles each Action as follows:

1. **Check for a saved Action completion.** If one is available, Flink Agentic Streams
   replays its saved Sensory/Short-Term Memory updates and output Events without
   running the Action body again. The replayed Events keep their original Event
   IDs.
2. **Rerun an unfinished Action.** If no completion is found, Flink Agentic Streams runs the
   Action body again. Ordinary calls may therefore repeat, but the framework
   checks each durable call for a matching record before executing it:

   - **Saved success or failure:** replay the saved outcome without calling the
     function again.
   - **Recorded in-flight call:** run its reconciler if one is configured.
     Otherwise, execute the function again.
   - **No matching record:** execute the function normally.

### Conditions for reusing saved records

To match saved records to the correct work, replay must preserve the following:

- **Preserve input order for each key.** Recovery must receive each key's inputs
  in the same order as the original execution. `keyBy` alone does not guarantee
  this: Flink preserves order only between each pair of upstream and downstream
  subtasks, and sources do not guarantee order across partitions. Inputs for one
  key from different source partitions or upstream subtasks can therefore arrive
  in a different order after a failure. From the first input that arrives out of
  its original order, saved completions are not reused and Actions run again. To
  avoid this, keep all inputs for a key in one source partition, and do not
  redistribute or reorder them before `keyBy`.
- **For custom Actions, keep the durable call sequence stable.** An unfinished
  Action must reach the same durable calls in the same order, with the same inputs.
  See [Durable Execution]({{< ref "docs/development/create-agent/actions#durable-execution" >}})
  for call identity, serialization, and Action-context requirements.
- **Keep keys and Action names stable.** Reuse the original key types and
  serializer configuration, and ensure custom key serializers produce
  deterministic bytes. Changing key serialization or renaming an Action can
  prevent recovery from finding its saved completion.
- **Keep saved values usable.** The application must still be able to read and use
  stored Events, Memory updates, and durable call outcomes, since recovery may
  replay them without running the code that produced them.

### When saved records cannot be reused

Restore can sometimes tell that the Action State Store cannot supply the records
a checkpoint or savepoint needs:

- The Kafka topic was recreated or replaced, or the topic or Fluss table has a
  different partition or bucket count.
- Retention or checkpoint-aligned cleanup deleted records the checkpoint or
  savepoint needs.
- A saved record cannot be read, for example after an upgrade changed a class
  stored in a Memory update.

`action-state-store.reuse-mode` decides what happens then:

- `STRICT` (default): the restore fails with an error that names the setting,
  rather than running completed work again because its records are missing.
  Restoring the same checkpoint or savepoint again fails the same way until you
  take one of the steps below. Some work still runs again under `STRICT`: a
  durable call that was in flight without a reconciler (see
  [Recovery flow](#recovery-flow)), and, with per-key tombstones, completed
  Actions when you restore an earlier checkpoint or savepoint (see
  [Kafka retention and cleanup](#kafka-retention-and-cleanup)).
- `BEST_EFFORT`: each subtask that hits the problem logs a warning, ignores its
  stored records, and continues. Actions that had not finished when the
  checkpoint or savepoint was taken run again, along with the work they had
  started, such as sub-agent Actions and durable calls that had already
  completed, so their side effects may repeat. If the job fails
  again before the next completed checkpoint, restoring the same checkpoint or
  savepoint repeats them again.

After a `STRICT` failure, check the cause in the error first. If the records
still exist, for example the job points at the wrong topic or table, or a new
version cannot read them, fix that or roll back and restore again, and the saved
records are reused. Otherwise restore the same checkpoint or savepoint once with
`action-state-store.reuse-mode: BEST_EFFORT`. Once a checkpoint has completed
after that restore, return to `STRICT` the next time you redeploy.

With [checkpoint-aligned Kafka cleanup](#checkpoint-aligned-kafka-cleanup), a
recreated topic or a changed partition count also leaves the cleanup control
topic describing the old topic, and restores fail in both modes while it stays
configured. Remove `action-state-store.kafka.cleanup-control-topic` and restore
again; if that restore fails under `STRICT`, follow the steps above. Then set up
cleanup again with a new control topic.

Other store failures, such as a timeout or a missing permission, fail the restore
in both modes, because they do not show whether the records are usable. The
setting covers only problems found while restore loads the stored records. A
saved durable call result that cannot be read later, when its Action runs again,
is not covered.

### Upgrading a job

To deploy a new version of your job on the same Flink Agentic Streams release,
stop the job with a savepoint and start the new version from it:

```bash
flink stop --savepointPath <savepoint-dir> <job-id>
```

Do not add `--drain`. It waits for every in-flight Action to finish and advances
event time to the end before stopping, which is meant for ending a job.

Keep the [operator UID]({{< ref "docs/development/integrate_with_flink#stable-operator-uid" >}})
and the Action State Store topic or table, so the new version finds the saved
records. Saved Memory updates, `OutputEvent.output` values and
`ChatResponseEvent.structured_output` values are only guaranteed to be readable
by the code and Flink version that wrote them. If the new version cannot read
one, the restore fails under `STRICT`; roll back to the previous version, or
restore once with `BEST_EFFORT` as described above.

A changed Java class can also be read back with wrong values and no error. Kryo,
which stores these values, writes a class's fields in a fixed order without their
names, so after a field is renamed or removed, a saved value can land in another
field. `STRICT` does not detect this, so when you upgrade, avoid renaming or
removing fields in the classes of these values.

Savepoint compatibility across Flink Agentic Streams releases is not guaranteed
yet. `action-state-store.reuse-mode` covers only the records in the Action State
Store. In-flight Actions, queued input Events, and Sensory and Short-Term Memory
are kept in Flink keyed state, and if a new release cannot read them, the job
fails in both modes.

### Known limitations

#### Shared Memory ordering

Actions in the same chat or internal sub-agent call share Memory for the duration
of that call. Their writes are immediately visible to each other.

The following rules apply to Sensory and Short-Term Memory backed by Flink
keyed state. Each Action can read its own pending writes. At commit, the runtime
validates them against the latest state before recording completion or sending
output Events. The same validation applies to saved writes during replay.

- Writes to independent paths such as `user.name` and `user.city` preserve both
  fields. Reading a missing field does not create it or change the field index.
- When Actions write to the same value field, the last write in commit order wins.
- A value cannot replace a nested object or have children. To replace a value
  with an object, use `newObject(path, true)` in Java or
  `new_object(path, overwrite=True)` in Python. Existing objects keep their children.

If another Action commits a conflicting change while an Action is waiting, a
write that succeeded locally can fail validation at commit. The task then fails
without publishing that Action's pending Memory changes or output Events.
Concurrent Actions can also read the same value before either commits. For
example, two Actions that both read `0` and write back `1` leave the counter at `1`.

Replaying a completed Action skips its asynchronous waits. The order of commits
during recovery can therefore differ from the original order. Writes to the
same field can leave a different final value. If reversing two writes would
violate the tree structure, a run that succeeded can fail on every restore
from the same checkpoint with the same saved completions.

Keep concurrent Memory accesses independent. When order matters, use an Event
from the first Action to trigger the next.

#### External side effects

The Action State Store cannot commit an external operation and its saved outcome
as a single transaction. If the operation finishes but the job fails before its
outcome is saved, recovery may execute it again.

For operations that change external state, use the service's idempotency support
or, for a durable call, provide a reconciler that can recover the original outcome.
See [Reconciling an in-flight call]({{< ref "docs/development/create-agent/actions#reconciling-an-in-flight-call" >}})
for the API and requirements.

## Action State Store retention and cleanup

For every checkpoint or savepoint you may need to restore, retain both the
snapshot and the Action State Store records it requires. Before changing retention
or cleanup settings, identify the oldest recovery point you need to keep.

{{< hint warning >}}
Hashing business keys does not encrypt Action state. Saved Events, Memory updates,
and durable call outcomes may contain sensitive data. Protect access to these
records.
{{< /hint >}}

### Kafka retention and cleanup

Topics created by the store use `cleanup.policy=compact,delete`,
`retention.ms=-1`, and `retention.bytes=-1`. The `-1` values disable the time and
size limits for the `delete` policy. Compaction can still reclaim older values
for the same key.

For an existing topic, check that its retention settings preserve the records
needed by every recovery point you intend to keep.

A completed checkpoint includes the Agent's progress for the work it covers,
which means those execution records are no longer needed to restore it. Because
earlier recovery points may still need the same records, choose a cleanup method
based on the recovery history you need to retain:

| Method | Cleanup behavior | When to use it | Recovery impact |
| --- | --- | --- | --- |
| No tombstones (default) | With `action-state-store.kafka.tombstone-enabled=false`, completed work is removed from the in-memory cache, while its Kafka records remain. | Kafka storage growth is acceptable and you need to retain older recovery points. | Cache cleanup alone does not invalidate older recovery points. Kafka retention or manual deletion can still remove required data. |
| Per-key tombstones | The store automatically writes deletion markers for execution records covered by each completed checkpoint. Kafka can reclaim those records through background compaction. | The job only needs the latest completed checkpoint, or repeating affected Actions is acceptable. | The triggering checkpoint remains usable. Restoring an earlier checkpoint or savepoint may repeat completed Actions. |
| Checkpoint-aligned cleanup | An administrator selects the oldest recovery point to retain. The tool records a cleanup boundary in a separate control topic, then deletes older Kafka data no longer needed by the selected recovery point. | You need to retain a selected checkpoint or savepoint while reclaiming space from older recovery data. | The selected point remains usable. With the control topic configured, recovery points requiring data below the boundary fail to restore under the default `STRICT` reuse mode. |

Per-key tombstones and checkpoint-aligned cleanup cannot be enabled together.
A committed cleanup boundary takes effect even if physical deletion has not
finished.

#### Cleanup steps

For per-key tombstones, set `action-state-store.kafka.tombstone-enabled=true` before starting
the job.

##### Checkpoint-aligned Kafka cleanup

Use `KafkaActionStateCleanupTool` for both Java and Python jobs. Before generating
a plan, check the prerequisites below. If the job has used per-key tombstones,
first follow [Switching from per-key tombstones](#switching-from-per-key-tombstones).

{{< details title="Prerequisites and topic settings" >}}

- The data topic must use `cleanup.policy=compact,delete`, `retention.ms=-1`, and
  `retention.bytes=-1`. These are also the settings used when the store creates a
  new data topic.
- The control topic must differ from the data topic, have exactly one partition,
  and use `cleanup.policy=compact` without delete retention. Dedicate it to the
  same logical Agent operator and physical data topic; do not share it across
  operators.
- Before enabling `action-state-store.kafka.cleanup-control-topic` on the job, the control
  topic must exist and contain a committed cleanup boundary. Recovery fails if
  the topic or its committed history is missing.
- The `plan` command accepts only versioned Kafka recovery markers. Legacy map
  markers can still be used for job recovery, but cannot authorize cleanup.

{{< /details >}}

For the first cleanup of an existing job:

1. Select the oldest completed checkpoint or savepoint to retain, and stop the
   job while keeping that snapshot available.
2. Generate a cleanup plan for the Agent operator in that snapshot, and check
   that it matches the selected recovery point and Action State Store.
3. Apply the plan with a separate cleanup control topic dedicated to that Action
   State Store.
4. After `apply` succeeds, set `action-state-store.kafka.cleanup-control-topic` to that topic
   and `action-state-store.kafka.tombstone-enabled=false`, then restart from the
   **same selected recovery point**.

{{< details title="Command examples" >}}

Run the tool where the recovery point and Kafka are accessible. The classpath
must include the full Flink Agentic Streams distribution JAR for your Flink version
(`flink-agents-dist-flink-<FLINK_VERSION>-<FA_VERSION>.jar`, without the `-thin`
classifier), the matching Flink State Processor API JAR, and Flink's `lib/`.

Generate a plan with the Agent operator's UID hash in the selected snapshot.
Replace the placeholders below, or use `--operator-uid` instead of
`--operator-uid-hash` when specifying a UID:

```bash
java -cp "$FLINK_HOME/lib/*:<FLINK_AGENTS_DIST_JAR>:<FLINK_STATE_PROCESSOR_API_JAR>" \
  org.apache.flink.agenticstreams.runtime.actionstate.KafkaActionStateCleanupTool \
  plan --checkpoint "<CHECKPOINT_OR_SAVEPOINT_PATH>" \
  --operator-uid-hash "<AGENT_OPERATOR_UID_HASH>" \
  --output cleanup-plan.json
```

After checking the plan, apply it with a separate control topic. The tool creates
the topic if it does not exist.

```bash
java -cp "$FLINK_HOME/lib/*:<FLINK_AGENTS_DIST_JAR>:<FLINK_STATE_PROCESSOR_API_JAR>" \
  org.apache.flink.agenticstreams.runtime.actionstate.KafkaActionStateCleanupTool \
  apply --plan cleanup-plan.json --bootstrap-servers "kafka:9092" \
  --control-topic "orders-agent-action-state-cleanup"
```

To choose the replication factor when creating the control topic, add
`--replication-factor N` to `apply`. The default is `1`; valid values are `1`
through `32767`.

A successful apply prints `Cleanup plan <id> is APPLIED`.

{{< /details >}}

If the first cleanup fails or is interrupted, keep the job stopped and retry
`apply` with the same plan: the boundary may already have been committed, making
earlier recovery points unavailable.

Once boundary enforcement is enabled, later plans may be applied while the job
runs. Apply one plan at a time, only advance the boundary, and keep the data topic
and its partition count unchanged during cleanup.

{{< hint warning >}}
Keep the same cleanup control topic configured and retain its committed records
for every subsequent run and restore of this recovery history. Omitting or
changing the topic removes boundary enforcement; with it configured, the job also
rejects a fresh start without a recovery marker.
{{< /hint >}}

#### Switching from per-key tombstones

To switch a job from per-key tombstones to checkpoint-aligned cleanup:

1. Stop the job cleanly and wait for pending tombstone writes to finish.
2. Restore the newest recovery point that is still valid under the tombstone
   policy. Set `action-state-store.kafka.tombstone-enabled=false` and leave the cleanup
   control-topic option unset.
3. Complete and retain a new checkpoint or savepoint, then stop the job again.
4. Use that new recovery point for the first cleanup plan and apply operation.
5. Restart from the same point with the cleanup control topic configured.

Use this new recovery point because an older one may still require records
affected by past tombstones.

### Fluss retention

Flink Agentic Streams currently provides no equivalent of Kafka's per-key tombstones or
checkpoint-aligned cleanup for the Fluss Action State Store. Instead, use Fluss's
own log retention settings to manage record retention and cleanup.
