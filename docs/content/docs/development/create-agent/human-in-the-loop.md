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

Flink Agentic Streams supports HITL through a combination of existing capabilities,
including Actions, Short-Term Memory, and timers. This guide shows how to combine
these capabilities to implement HITL in your application.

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

## Example Scenario – Scaling a Flink Job with Human Approval {#example-scenario}

To illustrate both approaches, this guide walks through a single example of a job
operations Agent that recommends scaling a Flink job and requests human approval
before applying any changes.

The `JobOperationsAgent` asks a chat model to analyze the job's metrics, recommend a
target parallelism, and explain its recommendation. For example, given a backpressure
ratio of 0.9, the model might suggest increasing parallelism from 4 to 8.

**Every increase requires human approval.** If the target exceeds the current parallelism,
the Agent saves the proposed change and the reason, then requests approval. The
application implements a downstream operator that applies the saved change only on
`APPROVED`.

In these examples, the Agent allows one pending request per deployment and ignores new
metrics for that deployment while it waits for a decision. Your application can choose
a different policy. For example, it can buffer incoming metrics, cancel a request when
backpressure subsides, or track multiple pending requests for the same key.

## Receive Responses Through an Input Stream {#push}

### Architecture

The Flink job reads business events and approval results from two sources. Combine the
streams with `DataStream.union` and partition the result by business key so the Agent can
retrieve the proposal when the decision arrives.

{{< img src="/fig/hitl/approval-stream.svg" width="680" alt="Business events and approval results are merged and keyed before reaching the Agent. The approval system writes the approver's decision to the result stream." >}}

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

Give each proposal a unique `request_id` within its business key. Reuse it when retrying
the same proposal. If the operation or any of its arguments change, request approval
again with a new ID.

In the scaling examples, each metric event has a unique numeric `event_id` within its
deployment. The Agent combines it with the operation and target parallelism to form a
string `request_id`. For event 42, a proposal to scale to 8 has the ID
`42:update_parallelism:8`. If the model recommends 12 on replay, the new proposal gets
`42:update_parallelism:12` and requires separate approval.

Save the ID and the context needed to resume the operation in
[Short-Term Memory]({{< ref "docs/development/memory/sensory_and_short_term_memory" >}}).
For a job change, this context can include the operation and its arguments. The examples
set the deadline to 30 minutes after the Agent first requests approval and store it as
`deadline_ms` in milliseconds since the Unix epoch.

{{< tabs "approval-memory" >}}
{{< tab "Python" >}}
```python
request_id = f"{event_id}:update_parallelism:{target_parallelism}"
ctx.short_term_memory.set("pending_approval", {
    "deployment_id": deployment_id,
    "request_id": request_id,
    "operation": "update_parallelism",
    "arguments": {"parallelism": target_parallelism},
    "deadline_ms": deadline_ms,
})
```
{{< /tab >}}

{{< tab "Java" >}}
```java
String requestId = eventId + ":update_parallelism:" + targetParallelism;
Map<String, Object> proposal = new HashMap<>();
proposal.put("deployment_id", deploymentId);
proposal.put("request_id", requestId);
proposal.put("operation", "update_parallelism");
proposal.put("arguments", new HashMap<>(Map.of("parallelism", targetParallelism)));
proposal.put("deadline_ms", deadlineMs);
ctx.getShortTermMemory().set("pending_approval", proposal);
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
Flink Agentic Streams processes inputs for the same key serially, so waiting for a human decision
blocks all later inputs for that key, including new business events and the response itself.

#### 3. Handle Approval Timeouts

##### Register a Timer

Before the Action returns, register a processing-time timer for the saved deadline. Use
`TRIGGER_AFTER_CURRENT_RUN` so the Agent can process inputs for the same key while the
timer is pending. The [timer API]({{< ref "docs/development/create-agent/actions#delayed-execution" >}})
is Experimental in Flink Agentic Streams 1.0.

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
    String requestId = (String) event.getAttributes().get("request_id");
    if (pending == null || !pending.get("request_id").equals(requestId)) {
        return;
    }

    memory.set("pending_approval", null);
    ctx.sendEvent(new OutputEvent(
            new HashMap<>(Map.of("status", "EXPIRED", "proposal", pending))));
}
```
{{< /tab >}}
{{< /tabs >}}

#### 4. Match the Response to the Original Proposal

