---
title: "Hooks"
weight: 10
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

A hook is a named function bound to a resource and a hook point. Its single
parameter and return value must have the same declared context type.
Return the context you receive. Its update methods modify it in place and
return the same context for chaining.

Flink Agents supports hooks before and after tool calls and calls to a chat
model setup. For YAML registration and binding, see
[Hook declarations]({{< ref "docs/development/create-agent/yaml#hook-declarations" >}}).

## Tool Call Hooks

Use `ToolHookContext` to access the tool request and result. Tools support
two hook points, `ToolHookPoint.PRE_CALL` and `ToolHookPoint.POST_CALL`.

### Declaration API

Register the shared `ollama_server` connection from the
[Resources example]({{< ref "docs/development/create-agent/resources#programmatic-api" >}}).
Add `search` to the chat model setup's `tools` list so the model can request it.

When the model calls `search` with `"  Flink  "`, the pre-hook trims the query
and the post-hook formats the tool result as `"Result: Apache Flink"`. The
pre-hook rejects blank queries.

Declare hooks as static methods on the agent. In Java, both the class and the
methods must be public. Common imports and Flink job setup are omitted.

{{< tabs "Declare tool hooks" >}}
{{< tab "Python" >}}
```python
from flink_agents.api.decorators import chat_model_setup, hook, tool
from flink_agents.api.hooks import ToolHookContext
from flink_agents.api.tools import ToolResponse


class SearchAgent(Agent):
    @hook
    @staticmethod
    def prepare(ctx: ToolHookContext) -> ToolHookContext:
        query = ctx.request.kwargs["query"].strip()
        if not query:
            return ctx.reject_tool_call("Empty query")
        ctx.replace_arguments(
            args=ctx.request.args, kwargs={**ctx.request.kwargs, "query": query}
        )
        return ctx

    @hook
    @staticmethod
    def format_result(ctx: ToolHookContext) -> ToolHookContext:
        if ctx.result.is_error():
            return ctx
        return ctx.set_result(ToolResponse.text(f"Result: {ctx.result.get_text()}"))

    @tool(pre_hooks=["prepare"], post_hooks=["format_result"])
    @staticmethod
    def search(query: str) -> str:
        """Look up a topic by name."""
        return {"Flink": "Apache Flink"}.get(query, "No match")

    @chat_model_setup
    @staticmethod
    def search_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OLLAMA_SETUP,
            connection="ollama_server",
            model="qwen3:8b",
            tools=["search"],
        )
```
{{< /tab >}}

{{< tab "Java" >}}
```java
import org.apache.flink.agents.api.annotation.ChatModelSetup;
import org.apache.flink.agents.api.annotation.Hook;
import org.apache.flink.agents.api.annotation.Tool;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.tools.ToolResponse;

public class SearchAgent extends Agent {
    @Hook
    public static ToolHookContext prepare(ToolHookContext ctx) {
        ToolParameters args = ctx.getRequest().getParameters();
        String query = args.getParameter("query", String.class).strip();
        if (query.isEmpty()) {
            return ctx.rejectToolCall("Empty query");
        }
        args.addParameter("query", query);
        return ctx;
    }

    @Hook
    public static ToolHookContext formatResult(ToolHookContext ctx) {
        if (ctx.getResult().isError()) {
            return ctx;
        }
        return ctx.setResult(ToolResponse.text("Result: " + ctx.getResult().getText()));
    }

    @Tool(
            description = "Look up a topic by name.",
            preHooks = "prepare",
            postHooks = "formatResult")
    public static String search(@ToolParam(name = "query") String query) {
        return Map.of("Flink", "Apache Flink").getOrDefault(query, "No match");
    }

    @ChatModelSetup
    public static ResourceDescriptor searchModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_SETUP)
                .addInitialArgument("connection", "ollama_server")
                .addInitialArgument("model", "qwen3:8b")
                .addInitialArgument("tools", List.of("search"))
                .build();
    }
}
```
{{< /tab >}}
{{< /tabs >}}

Use `search_model` (Python) or `searchModel` (Java) in the
[chat request example]({{< ref "docs/development/calling-llms/chat#usage-example" >}}).
The [built-in tool loop]({{< ref "docs/development/calling-llms/chat#built-in-events-and-actions" >}})
runs the hooks whenever the model requests `search`.

### Programmatic API

To reuse these hooks, bind them to an existing `search` tool that accepts
a string argument named `query` and returns text.

