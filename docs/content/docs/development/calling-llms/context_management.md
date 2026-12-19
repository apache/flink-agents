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
  not merged. For example, a request policy that sets only a limit for tool results
  turns masking off for that request.
- **Disabling**: `ContextManagementPolicy.disabled()` turns context management off for
  one request, whatever the Agent default is.

Set the Agent default on the environment or in the Flink YAML configuration file:

{{< tabs "Default Policy" >}}
{{< tab "Java" >}}
```java
Configuration config = agentsEnv.getConfig();
// Truncate tool results that are longer than 4000 characters.
config.set(ContextManagementOptions.TOOL_RESULTS_MAX_CHARS, 4000);
// Send the tool results of the last 3 rounds, and placeholders for older ones.
config.set(ContextManagementOptions.TOOL_RESULTS_KEEP_LAST_ROUNDS, 3);
```
{{< /tab >}}
{{< tab "YAML" >}}
```yaml
agent:
  context-management:
    tool-results:
      max-chars: 4000
      keep-last-rounds: 3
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

### Tool Result Masking

Tool result masking sends the tool results of the most recent rounds only. A round is
one model reply that calls tools, together with the results of those calls. A result
of an older round is replaced by a placeholder that reports how many characters were
removed. The tool call is kept, so the model still sees which tool it called and with
which arguments.

| Agent option | Request policy | Type | Description |
| --- | --- | --- | --- |
| `context-management.tool-results.keep-last-rounds` | `toolResultKeepLastRounds(int)` | int | Number of most recent rounds whose tool results are sent to the model. Must be at least `1`. |
| `context-management.tool-results.mask-step-rounds` | `toolResultMaskStepRounds(int)` | int | Number of rounds that are masked at a time, see [Masking in Steps](#masking-in-steps). Must be at least `1`. Defaults to `1`. Requires `keep-last-rounds`. |

A value below the minimum is rejected, and so is `mask-step-rounds` without
`keep-last-rounds`.

For example, a request has called tools in three rounds. With `keep-last-rounds` set
to 2, the next model call is sent:

```text
user:       Which open orders are late?
assistant:  search(status=open)
tool:       [Tool result omitted by context management: 2291 characters]
assistant:  lookup(order=1003)
tool:       order=1003 status=shipped carrier=ups eta=2026-03-02
assistant:  lookup(order=1017)
tool:       order=1017 status=shipped carrier=dhl eta=2026-02-27
```

A reply that calls several tools is one round, with all its results. Every round
counts, including a round whose results are not masked, such as one that loads a
skill. Rounds in the messages a request is created with count like the rounds of its
own tool loop.

When both strategies are set, masking is applied first. A result is truncated while
its round is among the most recent ones, and replaced by a placeholder after that. A
placeholder is never truncated.

#### Masking in Steps

By default, every new round masks one more round. The model input then changes in
the middle of the conversation on every model call, and a provider's prompt cache
can reuse only the messages before the change.

`mask-step-rounds` masks several rounds at a time. With `keep-last-rounds: 2` and
`mask-step-rounds: 3`:

| Rounds of the request so far | Rounds that are masked |
| --- | --- |
| 1 to 4 | 0 |
| 5 to 7 | 3 |
| 8 to 10 | 6 |

Between two steps, every model call starts with the messages of the call before it,
unchanged. In return, more rounds keep their results: up to `keep-last-rounds` +
`mask-step-rounds` - 1.

## Behavior and Limitations

- **Information loss**: The model does not receive the removed part. When it calls the
  tool again with the same arguments, it is sent the same truncated result. Choose a
  limit that fits what your tools normally return, and prefer tools that take a
  filter, a range, or a page. A masked result is not sent again either: when the
  model needs its content, it has to call the tool again. Use masking for requests
  whose later rounds do not depend on the content of earlier results, for example a
  request that works through a list item by item. A model that needs several earlier
  results at once can keep calling the tools again, so set a
  [loop budget]({{< ref "docs/development/calling-llms/chat#loop-budgets" >}}) for
  such requests.
- **Context window**: The limit applies to each tool result, not to the whole model
  input, and a masked round still adds its tool call and a placeholder. A request
  with many tool calls, or with long system, user, or assistant messages, can still
  exceed the model's context window. A
  [loop budget]({{< ref "docs/development/calling-llms/chat#loop-budgets" >}}) bounds
  the number of turns. Its closing turn is sent the same placeholders and cannot call
  a tool, so the final answer is written from the results of the last rounds.
- **Text only**: Only the text of a tool result is counted and truncated. An image or
  a document in a tool result is kept. Masking removes the whole result, and the
  placeholder counts what else was removed: `2291 characters, 1 media block]`.
- **Short and failed results**: A text result that is not longer than its placeholder
  is not masked. The placeholder of a failed tool call starts with
  `[Failed tool result omitted`.
- **Skill instructions**: The result of the built-in `load_skill` tool is the
  instructions of a [skill]({{< ref "docs/development/calling-llms/skills" >}}), which
  the model has to keep following. It is never truncated or masked. The output of a
  command that a skill runs with the `bash` tool is treated like any other tool
  result.
- **Model routing**: A policy is applied before
  [routing]({{< ref "docs/development/calling-llms/model_routing" >}}). The routing
  strategy, every model that is tried, and the quality signals of an escalation see
  the same processed messages. A quality signal cannot check an answer against a tool
  result that was masked.
- **Sub-agents**: The outcome of a
  [sub-agent]({{< ref "docs/development/multi-agent/subagents" >}}) call comes back as
  a tool result and is truncated or masked like one. The chat requests of an internal
  sub-agent are requests of their own: they use the Agent default, not the policy of
  the calling request.
