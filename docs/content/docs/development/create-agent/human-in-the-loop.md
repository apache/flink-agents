---
title: "Human-in-the-Loop"
weight: 7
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

Human-in-the-loop (HITL) lets people guide an Agent at key decision points. For example,
an Agent can ask for permission before calling a tool, request a review when a model is
unsure of an answer, or revise a plan based on user feedback.

An Agent can receive human responses in two ways.

- **Receive responses through an input stream.** An external system writes each response
  to a data source. The Flink job delivers the response to the Agent as an input event.
- **Poll for responses with a timer.** The Agent periodically queries the external system
  until it receives a response or the request times out.

If both approaches are available, weigh response latency against the cost of polling.

| Consideration | [Receive responses through an input stream](#push) | [Poll for responses with a timer](#pull) |
| --- | --- | --- |
| External system | Writes responses to a data source such as Kafka | Provides an API for querying responses |
| Flink job inputs | Business events and human responses | Business events |
| Response latency | Depends mainly on message delivery and processing time | Depends mainly on the polling interval and API response time |
| Query load | No additional queries | Increases with the number of pending requests and the polling frequency |
| Timer use | Handle timeouts | Schedule status checks and handle timeouts |

The following sections illustrate both approaches using human approval as an example.

## Receive Responses Through an Input Stream {#push}

### Architecture

The Flink job reads business events and approval results from two sources. Combine the
streams with `DataStream.union` and partition the result by business key so the Agent can
retrieve the proposal when the decision arrives.

{{< img src="fig/hitl/approval-stream.svg" width="680" alt="Business events and approval results are merged and keyed before reaching the Agent. The approval system writes the approver's decision to the result stream." >}}

1. The Agent evaluates a business event and requests approval if the proposed operation
   requires it.
2. The approval system writes the decision to a message queue along with the original
   business key and request ID.
3. The Agent receives the decision through the approval result stream and matches it to
   the pending proposal.

#### Distinguish Business Events from Approval Results

The Agent receives both kinds of messages as `InputEvent` instances. Before calling
`union`, convert the records to the same type and set or validate `kind` based on the
source. Use `BUSINESS_EVENT` for business events and accept `APPROVED` or `DENIED` only
from the approval result stream.

Use `input.kind` in each Action's
[trigger condition]({{< ref "docs/development/create-agent/actions#trigger-conditions" >}})
to handle the two kinds of input separately. For example,
`type == EventType.InputEvent && input.kind == 'BUSINESS_EVENT'` matches only business events.

### How the Agent Handles Approval

The Agent saves the proposal in one Agent Run and handles the response or timeout in a
later run.

#### 1. Save the Pending Proposal {#save-proposal}

Assign each proposal a unique `request_id` and reuse it when retrying the same request.
Save the ID and the context needed to resume the operation in
[Short-Term Memory]({{< ref "docs/development/memory/sensory_and_short_term_memory" >}}).

The context depends on your application. For a job change, it can include the operation
and its arguments. If approval can expire, set the deadline when you first request
approval. This example stores it as `deadline_ms` in milliseconds since the Unix epoch.

{{< tabs "approval-memory" >}}
{{< tab "Python" >}}
```python
ctx.short_term_memory.set("pending_approval", {
    "request_id": request_id,
    "operation": "update_parallelism",
    "arguments": {"job_id": job_id, "parallelism": 8},
    "deadline_ms": deadline_ms,
})
```
{{< /tab >}}

{{< tab "Java" >}}
```java
ctx.getShortTermMemory().set(
        "pending_approval",
        Map.of(
                "request_id", requestId,
                "operation", "update_parallelism",
                "arguments", Map.of("job_id", jobId, "parallelism", 8),
                "deadline_ms", deadlineMs));
```
{{< /tab >}}
{{< /tabs >}}

#### 2. Submit the Approval Request {#submit-request}

Send the business key, `request_id`, proposed operation, arguments, and any deadline to the
approval system. You can submit the request in either of two ways.

- **Call the approval system's API from the Action** to create a ticket.
  [Durable execution]({{< ref "docs/development/create-agent/actions#durable-execution" >}})
  lets the Action reuse a saved call result during recovery.
- **Send the request downstream in an `OutputEvent`.** A downstream operator or sink calls
  the approval system and can handle notifications and retries independently.

Handle approval asynchronously. Let the Action return after submitting the request.
Flink Agents processes inputs for the same key serially, so waiting for a human decision
blocks all later inputs for that key, including new business events and the response itself.

#### 3. Handle Approval Timeouts

##### Register a Timer

Before the Action returns, register a processing-time timer for the saved deadline. Use
`TRIGGER_AFTER_CURRENT_RUN` so the Agent can process inputs for the same key while the
timer is pending. The [timer API]({{< ref "docs/development/create-agent/actions#delayed-execution" >}})
is Experimental in Flink Agents 1.0.

{{< tabs "approval-timer" >}}
{{< tab "Python" >}}
```python
ctx.register_timer_at(
    f"approval:{request_id}",
    datetime.fromtimestamp(deadline_ms / 1000, tz=timezone.utc),
    Event(type="approval_timeout", attributes={"request_id": request_id}),
    mode=TimerMode.TRIGGER_AFTER_CURRENT_RUN,
)
```
{{< /tab >}}

{{< tab "Java" >}}
```java
ctx.registerTimerAt(
        "approval:" + requestId,
        Instant.ofEpochMilli(deadlineMs),
        new Event("approval_timeout", Map.of("request_id", requestId)),
        TimerMode.TRIGGER_AFTER_CURRENT_RUN);
```
{{< /tab >}}
{{< /tabs >}}

##### Handle the Timeout Event

An `approval_timeout` event can arrive after the request has closed. Expire the pending
request only if its `request_id` matches the ID in the event.

{{< tabs "approval-timeout-handler" >}}
{{< tab "Python" >}}
```python
@action("approval_timeout")
@staticmethod
def on_timeout(event: Event, ctx: RunnerContext) -> None:
    memory = ctx.short_term_memory
    pending = memory.get("pending_approval")
    if not pending or pending["request_id"] != event.attributes["request_id"]:
        return

    memory.set("pending_approval", None)
    ctx.send_event(OutputEvent(output={"status": "EXPIRED", "proposal": pending}))
```
{{< /tab >}}

{{< tab "Java" >}}
```java
@Action("approval_timeout")
public static void onTimeout(Event event, RunnerContext ctx) throws Exception {
    var memory = ctx.getShortTermMemory();
    Map<?, ?> pending = memory.isExist("pending_approval")
            ? (Map<?, ?>) memory.get("pending_approval").getValue() : null;
    long id = ((Number) event.getAttributes().get("request_id")).longValue();
    if (pending == null || ((Number) pending.get("request_id")).longValue() != id) {
        return;
    }

    memory.set("pending_approval", null);
    ctx.sendEvent(new OutputEvent(Map.of("status", "EXPIRED", "proposal", pending)));
}
```
{{< /tab >}}
{{< /tabs >}}

#### 4. Match the Response to the Original Proposal

When an `APPROVED` or `DENIED` reply arrives, read `pending_approval` for the current key.
Ignore the reply if no request is pending or the `request_id` differs. This prevents a
late or duplicate reply from authorizing a different operation.

For a matching reply, check the deadline, cancel the timer, and clear the pending state.
If the Agent processes the reply at or after the deadline, treat the request as expired
even if the timeout event is still queued.

{{< tabs "approval-reply" >}}
{{< tab "Python" >}}
```python
@action("type == EventType.InputEvent && input.kind in ['APPROVED', 'DENIED']")
@staticmethod
def on_reply(event: Event, ctx: RunnerContext) -> None:
    reply = InputEvent.from_event(event).input
    memory = ctx.short_term_memory
    pending = memory.get("pending_approval")
    if not pending or pending["request_id"] != reply["request_id"]:
        return

    status = reply["kind"]
    if time_ns() // 1_000_000 >= pending["deadline_ms"]:
        status = "EXPIRED"

    ctx.cancel_timer(f"approval:{pending['request_id']}")
    memory.set("pending_approval", None)
    ctx.send_event(OutputEvent(output={"status": status, "proposal": pending}))
```
{{< /tab >}}

{{< tab "Java" >}}
```java
@Action("type == EventType.InputEvent && input.kind in ['APPROVED', 'DENIED']")
public static void onReply(Event event, RunnerContext ctx) throws Exception {
    Map<?, ?> reply = (Map<?, ?>) InputEvent.fromEvent(event).getInput();
    var memory = ctx.getShortTermMemory();
    Map<?, ?> pending = memory.isExist("pending_approval")
            ? (Map<?, ?>) memory.get("pending_approval").getValue() : null;
    long id = ((Number) reply.get("request_id")).longValue();
    if (pending == null || ((Number) pending.get("request_id")).longValue() != id) {
        return;
    }

    String status = (String) reply.get("kind");
    long deadline = ((Number) pending.get("deadline_ms")).longValue();
    if (System.currentTimeMillis() >= deadline) {
        status = "EXPIRED";
    }

    ctx.cancelTimer("approval:" + id);
    memory.set("pending_approval", null);
    ctx.sendEvent(new OutputEvent(Map.of("status", status, "proposal", pending)));
}
```
{{< /tab >}}
{{< /tabs >}}

#### 5. Act on the Result

- **On approval**, verify that the operation is still appropriate before executing it
  with the saved arguments.
- **On rejection or timeout**, skip the operation.

### Example: A Flink Job Operations Agent

`JobOperationsAgent` requests approval to double a Flink job's parallelism when its
backpressure ratio reaches 80% or higher. For example, at 90% backpressure, the Agent
proposes increasing the parallelism of the `orders` job from 4 to 8.

**The 30-minute approval window starts when the Agent requests approval.** The Agent
must process the approval before the deadline.

#### Connect the Business Event and Approval Result Streams

Assume both sources produce Python dictionaries or Java `Map<String, Object>` values
with the following fields.

| Input stream | `deployment_id` | `kind` | Other fields |
| --- | --- | --- | --- |
| Business events | `orders` | `BUSINESS_EVENT` | `event_id=42`, `current_parallelism=4`, `backpressure_ratio=0.9` |
| Approval results | `orders` | `APPROVED` or `DENIED` | `request_id=42` |

Merge the streams and use `deployment_id` as the key. This example uses an existing
[AgentsExecutionEnvironment]({{< ref "docs/development/integrate_with_flink" >}})
and omits source and sink configuration.

{{< tabs "approval-streams" >}}
{{< tab "Python" >}}
```python
inputs = business_events.union(approval_results)
outputs = (
    agents_env.from_datastream(inputs, key_selector=lambda msg: msg["deployment_id"])
    .apply(JobOperationsAgent())
    .to_datastream()
)
```
{{< /tab >}}

{{< tab "Java" >}}
```java
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;

import java.util.Map;
```

```java
DataStream<Map<String, Object>> inputs = businessEvents.union(approvalResults);
KeySelector<Map<String, Object>, String> key = msg -> (String) msg.get("deployment_id");
DataStream<Object> outputs =
        agentsEnv.fromDataStream(inputs, key).apply(new JobOperationsAgent()).toDataStream();
```
{{< /tab >}}
{{< /tabs >}}

A notification sink forwards `PENDING` records from `outputs` to the approval system.
The system writes decisions to the source that feeds `approval_results`
(`approvalResults` in Java).

#### Decide Whether to Scale Up and Handle Approval

Both examples assume that the upstream system deduplicates metric events and that
`event_id` is unique within each deployment. Each event produces at most one proposal, so
the Agent can use `event_id` as `request_id`. While approval is pending, the Agent ignores
new metrics for that deployment.

{{< tabs "human-approval" >}}
{{< tab "Python" >}}
```python
from datetime import datetime, timezone
from time import time_ns

from flink_agents.api.agents.agent import Agent
from flink_agents.api.decorators import action
from flink_agents.api.events.event import Event, InputEvent, OutputEvent
from flink_agents.api.runner_context import RunnerContext, TimerMode


class JobOperationsAgent(Agent):
    @action("type == EventType.InputEvent && input.kind == 'BUSINESS_EVENT'")
    @staticmethod
    def on_business_event(event: Event, ctx: RunnerContext) -> None:
        memory = ctx.short_term_memory
        if memory.get("pending_approval"):
            return

        metrics = InputEvent.from_event(event).input
        if metrics["backpressure_ratio"] < 0.8:
            return

        request_id = metrics["event_id"]
        deadline_ms = time_ns() // 1_000_000 + 30 * 60 * 1000
        proposal = {
            "deployment_id": metrics["deployment_id"],
            "request_id": request_id,
            "operation": "update_parallelism",
            "arguments": {"parallelism": metrics["current_parallelism"] * 2},
            "deadline_ms": deadline_ms,
        }
        memory.set("pending_approval", proposal)
        ctx.register_timer_at(
            f"approval:{request_id}",
            datetime.fromtimestamp(deadline_ms / 1000, timezone.utc),
            Event(type="approval_timeout", attributes={"request_id": request_id}),
            TimerMode.TRIGGER_AFTER_CURRENT_RUN,
        )
        ctx.send_event(OutputEvent(output={"status": "PENDING", "proposal": proposal}))

    @action("type == EventType.InputEvent && input.kind in ['APPROVED', 'DENIED']")
    @staticmethod
    def on_reply(event: Event, ctx: RunnerContext) -> None:
        reply = InputEvent.from_event(event).input
        memory = ctx.short_term_memory
        pending = memory.get("pending_approval")
        if not pending or pending["request_id"] != reply["request_id"]:
            return

        status = reply["kind"]
        if time_ns() // 1_000_000 >= pending["deadline_ms"]:
            status = "EXPIRED"

        ctx.cancel_timer(f"approval:{pending['request_id']}")
        memory.set("pending_approval", None)
        ctx.send_event(OutputEvent(output={"status": status, "proposal": pending}))

    @action("approval_timeout")
    @staticmethod
    def on_timeout(event: Event, ctx: RunnerContext) -> None:
        memory = ctx.short_term_memory
        pending = memory.get("pending_approval")
        if not pending or pending["request_id"] != event.attributes["request_id"]:
            return

        memory.set("pending_approval", None)
        ctx.send_event(OutputEvent(output={"status": "EXPIRED", "proposal": pending}))
```
{{< /tab >}}

{{< tab "Java" >}}
```java
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.Action;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.context.TimerMode;

import java.time.Instant;
import java.util.Map;

public class JobOperationsAgent extends Agent {
    @Action("type == EventType.InputEvent && input.kind == 'BUSINESS_EVENT'")
    public static void onBusinessEvent(Event event, RunnerContext ctx) throws Exception {
        var memory = ctx.getShortTermMemory();
        if (memory.isExist("pending_approval")
                && memory.get("pending_approval").getValue() != null) {
            return;
        }

        Map<?, ?> metrics = (Map<?, ?>) InputEvent.fromEvent(event).getInput();
        if (((Number) metrics.get("backpressure_ratio")).doubleValue() < 0.8) {
            return;
        }

        long id = ((Number) metrics.get("event_id")).longValue();
        long deadline = System.currentTimeMillis() + 30 * 60 * 1000L;
        int parallelism = ((Number) metrics.get("current_parallelism")).intValue();
        Map<String, Object> proposal = Map.of(
                "deployment_id", metrics.get("deployment_id"),
                "request_id", id,
                "operation", "update_parallelism",
                "arguments", Map.of("parallelism", parallelism * 2),
                "deadline_ms", deadline);
        memory.set("pending_approval", proposal);
        ctx.registerTimerAt("approval:" + id, Instant.ofEpochMilli(deadline),
                new Event("approval_timeout", Map.of("request_id", id)),
                TimerMode.TRIGGER_AFTER_CURRENT_RUN);
        ctx.sendEvent(new OutputEvent(Map.of("status", "PENDING", "proposal", proposal)));
    }

    @Action("type == EventType.InputEvent && input.kind in ['APPROVED', 'DENIED']")
    public static void onReply(Event event, RunnerContext ctx) throws Exception {
        Map<?, ?> reply = (Map<?, ?>) InputEvent.fromEvent(event).getInput();
        var memory = ctx.getShortTermMemory();
        Map<?, ?> pending = memory.isExist("pending_approval")
                ? (Map<?, ?>) memory.get("pending_approval").getValue() : null;
        long id = ((Number) reply.get("request_id")).longValue();
        if (pending == null || ((Number) pending.get("request_id")).longValue() != id) {
            return;
        }

        String status = (String) reply.get("kind");
        long deadline = ((Number) pending.get("deadline_ms")).longValue();
        if (System.currentTimeMillis() >= deadline) {
            status = "EXPIRED";
        }

        ctx.cancelTimer("approval:" + id);
        memory.set("pending_approval", null);
        ctx.sendEvent(new OutputEvent(Map.of("status", status, "proposal", pending)));
    }

    @Action("approval_timeout")
    public static void onTimeout(Event event, RunnerContext ctx) throws Exception {
        var memory = ctx.getShortTermMemory();
        Map<?, ?> pending = memory.isExist("pending_approval")
                ? (Map<?, ?>) memory.get("pending_approval").getValue() : null;
        long id = ((Number) event.getAttributes().get("request_id")).longValue();
        if (pending == null || ((Number) pending.get("request_id")).longValue() != id) {
            return;
        }

        memory.set("pending_approval", null);
        ctx.sendEvent(new OutputEvent(Map.of("status", "EXPIRED", "proposal", pending)));
    }
}
```
{{< /tab >}}
{{< /tabs >}}

The downstream operator applies only approved changes. It first checks the job's current
parallelism. If the job has already scaled up to 12, for example, it skips the proposed
change to avoid reducing parallelism to 8.

## Poll for Responses with a Timer {#pull}

### Architecture {#pull-architecture}

The Agent receives only business events from the input stream. After it submits a request,
a timer triggers an Action to check the approval status, even if no new events arrive.

{{< img src="fig/hitl/approval-polling.svg" width="680" alt="The Agent receives keyed business events, submits approval requests, and sets a timer to check each pending request." >}}

### How the Agent Handles Approval {#pull-steps}

#### 1. Save the Proposal and Submit the Request {#pull-save}

Follow the same steps to [save the pending proposal](#save-proposal) and [submit the
approval request](#submit-request). If the approval system assigns a separate ticket ID,
store it alongside `request_id` in Short-Term Memory for subsequent queries.

#### 2. Register a Polling Timer {#pull-timer}

After submitting the request, register a
[processing-time timer]({{< ref "docs/development/create-agent/actions#delayed-execution" >}})
with `TRIGGER_AFTER_CURRENT_RUN` and return from the Action. The example schedules the next
check after the polling interval (`POLL_MS`) or at the approval deadline, whichever comes first.

{{< tabs "pull-timer-example" >}}
{{< tab "Python" >}}
```python
def schedule_check(ctx, proposal):
    request_id = proposal["request_id"]
    next_ms = min(time_ns() // 1_000_000 + POLL_MS, proposal["deadline_ms"])
    ctx.register_timer_at(
        f"approval-check:{request_id}",
        datetime.fromtimestamp(next_ms / 1000, timezone.utc),
        Event(type="check_approval", attributes={"request_id": request_id}),
        TimerMode.TRIGGER_AFTER_CURRENT_RUN,
    )
```
{{< /tab >}}

{{< tab "Java" >}}
```java
private static void scheduleCheck(RunnerContext ctx, Map<?, ?> proposal) {
    long id = ((Number) proposal.get("request_id")).longValue();
    long deadline = ((Number) proposal.get("deadline_ms")).longValue();
    long next = Math.min(System.currentTimeMillis() + POLL_MS, deadline);
    ctx.registerTimerAt("approval-check:" + id, Instant.ofEpochMilli(next),
            new Event("check_approval", Map.of("request_id", id)),
            TimerMode.TRIGGER_AFTER_CURRENT_RUN);
}
```
{{< /tab >}}
{{< /tabs >}}

#### 3. Check the Status and Handle the Result {#pull-query}

Ignore `check_approval` events that do not match the pending request ID. For a matching
event, check the deadline before and after querying the approval system.

Each timer fires once. Schedule another check only if the request is still `PENDING` and
has not expired. On approval, rejection, or timeout, clear the pending state and emit the
result.

{{< tabs "pull-check-example" >}}
{{< tab "Python" >}}
```python
@action("check_approval")
@staticmethod
def check_approval(event: Event, ctx: RunnerContext) -> None:
    memory = ctx.short_term_memory
    pending = memory.get("pending_approval")
    if not pending or pending["request_id"] != event.attributes["request_id"]:
        return

    deadline_ms = pending["deadline_ms"]
    status = "EXPIRED"
    if time_ns() // 1_000_000 < deadline_ms:
        status = get_approval_status(pending)
        if time_ns() // 1_000_000 >= deadline_ms:
            status = "EXPIRED"
        elif status == "PENDING":
            schedule_check(ctx, pending)
            return

    memory.set("pending_approval", None)
    ctx.send_event(OutputEvent(output={"status": status, "proposal": pending}))
```
{{< /tab >}}

{{< tab "Java" >}}
```java
@Action("check_approval")
public static void checkApproval(Event event, RunnerContext ctx) throws Exception {
    var memory = ctx.getShortTermMemory();
    Map<?, ?> pending = memory.isExist("pending_approval")
            ? (Map<?, ?>) memory.get("pending_approval").getValue() : null;
    long id = ((Number) event.getAttributes().get("request_id")).longValue();
    if (pending == null || ((Number) pending.get("request_id")).longValue() != id) {
        return;
    }

    long deadline = ((Number) pending.get("deadline_ms")).longValue();
    String status = "EXPIRED";
    if (System.currentTimeMillis() < deadline) {
        status = ApprovalService.getApprovalStatus(pending);
        if (System.currentTimeMillis() >= deadline) {
            status = "EXPIRED";
        } else if ("PENDING".equals(status)) {
            scheduleCheck(ctx, pending);
            return;
        }
    }

    memory.set("pending_approval", null);
    ctx.sendEvent(new OutputEvent(Map.of("status", status, "proposal", pending)));
}
```
{{< /tab >}}
{{< /tabs >}}

### Example: A Flink Job Operations Agent {#pull-example}

This example uses the same [job scaling scenario](#example-a-flink-job-operations-agent).
Here, `JobOperationsAgent` submits requests directly to the approval system and polls for
a decision every five minutes.

#### Connect the Business Event Stream {#pull-source}

The business event stream contains job metrics like the following record for `orders`.

```json
{
  "deployment_id": "orders",
  "event_id": 42,
  "current_parallelism": 4,
  "backpressure_ratio": 0.9
}
```

Key the stream by `deployment_id`. Since every input contains job metrics, the Action can
subscribe directly to `InputEvent`. When testing locally, keep the streaming job running
long enough for the timers to fire.

{{< tabs "pull-stream" >}}
{{< tab "Python" >}}
```python
outputs = (
    agents_env.from_datastream(
        business_events, key_selector=lambda msg: msg["deployment_id"]
    )
    .apply(JobOperationsAgent())
    .to_datastream()
)
```
{{< /tab >}}

{{< tab "Java" >}}
```java
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;

import java.util.Map;
```

```java
KeySelector<Map<String, Object>, String> key = msg -> (String) msg.get("deployment_id");
DataStream<Object> outputs = agentsEnv.fromDataStream(businessEvents, key)
        .apply(new JobOperationsAgent())
        .toDataStream();
```
{{< /tab >}}
{{< /tabs >}}

#### Submit a Scaling Proposal and Poll for a Decision {#pull-agent}

Your application provides two functions in the Python `approval_service` module or the
Java `ApprovalService` class.

- `submit_approval` (`submitApproval` in Java) submits the proposal. Reuse the original
  ticket for repeated submissions with the same `deployment_id` and `request_id`.
- `get_approval_status` (`getApprovalStatus` in Java) looks up the ticket and returns
  `PENDING`, `APPROVED`, or `DENIED`. Raise an exception if the query fails or the status
  is unknown.

{{< tabs "polling-approval" >}}
{{< tab "Python" >}}
```python
from datetime import datetime, timezone
from time import time_ns

from approval_service import get_approval_status, submit_approval
from flink_agents.api.agents.agent import Agent
from flink_agents.api.decorators import action
from flink_agents.api.events.event import Event, InputEvent, OutputEvent
from flink_agents.api.events.event_type import EventType
from flink_agents.api.runner_context import RunnerContext, TimerMode


POLL_MS = 5 * 60 * 1000
TIMEOUT_MS = 30 * 60 * 1000


def schedule_check(ctx, proposal):
    request_id = proposal["request_id"]
    next_ms = min(time_ns() // 1_000_000 + POLL_MS, proposal["deadline_ms"])
    ctx.register_timer_at(
        f"approval-check:{request_id}",
        datetime.fromtimestamp(next_ms / 1000, timezone.utc),
        Event(type="check_approval", attributes={"request_id": request_id}),
        TimerMode.TRIGGER_AFTER_CURRENT_RUN,
    )


class JobOperationsAgent(Agent):
    @action(EventType.InputEvent)
    @staticmethod
    def on_business_event(event: Event, ctx: RunnerContext) -> None:
        memory = ctx.short_term_memory
        if memory.get("pending_approval"):
            return

        metrics = InputEvent.from_event(event).input
        if metrics["backpressure_ratio"] < 0.8:
            return

        request_id = metrics["event_id"]
        deadline_ms = time_ns() // 1_000_000 + TIMEOUT_MS
        proposal = {
            "deployment_id": metrics["deployment_id"],
            "request_id": request_id,
            "operation": "update_parallelism",
            "arguments": {"parallelism": metrics["current_parallelism"] * 2},
            "deadline_ms": deadline_ms,
        }
        memory.set("pending_approval", proposal)
        submit_approval(proposal)
        schedule_check(ctx, proposal)

    @action("check_approval")
    @staticmethod
    def check_approval(event: Event, ctx: RunnerContext) -> None:
        memory = ctx.short_term_memory
        pending = memory.get("pending_approval")
        if not pending or pending["request_id"] != event.attributes["request_id"]:
            return

        deadline_ms = pending["deadline_ms"]
        status = "EXPIRED"
        if time_ns() // 1_000_000 < deadline_ms:
            status = get_approval_status(pending)
            if time_ns() // 1_000_000 >= deadline_ms:
                status = "EXPIRED"
            elif status == "PENDING":
                schedule_check(ctx, pending)
                return

        memory.set("pending_approval", None)
        ctx.send_event(OutputEvent(output={"status": status, "proposal": pending}))
```
{{< /tab >}}

{{< tab "Java" >}}
```java
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.EventType;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.annotation.Action;
import org.apache.flink.agents.api.context.RunnerContext;
import org.apache.flink.agents.api.context.TimerMode;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

public class JobOperationsAgent extends Agent {
    private static final long POLL_MS = Duration.ofMinutes(5).toMillis();
    private static final long TIMEOUT_MS = Duration.ofMinutes(30).toMillis();

    @Action(EventType.InputEvent)
    public static void onBusinessEvent(Event event, RunnerContext ctx) throws Exception {
        var memory = ctx.getShortTermMemory();
        if (memory.isExist("pending_approval")
                && memory.get("pending_approval").getValue() != null) {
            return;
        }

        Map<?, ?> metrics = (Map<?, ?>) InputEvent.fromEvent(event).getInput();
        if (((Number) metrics.get("backpressure_ratio")).doubleValue() < 0.8) {
            return;
        }

        long id = ((Number) metrics.get("event_id")).longValue();
        long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        int parallelism = ((Number) metrics.get("current_parallelism")).intValue();
        Map<String, Object> proposal = Map.of(
                "deployment_id", metrics.get("deployment_id"),
                "request_id", id,
                "operation", "update_parallelism",
                "arguments", Map.of("parallelism", parallelism * 2),
                "deadline_ms", deadline);
        memory.set("pending_approval", proposal);
        ApprovalService.submitApproval(proposal);
        scheduleCheck(ctx, proposal);
    }

    @Action("check_approval")
    public static void checkApproval(Event event, RunnerContext ctx) throws Exception {
        var memory = ctx.getShortTermMemory();
        Map<?, ?> pending = memory.isExist("pending_approval")
                ? (Map<?, ?>) memory.get("pending_approval").getValue() : null;
        long id = ((Number) event.getAttributes().get("request_id")).longValue();
        if (pending == null || ((Number) pending.get("request_id")).longValue() != id) {
            return;
        }

        long deadline = ((Number) pending.get("deadline_ms")).longValue();
        String status = "EXPIRED";
        if (System.currentTimeMillis() < deadline) {
            status = ApprovalService.getApprovalStatus(pending);
            if (System.currentTimeMillis() >= deadline) {
                status = "EXPIRED";
            } else if ("PENDING".equals(status)) {
                scheduleCheck(ctx, pending);
                return;
            }
        }

        memory.set("pending_approval", null);
        ctx.sendEvent(new OutputEvent(Map.of("status", status, "proposal", pending)));
    }

    private static void scheduleCheck(RunnerContext ctx, Map<?, ?> proposal) {
        long id = ((Number) proposal.get("request_id")).longValue();
        long deadline = ((Number) proposal.get("deadline_ms")).longValue();
        long next = Math.min(System.currentTimeMillis() + POLL_MS, deadline);
        ctx.registerTimerAt("approval-check:" + id, Instant.ofEpochMilli(next),
                new Event("check_approval", Map.of("request_id", id)),
                TimerMode.TRIGGER_AFTER_CURRENT_RUN);
    }
}
```
{{< /tab >}}
{{< /tabs >}}

If the first check returns `PENDING` and the second returns `APPROVED`, the Agent stops
polling and sends the approved proposal downstream.

## Practical Considerations

| Question | Recommendation |
| --- | --- |
| How do I preserve the deadline after recovery? | Reuse the original `deadline_ms`. If the checkpoint lacks the pending proposal, look up the original deadline in the approval system by business key and `request_id`. |
| What if a response arrives before the business event? | `union` does not guarantee ordering across streams. The example ignores unmatched responses. If you need to recover a decision during replay, look it up by request ID after restoring the proposal. |
| Can polling miss an approval just before the deadline? | Yes. The example requires the Agent to observe the decision before the deadline. If the time of the human decision matters, query once more at the deadline and check the recorded decision time. |
| How do I avoid applying a change twice? | Reuse the same ticket for retries with the same business key and request ID. Use an idempotency key when applying the change. See [Consistency]({{< ref "docs/operations/consistency" >}}). |