When an `APPROVED` or `DENIED` reply arrives, read `pending_approval` for the current key.
Ignore the reply if no request is pending or the `request_id` differs. In the scaling
example, an approval for `42:update_parallelism:8` cannot authorize a change to 12.
Use the same data type for `request_id` in the approval request and the reply.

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
    String requestId = (String) reply.get("request_id");
    if (pending == null || !pending.get("request_id").equals(requestId)) {
        return;
    }

    String status = (String) reply.get("kind");
    long deadline = ((Number) pending.get("deadline_ms")).longValue();
    if (System.currentTimeMillis() >= deadline) {
        status = "EXPIRED";
    }

    ctx.cancelTimer("approval:" + requestId);
    memory.set("pending_approval", null);
    ctx.sendEvent(new OutputEvent(
            new HashMap<>(Map.of("status", status, "proposal", pending))));
}
```
{{< /tab >}}
{{< /tabs >}}

#### 5. Act on the Result

- **On approval**, verify that the operation is still appropriate before executing it
  with the saved arguments.
- **On rejection or timeout**, skip the operation.

### Example {#example-a-flink-job-operations-agent}

Both examples assume you have [registered a chat model]({{< ref "docs/development/create-agent/resources#programmatic-api" >}})
named `scaling_model` on the agents execution environment.

#### Connect the Business Event and Approval Result Streams

Assume both sources produce Python dictionaries or Java `Map<String, Object>` values
with the following fields.

| Input stream | `deployment_id` | `kind` | Other fields |
| --- | --- | --- | --- |
| Business events | `orders` | `BUSINESS_EVENT` | `event_id=42`, `current_parallelism=4`, `backpressure_ratio=0.9` |
| Approval results | `orders` | `APPROVED` or `DENIED` | `request_id="42:update_parallelism:8"` |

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

The first Action sends the current parallelism and backpressure ratio to the model.
The [chat request]({{< ref "docs/development/calling-llms/chat#chat-events" >}}) carries
the deployment and event IDs in its user context, outside the prompt. The next Action
reads those IDs from the response and the proposed parallelism and reason from the
model's [structured output]({{< ref "docs/development/calling-llms/structured-output" >}}).
It starts the approval window only if it requests an increase.
For how to preserve the original deadline during recovery, see
[Practical Considerations](#practical-considerations).

{{< tabs "human-approval" >}}
{{< tab "Python" >}}
```python
from datetime import datetime, timezone
from time import time_ns

from pydantic import BaseModel

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.decorators import action
from flink_agentic_streams.api.events.chat_event import ChatRequestEvent, ChatResponseEvent
from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.runner_context import RunnerContext, TimerMode


class ScalingAdvice(BaseModel):
    target_parallelism: int
    reason: str