{{< tabs "Register tool hooks" >}}
{{< tab "Python" >}}
```python
from flink_agents.api.hooks import Hook, HookTarget, ToolHookPoint

agent.add_resource(
    "prepare", ResourceType.HOOK, Hook.from_callable(SearchAgent.prepare)
)
agent.add_resource(
    "format_result", ResourceType.HOOK, Hook.from_callable(SearchAgent.format_result)
)
target = HookTarget.tools(["search"])
agent.add_hooks(target, hook_point=ToolHookPoint.PRE_CALL, hooks=["prepare"])
agent.add_hooks(target, hook_point=ToolHookPoint.POST_CALL, hooks=["format_result"])
```
{{< /tab >}}

{{< tab "Java" >}}
```java
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.hooks.HookTarget;
import org.apache.flink.agents.api.hooks.ToolHookContext;
import org.apache.flink.agents.api.hooks.ToolHookPoint;

var prepare = SearchAgent.class.getMethod("prepare", ToolHookContext.class);
var format = SearchAgent.class.getMethod("formatResult", ToolHookContext.class);
agent.addResource("prepare", ResourceType.HOOK, Hook.fromMethod(prepare));
agent.addResource("formatResult", ResourceType.HOOK, Hook.fromMethod(format));
var target = HookTarget.tools(List.of("search"));
agent.addHooks(target, ToolHookPoint.PRE_CALL, List.of("prepare"));
agent.addHooks(target, ToolHookPoint.POST_CALL, List.of("formatResult"));
```
{{< /tab >}}
{{< /tabs >}}

#### Selecting Tools

Use `HookTarget` to select tools visible to the agent. A binding does not
add tools to a model or grant permission to call them.

| Selection | Python | Java |
|---|---|---|
| All tools | `HookTarget.all_tools()` | `HookTarget.allTools()` |
| Exact names | `HookTarget.tools(["search", "lookup"])` | `HookTarget.tools(List.of("search", "lookup"))` |
| Name pattern | `HookTarget.tools_matching("list_.*")` | `HookTarget.toolsMatching("list_.*")` |
| MCP server | `HookTarget.mcp_tools("github")` | `HookTarget.mcpTools("github")` |

Patterns match the full tool resource name. For cross-language agents,
choose expressions that match the same names in Java and Python.

At startup, Flink Agents discovers MCP tools, then validates bindings.
An unknown MCP server or a missing tool named explicitly in a binding
causes startup to fail. A pattern may match no tools.
Flink Agents resolves matching bindings when the agent retrieves a tool.

#### Binding Hooks to MCP Tools

You can select tools by MCP server without knowing their names in advance.
This example binds an existing `audit` hook to every tool on the `github`
server whose name starts with `search_`. Omit the pattern to select all
tools from that server.

{{< tabs "Bind hooks to MCP tools" >}}
{{< tab "Python" >}}
```python
agent.add_hooks(
    HookTarget.mcp_tools("github", "search_.*"),
    hook_point=ToolHookPoint.PRE_CALL,
    hooks=["audit"],
)
```
{{< /tab >}}

{{< tab "Java" >}}
```java
agent.addHooks(
        HookTarget.mcpTools("github", "search_.*"),
        ToolHookPoint.PRE_CALL,
        List.of("audit"));
```
{{< /tab >}}
{{< /tabs >}}

### Hook Execution

- Within each stage, inherited hooks run first, followed by hooks on the
  tool declaration and then matching bindings in registration order.
  A hook bound twice runs twice.
- Tools with hooks require JSON-compatible arguments. Pre-hooks share a deep
  copy of the arguments. `replaceArguments()` (Java) and `replace_arguments()`
  (Python) replace all arguments, including those injected before pre-hooks run.
- Supplying a result in a pre-hook skips the remaining pre-hooks and the tool.
  Post-hooks still run. A pre-hook can reject a call before setting a result.
  Rejection is final and stops the chain. The built-in tool action reports
  the failure in `ToolResponseEvent`.
- Each post-hook receives an independent snapshot of the effective request
  and can only replace the result.
- In Python, calling `tool.call()` directly returns a `ToolResponse` if a
  pre-hook supplies the result or any post-hook runs. Otherwise, it returns
  the tool's original value.
- Python function tools with post-hooks convert ordinary exceptions to
  `ToolResponse.error()` before running the hooks.
- During recovery, hooks are skipped when the saved result of the entire
  tool call is reused. Otherwise, hooks may run again. See
  [Consistency]({{< ref "docs/operations/consistency#recovery-guarantees-and-user-responsibilities" >}})
  for handling external side effects.

## Chat Model Hooks

Use `ChatHookContext` to access the arguments and result of a chat model
setup's `chat()` call. Bind hooks to the setup at `ChatHookPoint.PRE_CHAT`
or `ChatHookPoint.POST_CHAT`.

### Declaration API

This example uses the same `ollama_server` connection as the tool example.
The pre-hook sets the temperature to `0.5` and preserves the other arguments.

