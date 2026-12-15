---
title: Deployment
weight: 1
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

## Overview

Flink Agents runs as part of Java Flink or PyFlink jobs:

- **Input and Output**: DataStream or Table
- **Suitable Use Case**: Production

## Run in Flink

### Prerequisites

- **Operating System**: Unix-like environment (Linux, macOS, Cygwin, or WSL)  
- **Python**: Version 3.10, 3.11 or 3.12 when the job uses PyFlink or Python components/features
- **Flink**: A running Flink cluster with version above 1.20.3 (including 1.20.3) and the Flink Agents dependency installed

{{< hint info >}}
**Note**: Python 3.12 requires Flink above 2.1 (including 2.1).
{{< /hint >}}

### Prepare Flink Agents

Follow [Setup]({{< ref "docs/get-started/setup" >}}) to install Flink Agents for
the Java Flink or PyFlink job. When the Agent uses Actions or Resources implemented
in the other language, also install their dependencies.

### Execution mode

Flink's default execution mode is `STREAMING`, which supports both bounded and
unbounded Agent inputs. To explicitly select it in Flink's `config.yaml`, set the
following outside the `agent` section:

```yaml
execution:
  runtime-mode: STREAMING
```

For bounded inputs, Agent workflows also support `BATCH` execution, including
`AUTOMATIC` mode when Flink selects batch execution. With Flink's default batch
keyed-state backend, each Agent operator subtask finishes the current input's
entire workflow, including asynchronous Actions, before accepting the next input.
Different subtasks can still run concurrently, and short-term memory is preserved
across inputs of the same key. Flink discards that key's state when it advances to
the next key.

For workloads that spend time waiting for LLMs or remote tools, allowing workflows
for different keys to overlap within a subtask can improve throughput. To retain
that concurrency in `BATCH` mode, use a regular state backend:

```yaml
execution:
  runtime-mode: BATCH
  batch-state-backend:
    enabled: false
```

Keyed state remains available, but it may retain state for more keys and require
more storage. If no other operator requires sorted input, also set
`execution.sorted-inputs.enabled: false` to avoid input sorting overhead. Both
options default to `true` and apply to the whole job; changing them can affect other
keyed operators and timer behavior. They do not enable streaming checkpoints in
`BATCH` mode.

### Serialization requirements

