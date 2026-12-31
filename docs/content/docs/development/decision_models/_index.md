---
title: Decision Models
weight: 8
type: docs
---
<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements. See the NOTICE file
distributed with this work for additional information
regarding copyright ownership. The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License. You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied. See the License for the
specific language governing permissions and limitations
under the License.
-->

# Decision Models

## Overview

Decision models classify input, estimate whether a condition is true, or score
it against an ordered scale. Use them for tasks such as ticket routing, content
review, and quality checks. Your application supplies the questions and decides
how to act on the answers.

{{< hint info >}}
The Java and Python decision model APIs are
[experimental]({{< ref "docs/development/api-stability" >}}) as of 1.0.0.
They can change in a minor or major release.
{{< /hint >}}

Configure a model through two named Resources:

| Resource | Purpose | Settings |
|---|---|---|
| **Connection** (`DECISION_MODEL_CONNECTION`) | Access a provider service. | Credentials, endpoint, timeout |
| **Setup** (`DECISION_MODEL`) | Select a model on that connection. | `connection` and `model` |

<span id="choose-a-provider"></span>
<span id="openai"></span>
<span id="alibaba-cloud-model-studio-bailian"></span>

See [Built-in Decision Model Providers]({{< ref "docs/development/decision_models/providers" >}})
for available services and configuration.

