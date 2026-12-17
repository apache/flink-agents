---
title: "Context Management"
weight: 9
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

As a conversation grows, sending the full history on every model call increases token
usage and puts pressure on the model's context window. Tool results are a common
cause: every result is sent again on each later model call of the
[tool loop]({{< ref "docs/development/calling-llms/chat#built-in-events-and-actions" >}}).

Context management lets you configure a policy that controls the conversation content
sent to the model. A policy changes only the model input. The full conversation
history of the request is preserved.

Context management is disabled by default. Without a policy, the model is sent the
full conversation.

{{< hint info >}}
Context management is currently supported for Java Agents only. Python Agents do not
apply a policy yet.
{{< /hint >}}

## Configure a Policy

A policy can be configured at two levels:

- **Agent default**: The `context-management.*` options define the default policy for
  every chat request of an Agent.
- **Per request**: A `ContextManagementPolicy` set on a `ChatRequestEvent` applies to
  that request, on every model call of its tool loop.

The two levels combine as follows:

- **Inheritance**: A request without its own policy uses the Agent default.
- **Replacement**: A request policy replaces the Agent default as a whole. The two are
  not merged.
- **Disabling**: `ContextManagementPolicy.disabled()` turns context management off for
  one request, whatever the Agent default is.

Set the Agent default on the environment or in the Flink YAML configuration file:

{{< tabs "Default Policy" >}}
{{< tab "Java" >}}
```java
Configuration config = agentsEnv.getConfig();
// Truncate tool results that are longer than 4000 characters.
config.set(ContextManagementOptions.TOOL_RESULTS_MAX_CHARS, 4000);
```
{{< /tab >}}
{{< tab "YAML" >}}
```yaml
agent:
  context-management:
    tool-results:
      max-chars: 4000
```
{{< /tab >}}
{{< /tabs >}}

Set a policy on a request, or disable context management for it:

```java
ContextManagementPolicy policy =
        ContextManagementPolicy.builder().toolResultMaxChars(2000).build();
// Or ContextManagementPolicy.disabled(), to send this request the full conversation.
ChatRequestEvent request =
        new ChatRequestEvent(
                        "reviewModel",
                        List.of(ChatMessage.user("Summarize the open orders.")))
                .withContextManagement(policy);

// Send it as a chat event, or pass it to ctx.chat.
ctx.sendEvent(request);
```

## Supported Strategies

### Tool Result Truncation

Tool result truncation limits how many characters of each tool result are sent to the
model. A longer result is truncated in the middle: its beginning and its end are kept,
and a marker reports how many characters were removed.

| Agent option | Request policy | Type | Description |
| --- | --- | --- | --- |
| `context-management.tool-results.max-chars` | `toolResultMaxChars(int)` | int | Maximum characters sent to the model per tool result. Must be at least `100`. |

A value below the minimum is rejected. An invalid option fails the job when it is
submitted, and an invalid request policy fails when it is built.

For example, a tool returns 60 orders, 2,291 characters in total:

```text
order=1001 status=open total=47.00
order=1002 status=returned total=54.00
order=1003 status=shipped total=61.00
...
order=1059 status=returned total=453.00
order=1060 status=shipped total=460.00
```

With a limit of 200, the model is sent:

```text
order=1001 status=open total=47.00
order=1002 status=returned total=54.00
order=100
...[2126 characters truncated]...
.00
order=1059 status=returned total=453.00
order=1060 status=shipped total=460.00
```

The truncated result, marker included, is never longer than the limit. Characters are
counted as Unicode code points, not as bytes or tokens.

## Behavior and Limitations

- **Information loss**: The model does not receive the removed part. When it calls the
  tool again with the same arguments, it is sent the same truncated result. Choose a
  limit that fits what your tools normally return, and prefer tools that take a
  filter, a range, or a page.
- **Context window**: The limit applies to each tool result, not to the whole model
  input. A request with many tool calls, or with long system, user, or assistant
  messages, can still exceed the model's context window. A
  [loop budget]({{< ref "docs/development/calling-llms/chat#loop-budgets" >}}) bounds
  the number of turns.
- **Text only**: Only the text of a tool result is counted and truncated. An image or
  a document in a tool result is kept.
- **Skill instructions**: The result of the built-in `load_skill` tool is the
  instructions of a [skill]({{< ref "docs/development/calling-llms/skills" >}}), which
  the model has to keep following. It is never truncated. The output of a command
  that a skill runs with the `bash` tool is truncated like any other tool result.
- **Sub-agents**: The outcome of a
  [sub-agent]({{< ref "docs/development/multi-agent/subagents" >}}) call comes back as
  a tool result and is truncated like one. The chat requests of an internal sub-agent
  are requests of their own: they use the Agent default, not the policy of the
  calling request.