{{< tabs "Declare chat hooks" >}}
{{< tab "Python" >}}
```python
from dataclasses import replace

from flink_agents.api.decorators import chat_model_setup, hook
from flink_agents.api.hooks import ChatHookContext


class ChatAgent(Agent):
    @hook
    @staticmethod
    def set_temperature(ctx: ChatHookContext) -> ChatHookContext:
        args = ctx.request.arguments
        params = {**args.model_params, "temperature": 0.5}
        return ctx.replace_arguments(replace(args, model_params=params))

    @chat_model_setup(pre_hooks=["set_temperature"])
    @staticmethod
    def model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OLLAMA_SETUP,
            connection="ollama_server",
            model="qwen3:8b",
        )
```
{{< /tab >}}

{{< tab "Java" >}}
```java
import org.apache.flink.agents.api.annotation.ChatModelSetup;
import org.apache.flink.agents.api.annotation.Hook;
import org.apache.flink.agents.api.hooks.ChatCallArguments;
import org.apache.flink.agents.api.hooks.ChatHookContext;

public class ChatAgent extends Agent {
    @Hook
    public static ChatHookContext setTemperature(ChatHookContext ctx) {
        ChatCallArguments args = ctx.getRequest().getArguments();
        return ctx.replaceArguments(args.toBuilder().setModelParam("temperature", 0.5).build());
    }

    @ChatModelSetup(preHooks = "setTemperature")
    public static ResourceDescriptor model() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_SETUP)
                .addInitialArgument("connection", "ollama_server")
                .addInitialArgument("model", "qwen3:8b")
                .build();
    }
}
```
{{< /tab >}}
{{< /tabs >}}

### Programmatic API

To reuse the hook with an existing setup named `main_model`, register and
bind it on the agent that uses the setup.

{{< tabs "Register chat hooks" >}}
{{< tab "Python" >}}
```python
from flink_agents.api.hooks import ChatHookPoint, Hook, HookTarget

agent.add_resource(
    "set_temperature", ResourceType.HOOK, Hook.from_callable(ChatAgent.set_temperature)
)
agent.add_hooks(
    HookTarget.chat_models(["main_model"]),
    hook_point=ChatHookPoint.PRE_CHAT,
    hooks=["set_temperature"],
)
```
{{< /tab >}}

{{< tab "Java" >}}
```java
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.ChatHookPoint;
import org.apache.flink.agents.api.hooks.Hook;
import org.apache.flink.agents.api.hooks.HookTarget;

var method = ChatAgent.class.getMethod("setTemperature", ChatHookContext.class);
agent.addResource("setTemperature", ResourceType.HOOK, Hook.fromMethod(method));
agent.addHooks(
        HookTarget.chatModels(List.of("main_model")),
        ChatHookPoint.PRE_CHAT,
        List.of("setTemperature"));
```
{{< /tab >}}
{{< /tabs >}}

Use `HookTarget.all_chat_models()` (Java: `HookTarget.allChatModels()`) for all
visible setups or `HookTarget.chat_models_matching("support_.*")` (Java:
`HookTarget.chatModelsMatching("support_.*")`) to match full setup names.

### Hook Execution

- Hooks run in binding order within each stage, with inherited hooks first.
  Pre-hooks can replace arguments, supply a `ChatResult` to skip to post-hooks,
  or reject the call. The setup's model name stays fixed.
- Hooks see the messages, prompt arguments and model parameters passed to
  `setup.chat()`. They cannot access or replace the tool list or output schema.
  Messages may already include a rendered prompt. Pre-hooks cannot add
  prompt arguments to a request prepared with an explicit tool list, even
  an empty one.
- With hooks enabled, prompt arguments and per-call model parameters must
  be JSON-compatible. Model parameters cannot contain the reserved keys
  `messages`, `prompt_args`, `tools` or `output_schema`.
- Pre-hooks share a deep copy of the messages, prompt arguments and model
  parameters. `replaceArguments()` (Java) and `replace_arguments()` (Python)
  replace all three. Changes reach later pre-hooks and the model without
  modifying the caller's input.
- Each post-hook receives an independent snapshot of the effective request
  and can only replace the result. When changing only the response content,
  preserve the original `ChatResult`'s usage and finish reason for token
  accounting and response completeness checks.
- For routed requests, [quality checks]({{< ref "docs/development/calling-llms/model_routing#quality-triggered-escalation" >}})
  use the request prepared before pre-hooks run and the result returned
  after post-hooks run.
- Each setup call runs the hooks, including framework retries, tool follow-ups
  and structured output calls. Direct connection calls and SDK retries bypass
  them. Replaying a completed durable call skips the chain. Make external
  side effects idempotent.
- A rejection or hook failure stops retries on the current model. A configured
  fallback may select another model. Connection timeouts do not cover hooks.