class JobOperationsAgent(Agent):
    @action("type == EventType.InputEvent && input.kind == 'BUSINESS_EVENT'")
    @staticmethod
    def on_business_event(event: Event, ctx: RunnerContext) -> None:
        if ctx.short_term_memory.get("pending_approval"):
            return

        metrics = InputEvent.from_event(event).input
        prompt = (
            f"Flink job parallelism: {metrics['current_parallelism']}. "
            f"Backpressure ratio: {metrics['backpressure_ratio']}. "
            "Recommend a target parallelism and explain why. Keep the current "
            "value unless the metrics justify scaling up. Return JSON with "
            "target_parallelism (integer) and reason (string)."
        )
        ctx.send_event(ChatRequestEvent(
            model="scaling_model",
            messages=[ChatMessage.user(prompt)],
            output_schema=OutputSchema(output_schema=ScalingAdvice),
            user_context=metrics,
        ))

    @action(ChatResponseEvent.EVENT_TYPE)
    @staticmethod
    def on_recommendation(event: Event, ctx: RunnerContext) -> None:
        response = ChatResponseEvent.from_event(event)
        if response.is_failed:
            raise RuntimeError(response.error)

        metrics = response.user_context
        advice = ScalingAdvice.model_validate(response.structured_output)
        if advice.target_parallelism <= metrics["current_parallelism"]:
            return

        request_id = (
            f"{metrics['event_id']}:update_parallelism:{advice.target_parallelism}"
        )
        # Recomputing the deadline on replay can extend the approval window.
        # See Practical Considerations.
        deadline_ms = time_ns() // 1_000_000 + 30 * 60 * 1000
        proposal = {
            "deployment_id": metrics["deployment_id"],
            "request_id": request_id,
            "operation": "update_parallelism",
            "arguments": {"parallelism": advice.target_parallelism},
            "reason": advice.reason,
            "deadline_ms": deadline_ms,
        }
        ctx.short_term_memory.set("pending_approval", proposal)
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
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.context.TimerMode;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class JobOperationsAgent extends Agent {
    public static class ScalingAdvice {
        public int targetParallelism;
        public String reason;
    }

    @Action("type == EventType.InputEvent && input.kind == 'BUSINESS_EVENT'")
    public static void onBusinessEvent(Event event, RunnerContext ctx) throws Exception {
        var memory = ctx.getShortTermMemory();
        if (memory.isExist("pending_approval")
                && memory.get("pending_approval").getValue() != null) {
            return;
        }

        Map<?, ?> metrics = (Map<?, ?>) InputEvent.fromEvent(event).getInput();
        String prompt = "Flink job parallelism: " + metrics.get("current_parallelism")
                + ". Backpressure ratio: " + metrics.get("backpressure_ratio")
                + ". Recommend a target parallelism and explain why. Keep the current "
                + "value unless the metrics justify scaling up. Return JSON with "
                + "targetParallelism (integer) and reason (string).";
        ctx.sendEvent(new ChatRequestEvent("scaling_model", List.of(ChatMessage.user(prompt)))
                .withOutputSchema(ScalingAdvice.class)
                .withUserContext(Map.of(
                        "deployment_id", metrics.get("deployment_id"),
                        "event_id", metrics.get("event_id"),
                        "current_parallelism", metrics.get("current_parallelism"))));
    }

    @Action(EventType.ChatResponseEvent)
    public static void onRecommendation(Event event, RunnerContext ctx) throws Exception {
        ChatResponseEvent response = ChatResponseEvent.fromEvent(event);
        if (response.isFailed()) {
            throw new IllegalStateException(response.getError());
        }

        var metrics = response.getUserContext();
        ScalingAdvice advice = (ScalingAdvice) response.getStructuredOutput();
        if (advice.targetParallelism <= ((Number) metrics.get("current_parallelism")).intValue()) {
            return;
        }

        String requestId = metrics.get("event_id") + ":update_parallelism:"
                + advice.targetParallelism;
        // Recomputing the deadline on replay can extend the approval window.
        // See Practical Considerations.
        long deadline = System.currentTimeMillis() + 30 * 60 * 1000L;
        Map<String, Object> proposal = new HashMap<>();
        proposal.put("deployment_id", metrics.get("deployment_id"));
        proposal.put("request_id", requestId);
        proposal.put("operation", "update_parallelism");
        proposal.put("arguments", new HashMap<>(Map.of("parallelism", advice.targetParallelism)));
        proposal.put("reason", advice.reason);
        proposal.put("deadline_ms", deadline);
        ctx.getShortTermMemory().set("pending_approval", proposal);
        ctx.registerTimerAt("approval:" + requestId, Instant.ofEpochMilli(deadline),
                new Event("approval_timeout", Map.of("request_id", requestId)),
                TimerMode.TRIGGER_AFTER_CURRENT_RUN);
        ctx.sendEvent(new OutputEvent(
                new HashMap<>(Map.of("status", "PENDING", "proposal", proposal))));
    }

    @Action("type == EventType.InputEvent && input.kind in ['APPROVED', 'DENIED']")
    public static void onReply(Event event, RunnerContext ctx) throws Exception {
        Map<?, ?> reply = (Map<?, ?>) InputEvent.fromEvent(event).getInput();
        var memory = ctx.getShortTermMemory();
        Map<?, ?> pending = memory.isExist("pending_approval")
                ? (Map<?, ?>) memory.get("pending_approval").getValue() : null;
        String requestId = (String) reply.get("request_id");
        if (pending == null || !pending.get("request_id").equals(requestId)) {
            return;
        }

        String status = (String) reply.get("kind");
        long deadline = ((Number) pending.get("deadline_ms")).longValue();
        if (System.currentTimeMillis() >= deadline) {
            status = "EXPIRED";
        }

        ctx.cancelTimer("approval:" + requestId);
        memory.set("pending_approval", null);
        ctx.sendEvent(new OutputEvent(
                new HashMap<>(Map.of("status", status, "proposal", pending))));
    }

    @Action("approval_timeout")
    public static void onTimeout(Event event, RunnerContext ctx) throws Exception {
        var memory = ctx.getShortTermMemory();
        Map<?, ?> pending = memory.isExist("pending_approval")
                ? (Map<?, ?>) memory.get("pending_approval").getValue() : null;
        String requestId = (String) event.getAttributes().get("request_id");
        if (pending == null || !pending.get("request_id").equals(requestId)) {
            return;
        }

        memory.set("pending_approval", null);
        ctx.sendEvent(new OutputEvent(
                new HashMap<>(Map.of("status", "EXPIRED", "proposal", pending))));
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

{{< img src="/fig/hitl/approval-polling.svg" width="680" alt="The Agent receives keyed business events, submits approval requests, and sets a timer to check each pending request." >}}

### How the Agent Handles Approval {#pull-steps}

#### 1. Save the Proposal and Submit the Request {#pull-save}

Follow the same steps to [save the pending proposal](#save-proposal) and [submit the
approval request](#submit-request). If the approval system assigns a separate ticket ID,
store it alongside `request_id` in Short-Term Memory for subsequent queries.

#### 2. Register a Polling Timer {#pull-timer}

After submitting the request, register a
[processing-time timer]({{< ref "docs/development/create-agent/actions#delayed-execution" >}})
with `TRIGGER_AFTER_CURRENT_RUN` and return from the Action. The example schedules the next
check after the polling interval (`POLL_INTERVAL_MS`) or at the approval deadline, whichever comes first.

Use `CURRENT_RUN_WAIT_FOR_TRIGGER` for each poll if later inputs with the same key
should wait until the Agent receives a decision or the request times out.

{{< tabs "pull-timer-example" >}}
{{< tab "Python" >}}
```python
def schedule_check(ctx, proposal):
    request_id = proposal["request_id"]
    next_ms = min(time_ns() // 1_000_000 + POLL_INTERVAL_MS, proposal["deadline_ms"])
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
    String requestId = (String) proposal.get("request_id");
    long deadline = ((Number) proposal.get("deadline_ms")).longValue();
    long next = Math.min(System.currentTimeMillis() + POLL_INTERVAL_MS, deadline);
    ctx.registerTimerAt("approval-check:" + requestId, Instant.ofEpochMilli(next),
            new Event("check_approval", Map.of("request_id", requestId)),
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
    String requestId = (String) event.getAttributes().get("request_id");
    if (pending == null || !pending.get("request_id").equals(requestId)) {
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
    ctx.sendEvent(new OutputEvent(
            new HashMap<>(Map.of("status", status, "proposal", pending))));
}
```
{{< /tab >}}
{{< /tabs >}}

### Example {#pull-example}

Use the same [scaling scenario](#example-scenario) and `scaling_model` as above.
Here, `JobOperationsAgent` submits each proposed increase directly to the approval system
and polls for a decision every five minutes.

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

- `submit_approval` (`submitApproval` in Java) submits the proposal. For the same
  `deployment_id` and `request_id`, reuse the existing ticket only if the operation
  and arguments match the original proposal. Reject conflicting submissions.
- `get_approval_status` (`getApprovalStatus` in Java) looks up the ticket by
  `deployment_id` and `request_id` and returns `PENDING`, `APPROVED`, or `DENIED`.
  Raise an exception if the query fails or the status is unknown.

Reusing a ticket alone does not restore the Agent's original deadline. See
[Practical Considerations](#practical-considerations).

{{< tabs "polling-approval" >}}
{{< tab "Python" >}}
```python
from datetime import datetime, timezone
from time import time_ns

from approval_service import get_approval_status, submit_approval
from pydantic import BaseModel

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.decorators import action
from flink_agentic_streams.api.events.chat_event import ChatRequestEvent, ChatResponseEvent
from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.runner_context import RunnerContext, TimerMode


POLL_INTERVAL_MS = 5 * 60 * 1000
TIMEOUT_MS = 30 * 60 * 1000


def schedule_check(ctx, proposal):
    request_id = proposal["request_id"]
    next_ms = min(time_ns() // 1_000_000 + POLL_INTERVAL_MS, proposal["deadline_ms"])
    ctx.register_timer_at(
        f"approval-check:{request_id}",
        datetime.fromtimestamp(next_ms / 1000, timezone.utc),
        Event(type="check_approval", attributes={"request_id": request_id}),
        TimerMode.TRIGGER_AFTER_CURRENT_RUN,
    )


class ScalingAdvice(BaseModel):
    target_parallelism: int
    reason: str


class JobOperationsAgent(Agent):
    @action(EventType.InputEvent)
    @staticmethod
    def on_business_event(event: Event, ctx: RunnerContext) -> None:
        if ctx.short_term_memory.get("pending_approval"):
            return

        metrics = InputEvent.from_event(event).input
        prompt = (
            f"Flink job parallelism: {metrics['current_parallelism']}. "
            f"Backpressure ratio: {metrics['backpressure_ratio']}. "
            "Recommend a target parallelism and explain why. Keep the current "
            "value unless the metrics justify scaling up. Return JSON with "
            "target_parallelism (integer) and reason (string)."
        )
        ctx.send_event(ChatRequestEvent(
            model="scaling_model",
            messages=[ChatMessage.user(prompt)],
            output_schema=OutputSchema(output_schema=ScalingAdvice),
            user_context=metrics,
        ))

    @action(ChatResponseEvent.EVENT_TYPE)
    @staticmethod
    def on_recommendation(event: Event, ctx: RunnerContext) -> None:
        response = ChatResponseEvent.from_event(event)
        if response.is_failed:
            raise RuntimeError(response.error)

        metrics = response.user_context
        advice = ScalingAdvice.model_validate(response.structured_output)
        if advice.target_parallelism <= metrics["current_parallelism"]:
            return

        request_id = (
            f"{metrics['event_id']}:update_parallelism:{advice.target_parallelism}"
        )
        # Recomputing the deadline on replay can extend the approval window.
        # See Practical Considerations.
        deadline_ms = time_ns() // 1_000_000 + TIMEOUT_MS
        proposal = {
            "deployment_id": metrics["deployment_id"],
            "request_id": request_id,
            "operation": "update_parallelism",
            "arguments": {"parallelism": advice.target_parallelism},
            "reason": advice.reason,
            "deadline_ms": deadline_ms,
        }
        ctx.short_term_memory.set("pending_approval", proposal)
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
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.context.TimerMode;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class JobOperationsAgent extends Agent {
    public static class ScalingAdvice {
        public int targetParallelism;
        public String reason;
    }

    private static final long POLL_INTERVAL_MS = Duration.ofMinutes(5).toMillis();
    private static final long TIMEOUT_MS = Duration.ofMinutes(30).toMillis();

    @Action(EventType.InputEvent)
    public static void onBusinessEvent(Event event, RunnerContext ctx) throws Exception {
        var memory = ctx.getShortTermMemory();
        if (memory.isExist("pending_approval")
                && memory.get("pending_approval").getValue() != null) {
            return;
        }

        Map<?, ?> metrics = (Map<?, ?>) InputEvent.fromEvent(event).getInput();
        String prompt = "Flink job parallelism: " + metrics.get("current_parallelism")
                + ". Backpressure ratio: " + metrics.get("backpressure_ratio")
                + ". Recommend a target parallelism and explain why. Keep the current "
                + "value unless the metrics justify scaling up. Return JSON with "
                + "targetParallelism (integer) and reason (string).";
        ctx.sendEvent(new ChatRequestEvent("scaling_model", List.of(ChatMessage.user(prompt)))
                .withOutputSchema(ScalingAdvice.class)
                .withUserContext(Map.of(
                        "deployment_id", metrics.get("deployment_id"),
                        "event_id", metrics.get("event_id"),
                        "current_parallelism", metrics.get("current_parallelism"))));
    }

    @Action(EventType.ChatResponseEvent)
    public static void onRecommendation(Event event, RunnerContext ctx) throws Exception {
        ChatResponseEvent response = ChatResponseEvent.fromEvent(event);
        if (response.isFailed()) {
            throw new IllegalStateException(response.getError());
        }

        var metrics = response.getUserContext();
        ScalingAdvice advice = (ScalingAdvice) response.getStructuredOutput();
        if (advice.targetParallelism <= ((Number) metrics.get("current_parallelism")).intValue()) {
            return;
        }

        String requestId = metrics.get("event_id") + ":update_parallelism:"
                + advice.targetParallelism;
        // Recomputing the deadline on replay can extend the approval window.
        // See Practical Considerations.
        long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        Map<String, Object> proposal = new HashMap<>();
        proposal.put("deployment_id", metrics.get("deployment_id"));
        proposal.put("request_id", requestId);
        proposal.put("operation", "update_parallelism");
        proposal.put("arguments", new HashMap<>(Map.of("parallelism", advice.targetParallelism)));
        proposal.put("reason", advice.reason);
        proposal.put("deadline_ms", deadline);
        ctx.getShortTermMemory().set("pending_approval", proposal);
        ApprovalService.submitApproval(proposal);
        scheduleCheck(ctx, proposal);
    }

    @Action("check_approval")
    public static void checkApproval(Event event, RunnerContext ctx) throws Exception {
        var memory = ctx.getShortTermMemory();
        Map<?, ?> pending = memory.isExist("pending_approval")
                ? (Map<?, ?>) memory.get("pending_approval").getValue() : null;
        String requestId = (String) event.getAttributes().get("request_id");
        if (pending == null || !pending.get("request_id").equals(requestId)) {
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
        ctx.sendEvent(new OutputEvent(
                new HashMap<>(Map.of("status", status, "proposal", pending))));
    }

    private static void scheduleCheck(RunnerContext ctx, Map<?, ?> proposal) {
        String requestId = (String) proposal.get("request_id");
        long deadline = ((Number) proposal.get("deadline_ms")).longValue();
        long next = Math.min(System.currentTimeMillis() + POLL_INTERVAL_MS, deadline);
        ctx.registerTimerAt("approval-check:" + requestId, Instant.ofEpochMilli(next),
                new Event("check_approval", Map.of("request_id", requestId)),
                TimerMode.TRIGGER_AFTER_CURRENT_RUN);
    }
}
```
{{< /tab >}}
{{< /tabs >}}

If the first check returns `PENDING` and the second returns `APPROVED`, the Agent stops
polling and sends the approved proposal downstream.

## Practical Considerations

### Approval Timeout Semantics

Both examples use processing time. If the deadline is 10:30 and a human approves the
request at 10:29, the Agent still treats the request as expired if it processes the
result at 10:30 or later.

- **Input stream.** Delivery or processing delays can prevent the Agent from handling
  the approval before the deadline.
- **Polling.** A human may approve the request between the last poll and the deadline.
  At the deadline, the Agent marks the request as expired without checking again.

If the time of the human decision determines whether an approval is valid, check the
decision time recorded by the approval system against the original deadline before
expiring the request. Alternatively, let the approval system determine the final outcome.

### Failure Recovery

| Scenario | Recommendation |
| --- | --- |
| The model may recommend a different change when the same event is replayed. | Include the operation and its arguments in the [request ID](#save-proposal). If the model now recommends scaling to 12, request a new approval even if a human already approved scaling to 8. |
| The 30-minute approval window may restart if the checkpoint lacks the pending proposal. | When retrying the same proposal, look up the original ticket by business key and `request_id`. Use its original `deadline_ms` for both the timer and the deadline check. |
| The job recovers after the deadline, even though a human approved the request on time. | An overdue timer may fire before the approval result is replayed. Even if the result arrives first, the processing-time check will treat it as expired. If the decision time matters, check the recorded decision before acting on either event. |
| The approval result is replayed before the original business event. | In the input stream example, `union` does not guarantee ordering across streams. The Agent ignores replies without a matching pending request. Buffer unmatched replies or retrieve the decision from the approval system after restoring the proposal. |

### Other Considerations

| Scenario | Recommendation |
| --- | --- |
| Pending approval state may expire before the Agent processes the decision. | If you enable Short-Term Memory TTL, set it long enough to cover the approval window plus expected downtime and recovery time. |
| An approval request may be submitted more than once. | For the same business key and `request_id`, the approval system should check that the operation and arguments match. If they match, reuse the ticket and preserve its original deadline. Otherwise, reject the submission. |
| The downstream operator may receive the same approved change more than once. | The operator should ensure that applying the same approved change again has no additional effect. |

When an Action submits requests directly, [Durable Execution]({{< ref "docs/development/create-agent/actions#durable-execution" >}})
can avoid repeated calls during recovery by reusing saved results. This requires
checkpointing and an Action State Store. The approval system still needs to deduplicate
requests because the job can fail after the system creates a ticket but before Flink
Agentic Streams saves the result.
