---
title: "Deployment Routing"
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

## Overview

A **deployment routing connection** is a chat model connection that stands for
several connections to the same model, for example one model deployed in several
regions or accounts. Each call goes to one of these **member** connections. When
a member fails, the call fails over to the next one, and the failed member is
tried last for a while.

A chat model setup uses it like any other connection: it names the deployment
routing connection in `connection`. The setup, its prompt and tools, and the
rest of the Agent stay the same.

{{< hint info >}}
Deployment routing chooses between deployments of **one** model. To choose
between different models, use a
[model router]({{< ref "docs/development/calling-llms/model_routing" >}}).
The two work together: a setup that uses a deployment routing connection can be
a router candidate.
{{< /hint >}}

{{< hint info >}}
The deployment routing connection is a Java implementation and is experimental.
Declare it in a Java job with the Java API, or in YAML with `type: java`. Python
jobs are not supported yet.
{{< /hint >}}

## Declare a Deployment Routing Connection

Register the member connections first. Then register the deployment routing
connection with the names of its members, and name it in the setup. The example
routes over two OpenAI-compatible endpoints that serve the same model:

{{< tabs "Declare a Deployment Routing Connection" >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    @ChatModelConnection
    public static ResourceDescriptor primary() {
        return ResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION)
                .addInitialArgument("api_key", System.getenv("PRIMARY_API_KEY"))
                .addInitialArgument("api_base_url", "https://primary.example.com/v1")
                .addInitialArgument("max_retries", 0)
                .build();
    }

    @ChatModelConnection
    public static ResourceDescriptor backup() {
        return ResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION)
                .addInitialArgument("api_key", System.getenv("BACKUP_API_KEY"))
                .addInitialArgument("api_base_url", "https://backup.example.com/v1")
                .addInitialArgument("max_retries", 0)
                .build();
    }

    @ChatModelConnection
    public static ResourceDescriptor deployments() {
        return ResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.DEPLOYMENT_ROUTING_CONNECTION)
                .addInitialArgument("members", List.of("primary", "backup"))
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor chatModel() {
        return ResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP)
                .addInitialArgument("connection", "deployments")
                .addInitialArgument("model", "gpt-4o-mini")
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< tab "YAML" >}}
```yaml
chat_model_connections:
  - name: primary
    clazz: openai_completions
    type: java
    api_key: <primary api key>
    api_base_url: https://primary.example.com/v1
    max_retries: 0
  - name: backup
    clazz: openai_completions
    type: java
    api_key: <backup api key>
    api_base_url: https://backup.example.com/v1
    max_retries: 0
  - name: deployments
    clazz: deployment_routing
    type: java
    members: [primary, backup]

chat_model_setups:
  - name: chat_model
    clazz: openai_completions
    type: java
    connection: deployments
    model: gpt-4o-mini
```
{{< /tab >}}

{{< /tabs >}}

