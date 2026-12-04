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

A chat request that uses tools sends its whole conversation to the model on every
call of the [tool loop]({{< ref "docs/development/calling-llms/chat#built-in-events-and-actions" >}}),
including every earlier tool result. A large tool result is sent again with each
later call. It costs more each time, and it can exceed the model's context window.

A **context management policy** bounds what the built-in chat Action sends to the
model. It has one setting: the maximum number of characters of a tool result. A
longer result is cut in the middle, see [Tool Result Truncation](#tool-result-truncation).

A policy changes only what the model is sent. The conversation the framework keeps
for the request stays complete. Context management is off by default: without a
policy the model is sent every tool result in full.

{{< hint info >}}
Context management is applied by the built-in chat Action of Java Agents. The chat
Action of Python Agents does not apply it yet. The option is still checked when the
job of a Python Agent is submitted.
{{< /hint >}}

## Declare the Default Policy

The `context-management.tool-results.max-chars` option declares the default policy
of every chat request of an Agent. Set it on the environment or in the Flink YAML
configuration file.

{{< tabs "Default Policy" >}}
{{< tab "Java" >}}
```java
Configuration config = agentsEnv.getConfig();
// Cut tool results that are longer than 4000 characters.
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

The smallest limit is 100. A value below it, `0` included, or one that is not an
integer, fails the job when it is submitted. The message names the option. To send
tool results in full, leave the option unset.

## Set a Policy on a Request

A chat request can carry its own policy. It replaces the default policy for that
request, for every model call of its tool loop.
`ContextManagementPolicy.disabled()` switches context management off for one
request.

```java
// Or ContextManagementPolicy.disabled(), to send this request every tool result in
// full, whatever the Agent's option is.
ContextManagementPolicy policy =
        ContextManagementPolicy.builder().toolResultMaxChars(2000).build();
ChatRequestEvent request =
        new ChatRequestEvent(
                        "reviewModel",
                        List.of(ChatMessage.user("Summarize the open orders.")))
                .withContextManagement(policy);

// Send it as a chat event, or pass it to ctx.chat.
ctx.sendEvent(request);
```

## Tool Result Truncation

A tool result with more characters than the limit is cut in the middle. Its
beginning and its end are kept, and a marker tells the model how much is missing:

```text
account=7 amount=70 audit=xxxxxxxxxxxxxxxx
...[2035 characters truncated]...
xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx
```

- The text of a cut result, marker included, is never longer than the limit.
- Sizes are counted in characters (Unicode code points), not in bytes or tokens.
- Only the text of a result counts and is cut. An image or a document in a tool
  result is kept, and text that follows it still follows it.
- The result of the built-in `load_skill` tool is the instructions of a
  [skill]({{< ref "docs/development/calling-llms/skills" >}}), which the model has to
  keep following. It is never cut. The output of a command that a skill runs with
  the `bash` tool is cut like every tool result.
- The limit applies to the results of the request's own tool loop, and to tool
  results in the messages the request was created with.
- The messages of a [prompt]({{< ref "docs/development/calling-llms/prompts" >}})
  that is bound to the chat model are not part of the request: a tool result in
  such a prompt is sent as the prompt renders it. A result of the request whose call
  is not in the request, but in such a prompt for example, is sent as it is too,
  because it may be the instructions of a skill.
- A result is cut in the same way on every model call, so the earlier messages of the
  input do not change from one call to the next.
- The closing turn of a [loop budget]({{< ref "docs/development/calling-llms/chat#loop-budgets" >}})
  is a model call of the request: it is sent the same cut results.
- When the model calls a [sub-agent]({{< ref "docs/development/multi-agent/subagents" >}}),
  the outcome comes back as a tool result and is cut like one. The chat requests of
  an internal sub-agent are requests of their own: the Agent's option applies to
  them, and the policy of the calling request does not.

## Limitations

- The model is not given the part that was cut. When it calls the tool again with the
  same arguments, it is sent the same cut result. Choose a limit that fits what the
  tools normally return, and prefer tools that take a filter, a range or a page.
- The limit is for one tool result, not for the request. A request with many tool
  calls can still exceed the model's context window. A
  [loop budget]({{< ref "docs/development/calling-llms/chat#loop-budgets" >}}) bounds
  the number of its turns.
- Only tool results are cut. System, user and assistant messages are sent as they
  are, so a request whose other messages exceed the model's context window still
  fails.
- With a [model router]({{< ref "docs/development/calling-llms/model_routing" >}}),
  the policy is applied before the route is resolved. The routing strategy decides
  on the messages the model will be sent, every candidate of a model call is sent
  the same messages, and the quality signals of an escalation judge an answer by
  them. A strategy that routes by a tool result sees the cut result.