Flink Agents uses Kryo to serialize internal events, action tasks, and memory
state. Keep [`pipeline.generic-types`](https://nightlies.apache.org/flink/flink-docs-stable/docs/deployment/config/#pipeline-generic-types)
enabled (`true`, the default). This setting belongs in the Flink job configuration,
outside the agent configuration section.

### Submit to Flink Cluster

Submit the Java Flink or PyFlink job to the cluster. If the Agent is defined in YAML,
[load it in that job]({{< ref "docs/development/create-agent/yaml#loading-and-running" >}})
before submission.

{{< tabs "Submit to Flink Cluster" >}}

{{< tab "Python" >}}
Submit a PyFlink job with Flink Agents in the same way as any other PyFlink job. For
all available options, see the [Flink CLI documentation](https://nightlies.apache.org/flink/flink-docs-release-1.20/docs/deployment/cli/#submitting-pyflink-jobs).

```bash
<FLINK_HOME>/bin/flink run \
      --jobmanager <FLINK_CLUSTER_ADDR> \
      --python <PATH_TO_YOUR_FLINK_AGENTS_JOB>
```
{{< /tab >}}

{{< tab "Java" >}}
Submit a Java Flink job with Flink Agents in the same way as any other Java Flink job.
For all available options, see the [Flink CLI documentation](https://nightlies.apache.org/flink/flink-docs-release-1.20/docs/deployment/cli/#submitting-a-job).

```bash
<FLINK_HOME>/bin/flink run \
      -c <MAIN_CLASS> \
      <PATH_TO_YOUR_FLINK_AGENTS_JOB_JAR>
```

{{< /tab >}}

{{< /tabs >}}


Now you should see a Flink job submitted to the Flink Cluster in Flink web UI (typically accessible at http://&lt;jobmanagerHost&gt;:8081).

### Set a stable operator UID

Set a stable UID on the agent operator from the first deployment, so savepoints keep
restoring to it when the job topology changes. Adding or changing the UID later may require
migrating existing savepoints. See
[Stable operator UID]({{< ref "docs/development/integrate_with_flink#stable-operator-uid" >}})
for how to set it.


## Update an AgentPlan

You can update a running Agent's execution plan without stopping and
resubmitting the streaming job. Use a plan update to change which Actions run,
when they run, or how they are configured. For example, you can change a
routing condition so that only high-priority requests trigger a review Action.

### Enable updates for an operator

Updates are disabled by default. Before submitting the job, give the operator
a [stable UID](#set-a-stable-operator-uid) and enable updates for that operator.
The examples use `my-agent` as the UID. Check the
[runtime and checkpoint requirements](#requirements-and-limits) before deployment.

{{< tabs "Enable plan updates" >}}
{{< tab "Python" >}}
```python
output = (
    agents_env.from_datastream(input_stream, key_selector)
    .apply(agent, uid="my-agent")
    .enable_plan_updates()
    .to_datastream()
)
```
{{< /tab >}}
{{< tab "Java" >}}
```java
DataStream<Object> output = agentsEnv
        .fromDataStream(inputStream, keySelector)
        .apply(agent, "my-agent")
        .enablePlanUpdates()
        .toDataStream();
```
{{< /tab >}}
{{< tab "YAML" >}}
Add `operator` alongside `actions` in the
[Agent definition]({{< ref "docs/development/create-agent/yaml#operator-settings" >}}).
A job that already loads the file and calls `.apply("review_analysis_agent")`
picks up both settings without any code changes.

```yaml
agents:
  - name: review_analysis_agent
    operator:
      uid: my-agent
      plan_updates_enabled: true
    actions:
      - name: process_input
        function: my_pkg.actions:process_input
        trigger_conditions: [input]
```
{{< /tab >}}
{{< /tabs >}}

If you apply the same Agent more than once, give each operator a unique UID.
A UID passed to `apply` overrides only the YAML UID. If you enable updates
in YAML, every operator that uses that definition in the same environment
accepts updates. To enable updates for only some operators, leave
`plan_updates_enabled` unset or `false` and call `enable_plan_updates()`
or `enablePlanUpdates()` only for those operators.

### Generate the replacement plan

Once the job is running, revise the Actions or their trigger conditions in
your Agent definition. Generate a complete AgentPlan from that definition
and save it as `plan.json`. Include unchanged Actions and any resources that
the execution environment added to the original Agent.

Use the same Flink Agents version as the running job. In the examples,
`agent` is the revised Agent, `config` is the original `AgentConfiguration`,
and `name` is the original Agent name.

{{< tabs "Generate an AgentPlan" >}}
{{< tab "Python" >}}
```python
from pathlib import Path

from flink_agents.plan.agent_plan import AgentPlan

plan = AgentPlan.from_agent(agent, config, name)
Path("plan.json").write_text(
    plan.model_dump_json(serialize_as_any=True), encoding="utf-8"
)
```
{{< /tab >}}
{{< tab "Java" >}}
```java
import org.apache.flink.agents.api.utils.JacksonMapperFactory;
import org.apache.flink.agents.plan.AgentPlan;

import java.nio.file.Files;
import java.nio.file.Path;

AgentPlan plan = new AgentPlan(agent, config, name);
String json = JacksonMapperFactory.builder().build().writeValueAsString(plan);
Files.writeString(Path.of("plan.json"), json);
```
{{< /tab >}}
{{< /tabs >}}

The JSON object contains `agent_name`, `config`, `resource_providers` and
`actions`. Only `actions` can change. Keep the complete object, including
unchanged Actions, in the request.

### Submit the update

Send a `POST` request to `/jobs/{jobId}/coordinators/{operatorUid}/external`
with `operation` set to `submit` and `plan` set to the JSON object. Set
`FLINK_REST_URL` to the cluster's REST base URL and `JOB_ID` to the running
job's ID. URL-encode the operator's effective UID as one path segment in
the request.

```bash
OPERATOR_UID=my-agent
ENCODED_UID=$(jq -rn --arg uid "$OPERATOR_UID" '$uid | @uri')
UPDATE_URL="${FLINK_REST_URL}/jobs/${JOB_ID}/coordinators/${ENCODED_UID}/external"
jq -c '{operation: "submit", plan: .}' plan.json |
  curl --fail-with-body -H 'Content-Type: application/json' \
    --data-binary @- "$UPDATE_URL"
```

A successful submission returns a `planId`. Save it to track the update.
The examples shorten the ID for readability.

```json
{
  "activePlanId": null,
  "pendingPlanId": "a31f...",
  "phase": "PREPARING",
  "planId": "a31f..."
}
```

Only one update can be pending per operator. Different operators can update
independently. If two clients submit plans for the same operator in quick
succession, check the response before polling.

- Resubmitting the pending or already active plan returns its existing
  `planId` without starting a second update.
- A different plan submitted while an update is pending gets
  `"rejection": "UPDATE_IN_PROGRESS"`. The operator keeps the pending plan
  and does not queue the new request. Submit it again after the update finishes.
- If the response contains `"rejection": "SUBTASKS_NOT_READY"`, retry once
  all subtasks are running.

### Check whether the update took effect

Send `status` to the same URL. The job ID and operator UID select the operator.
The request takes no plan ID and returns a snapshot of that operator's current
state. Both `submit` and `status` can return HTTP 200 while the update is pending.

```bash
curl --fail-with-body -H 'Content-Type: application/json' \
  --data-binary '{"operation":"status"}' "$UPDATE_URL"
```

**The update has taken effect when `activePlanId` matches the `planId` returned
by your submission.** For example, this response confirms that all subtasks
have switched to plan `a31f...`.

```json
{"activePlanId": "a31f...", "phase": "IDLE"}
```

| Response | Meaning |
| --- | --- |
| `pendingPlanId` matches and `phase` is `PREPARING` | Subtasks are validating the replacement while the current plan continues to run. |
| `pendingPlanId` matches and `phase` is `WAITING_FOR_CHECKPOINT` | All subtasks are ready. The update needs the next checkpoint. |
| `pendingPlanId` matches and `phase` is `ACTIVATING` | The checkpoint is in progress or subtasks are switching plans. Once `committedPlanId` matches, the checkpoint has completed. Wait for `activePlanId` to match. |
| `rejectedPlanId` matches | Preparation failed. Check `rejectionReason` and the task logs. The previous plan stays active. |
| `phase` is `IDLE` | No update is pending. A null `activePlanId` means the job is using its original plan. |

If several clients update one operator, coordinate submissions and save each
result before starting the next update. A new update clears the previous
rejection, and a later activation replaces the active ID. If your ID is
absent, the response cannot tell you whether that plan was ever active.

An invalid request, such as an unknown operation, returns HTTP 400. If you
receive HTTP 404, check the job ID, operator UID and whether updates are enabled
for that operator.

### Requirements and limits

- Use a Flink cluster that supports external operator coordination
  requests and a matching Flink Agents distribution. All Action implementations
  must already be available to the job.
- Enable aligned exactly-once checkpointing with a maximum of
  one concurrent checkpoint. The activation checkpoint waits for in-flight Agent
  runs to finish. Processing new inputs can pause until the switch completes.
- Restrict the endpoint to users trusted to change the job's behavior.
  Enabling updates on an operator does not authenticate callers.
- Keep the execution engine and Python action runtime
  requirements unchanged. A Java-only Agent with no Python dependencies cannot
  add its first Python Action. You can remove the last Python Action if a
  resource still requires the Python action runtime.
- The complete serialized plan can be at most **1 MiB** (1,048,576 UTF-8 bytes).
  The limit includes unchanged resources and configuration.
  Large inline prompts, repeated Action settings and long trigger conditions
  can account for much of the size.

To estimate the size of the compact JSON and find the largest Actions, run
the following commands. The second command prints each Action's size in bytes
and its name, largest first.

```bash
jq -cj . plan.json | wc -c
jq -r '.actions | to_entries[] | [(.value | tojson | utf8bytelength), .key] | @tsv' plan.json | sort -nr
```

If the plan is too large, shorten inline text in Action configurations,
remove redundant conditions or reuse resources already registered with the
job. Regenerate the full plan and measure it again. If the unchanged resources
and Agent configuration alone exceed the limit, you need a new deployment
with smaller resources or configuration.

### Recovery

If the activation checkpoint fails, the job recovers according to its restart
strategy. Check the active ID after recovery and resubmit the plan if it did
not take effect.

Restoring a checkpoint or savepoint that contains an updated plan runs that
saved plan. To keep that plan and disable further updates, resubmit the job
with the same UID. Omit the call to `enable_plan_updates()` or
`enablePlanUpdates()` and make sure `plan_updates_enabled` is unset or
`false` in YAML.

The submitted plan must match the saved plan's Agent name, Agent configuration,
resources and Python action runtime requirements. A mismatch prevents the job
from starting, even with updates disabled. To keep the saved state, resubmit
with compatible code and configuration. Start without restoring only if you
can discard all previous job state.

<span id="exactly-once-output-consistency"></span>
<span id="exactly-once-action-consistency"></span>

## Consistency Guarantees

Before submitting the job, choose and configure its consistency mode. See
[Consistency]({{< ref "docs/operations/consistency" >}}) for required setup,
recovery guarantees, retention and cleanup.