### Parameters

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `members` | List\<String\> | Required | Names of the chat model connections to route to. The declared order is the order of the `priority` strategy. |
| `strategy` | String | `"priority"` | How the first member of a call is chosen: `priority`, `round_robin` or `weighted`. See [Strategies](#strategies). |
| `weights` | Map\<String, Integer\> | `1` for each member | Weight of each member for the `weighted` strategy, a positive integer. |
| `models` | Map\<String, String\> | None | Model name to send to a member in place of the setup's `model`, for a deployment that names the model differently. |
| `cooldown` | Duration / String / Number | `Duration.ofSeconds(30)` | How long a failed member is tried last, in [duration format]({{< ref "docs/operations/configuration#duration-values" >}}); `0` disables cooldowns. Integers and unitless integer strings are interpreted as milliseconds. |

A parameter that is not in this table is rejected, so a misspelled name is not
silently ignored.

A member must be a Java chat model connection that the Agent can use; in YAML,
declare the members with `type: java` as well. A Python connection is rejected
as a member, and so is another deployment routing connection. The members are
checked when the connection is first used, not when the job is submitted. If one
of them cannot be created, the connection cannot be used.

The members are expected to serve the same model in compatible versions, so that
an answer does not depend on which member gave it. They are also expected to
take the same request parameters. The parameters of the chat model setup go to
every member as they are, apart from `model`, and a connection of another
provider can ignore a parameter it does not know, for example a token limit.
So use members of the provider that the setup is written for.

## How a Call Is Routed

1. The strategy chooses the member to try first. The order of the members is
   fixed when the call starts, with one exception: a member that another call
   is trying again after its cooldown is moved behind the members that are left.
2. If a member fails, the next member is called with the same request. Each
   member is called at most once per call, and there is no wait between members.
3. The first answer is returned.
4. If every member fails, the call fails with the error of the member that was
   tried first, and this is the error that the chat response reports. The errors
   of the other members are attached to it as suppressed exceptions.

### Strategies

| Strategy | Order in which the members are tried |
|----------|--------------------------------------|
| `priority` | The declared order. The first member takes every call while it answers. |
| `round_robin` | Each call starts one member further in the declared order, so the calls are spread evenly. |
| `weighted` | The first member is chosen in proportion to `weights`. The other members follow from the highest weight down. |

### Cooldown

A member that failed while another member answered the same call starts a
cooldown when that answer arrives. Any failure counts; its cause is not
examined. During its cooldown the member is tried after all other members. So a
cooldown lowers a member's priority and does not exclude it: a call never fails
only because members are cooling down. When several members are in a cooldown,
the one whose cooldown ends first is tried first. An answer from a cooling
member ends its cooldown.

Calls overlap, and an answer or a failure can arrive long after its call
started. So what counts is when the call to the member started: an answer ends
a cooldown only when its call started after the failed one, and a failure
starts no cooldown when the member has since answered a call that started
later.

When a cooldown ends, the member is back in its usual place. Until it has
answered, only one call at a time tries it, and the other calls try it last.
This keeps a member that still hangs from delaying every call that gets to it.
A member is never excluded, though: a call that has no other member left calls
it all the same, so when the other members fail too, several calls can wait for
the same member.

When every member fails the same call, no cooldown starts, because the request
itself may be the cause, for example a request that is too long. The next call
tries every member again.

The cooldown state is kept in memory for each parallel subtask. It is not part
of a checkpoint, so after a restart no member is cooling down, and parallel
subtasks learn about a failing member separately. A warning is logged when a
cooldown starts. Every failure of a member is logged at debug level, also when
every member fails: turn on debug logging for the connection class to see why
each member failed.

### Retries and Timeouts

Retries can happen on three levels:

- **Inside a member.** Most provider connections retry a failed request
  themselves, for example `max_retries` on the OpenAI and Anthropic connections.
  These retries run before the call fails over. For a faster failover, set the
  retries of the members to `0`, as in the example above.
- **Across members.** The deployment routing connection calls each member once.
- **The whole call.** The framework's
  [`model.max-retries`]({{< ref "docs/operations/configuration#model-calls-tools-and-retries" >}})
  option repeats the whole call, which tries the members again.

The members are tried one after another, so one call can take as long as the
timeouts of all members together. Set the member timeouts with that in mind.

### Structured Output

A request goes native only when it would go native with every member. If one
member is not recommended for native output, `AUTO` uses the prompt path. If one
member cannot carry the schema, `AUTO` and `PROMPT` use the prompt path, and
`NATIVE` fails; a debug log line names that member. See
[Structured Output]({{< ref "docs/development/calling-llms/structured-output#choose-a-strategy" >}})
for the strategies.

### Result Metadata

The `ChatResult` of a routed call has a `deployment_routing` entry in its
metadata:

| Key | Value |
|-----|-------|
| `member` | Name of the member that answered. |
| `failed_members` | Names of the members that failed before it in the same call. |

With native structured output the framework makes a second call that formats
the answer, and the entry is the one of that call.

Token metrics use the model name that the answering member returned.

## Example

{{< gh_link file="examples/src/main/java/org/apache/flink/agents/examples/DeploymentRoutingExample.java" name="`DeploymentRoutingExample`" >}}
routes one chat model over two Ollama servers, the first of which is not
running, and prints which member answered each request.