{{< hint info >}}
Built-in decision model providers currently have Python implementations only.
Java Agents can use them through
[Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

## Quick start

### Register a decision model

The example uses TypeSafe Jev. Set `TYPESAFE_API_KEY` in the job environment.
The setup is named `ticket_model`; `jev-latest` is the model selected at the
provider. Multiple setups can share a connection.

{{< tabs "Register a decision model" >}}
{{< tab "Python" >}}
```python
from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.decorators import decision_model_connection, decision_model_setup
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceName


class TicketAgent(Agent):
    @decision_model_connection
    @staticmethod
    def decision_server() -> ResourceDescriptor:
        return ResourceDescriptor(clazz=ResourceName.DecisionModel.TYPESAFE_CONNECTION)

    @decision_model_setup
    @staticmethod
    def ticket_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.DecisionModel.TYPESAFE_SETUP,
            connection="decision_server",
            model="jev-latest",
        )
```
{{< /tab >}}
{{< tab "Java" >}}
```java
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.DecisionModelConnection;
import org.apache.flink.agenticstreams.api.annotation.DecisionModelSetup;
import org.apache.flink.agenticstreams.api.decision.BaseDecisionModelSetup;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

public class TicketAgent extends Agent {
    @DecisionModelConnection
    public static ResourceDescriptor decisionServer() {
        return PythonResourceDescriptor.Builder.newBuilder(
                ResourceName.DecisionModel.Python.TYPESAFE_CONNECTION).build();
    }

    @DecisionModelSetup
    public static ResourceDescriptor ticketModel() {
        return ResourceDescriptor.Builder.newBuilder(BaseDecisionModelSetup.class.getName())
                .addInitialArgument("connection", "decisionServer")
                .addInitialArgument("model", "jev-latest")
                .build();
    }
}
```
{{< /tab >}}
{{< tab "YAML" >}}
```yaml
decision_model_connections:
  - name: decision_server
    type: python
    clazz: typesafe
decision_model_setups:
  - name: ticket_model
    type: python
    clazz: typesafe
    connection: decision_server
    model: jev-latest
```
{{< /tab >}}
{{< /tabs >}}

<span id="call-the-model"></span>

## Call a model

Choose direct calls for a short, sequential workflow where the same Action
needs the answer. Choose event-driven calls when you want the framework to
manage retries and recovery of model calls. Event-driven calls require a
separate response handler and correlation with the original request.

| Behavior | Direct calls | Event-driven calls |
|---|---|---|
| Result handling | The Action waits for `decide()` and uses its return value. | Emit `DecisionRequestEvent`; handle `DecisionResponseEvent` in another Action. |
| Retries | Provider retry settings apply; additional retry logic belongs to the application. | The built-in Action also applies [`model.max-retries` and `model.retry-wait-interval`]({{< ref "docs/operations/configuration" >}}). |
| Recovery | Calling `decide()` alone does not persist the result for replay. | With an Action State Store, persisted outcomes can be replayed. Calls whose outcomes were not persisted may run again. |
| Provider failure | Raises an exception in the calling Action. | Produces a failed response event after configured retries are exhausted. |

<span id="per-call-parameters"></span>

Optional `request_params` (`requestParams` in Java) supplies provider options for
one call, such as a timeout or images. It cannot override the model, input, or
questions. See [provider options]({{< ref "docs/development/decision_models/providers" >}}).

<span id="direct-python-call"></span>
<span id="use-from-a-python-action"></span>
<span id="calling-from-a-java-action"></span>

### Direct calls

Add the following Action method to `TicketAgent` from the registration example.
It reads the ticket from an `InputEvent`, calls the registered model, and emits
the decision result. Imports are omitted for brevity.

{{< tabs "Call a decision model" >}}
{{< tab "Python" >}}
```python
@action(InputEvent.EVENT_TYPE)
@staticmethod
def route_ticket(event: Event, ctx: RunnerContext) -> None:
    model = cast(
        BaseDecisionModelSetup,
        ctx.get_resource("ticket_model", ResourceType.DECISION_MODEL),
    )
    request = DecisionRequest(
        input=InputEvent.from_event(event).input,
        questions={
            "team": ChoiceQuestion(
                instructions="Which team should handle this ticket?",
                criteria={"billing": "Payments and refunds", "technical": "Product faults"},
            ),
        },
    )
    result = model.decide(request)
    ctx.send_event(OutputEvent(output=result.model_dump(mode="json")))
```
{{< /tab >}}
{{< tab "Java" >}}
```java
@Action(InputEvent.EVENT_TYPE)
public static void routeTicket(Event event, RunnerContext ctx) throws Exception {
    BaseDecisionModelSetup model = (BaseDecisionModelSetup)
            ctx.getResource("ticketModel", ResourceType.DECISION_MODEL);
    DecisionRequest request = new DecisionRequest(
            InputEvent.fromEvent(event).getInput(),
            Map.of("team", Question.choice(
                    Map.of("billing", "Payments and refunds", "technical", "Product faults"),
                    "Which team should handle this ticket?")));
    DecisionResult result = model.decide(request);
    ctx.sendEvent(new OutputEvent(result));
}
```
{{< /tab >}}
{{< /tabs >}}

### Event-driven calls

Use these two Action methods in `TicketAgent` instead of the Direct calls
Action. The first submits the ticket; the second handles the result. Imports
are omitted for brevity.

{{< tabs "Decision request and response events" >}}
{{< tab "Python" >}}
```python
@action(InputEvent.EVENT_TYPE)
@staticmethod
def request_decision(event: Event, ctx: RunnerContext) -> None:
    request = DecisionRequest(
        input=InputEvent.from_event(event).input,
        questions={
            "team": ChoiceQuestion(
                instructions="Which team should handle this ticket?",
                criteria={"billing": "Payments and refunds", "technical": "Product faults"},
            ),
        },
    )
    ctx.send_event(DecisionRequestEvent(model="ticket_model", request=request))


@action(DecisionResponseEvent.EVENT_TYPE)
@staticmethod
def handle_decision(event: Event, ctx: RunnerContext) -> None:
    response = DecisionResponseEvent.from_event(event)
    output = {"request_id": str(response.request_id)}
    if response.is_failed:
        output["error"] = response.error
    else:
        output["result"] = response.response.model_dump(mode="json")
    ctx.send_event(OutputEvent(output=output))
```
{{< /tab >}}
{{< tab "Java" >}}
```java
@Action(InputEvent.EVENT_TYPE)
public static void requestDecision(Event event, RunnerContext ctx) {
    DecisionRequest request = new DecisionRequest(
            InputEvent.fromEvent(event).getInput(),
            Map.of("team", Question.choice(
                    Map.of("billing", "Payments and refunds", "technical", "Product faults"),
                    "Which team should handle this ticket?")));
    ctx.sendEvent(new DecisionRequestEvent("ticketModel", request));
}

@Action(DecisionResponseEvent.EVENT_TYPE)
public static void handleDecision(Event event, RunnerContext ctx) {
    DecisionResponseEvent response = DecisionResponseEvent.fromEvent(event);
    if (response.isFailed()) {
        ctx.sendEvent(new OutputEvent(Map.of(
                "request_id", response.getRequestId().toString(),
                "error", response.getError())));
    } else {
        ctx.sendEvent(new OutputEvent(Map.of(
                "request_id", response.getRequestId().toString(),
                "result", response.getResponse())));
    }
}
```
{{< /tab >}}
{{< /tabs >}}

## Questions and results

A `DecisionRequest` contains shared `input` and at least one named question.
A successful `DecisionResult` contains an answer under each question's name.
You can mix all three question types in one request:

| Question | What to supply | Answer |
|---|---|---|
| `PredicateQuestion` | A condition in `instructions`, or true/false descriptions in `PredicateCriteria` | `PredicateAnswer.probability_true`: probability of true |
| `ChoiceQuestion` | `criteria` mapping string choices to descriptions | `ChoiceAnswer.choice` and probabilities for every choice |
| `ScoreQuestion` | `criteria` listing level descriptions from lowest to highest | `ScoreAnswer.score`, probabilities by level index, and `legend` containing the original descriptions |

- **Score**: For a `ScoreQuestion`, `score` expresses how the input rates on the
  ordered criteria, from `0` (the lowest level) to `number_of_levels - 1` (the
  highest level). The score can be fractional, indicating a rating between two levels.
- **Confidence**: Choice and Score answers may include `provider_confidence`,
  indicating the provider's confidence in the answer.
- **Refusal**: A provider may decline to answer a question and return
  `RefusalAnswer` with an optional reason instead of a decision.

Results may also include the model name, token usage, and provider metadata.

## Custom providers

Implement `BaseDecisionModelConnection.decide()` to return a `DecisionResult`,
and manage service connections in `open()` and `close()`. Return answers under
the requested question names, preserve their choices and score levels, and
raise errors for unsupported requests or invalid responses.
Use `BaseDecisionModelSetup` to select the connection and model.

## Next steps

<span id="images-with-bailian"></span>
<span id="sdk-requirements"></span>
<span id="provider-conversion-rules"></span>
<span id="request-limits"></span>

- [Built-in providers and Bailian images]({{< ref "docs/development/decision_models/providers" >}}).
- [Decision-based model routing]({{< ref "docs/development/calling-llms/model_routing#decision-model" >}}).

<span id="run-the-review-analysis-example"></span>

- Run the complete
  {{< gh_link file="python/flink_agentic_streams/examples/decision_models/decision_review_analysis_example.py" name="review analysis example" >}}
  after [setting up PyFlink]({{< ref "docs/get-started/setup" >}}).
  It uses all three question types and handles responses in a separate Action.
