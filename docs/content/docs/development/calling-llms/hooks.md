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

Hooks can be bound to tools and chat model setups.

## Tool Call Hooks

Use `ToolHookContext` to access the tool request and result. Tools support
two hook points, `ToolHookPoint.PRE_CALL` and `ToolHookPoint.POST_CALL`.
Return the context you receive. Its update methods modify it in place and
return the same context for chaining.

For YAML registration and binding, see
[Hook declarations]({{< ref "docs/development/create-agent/yaml#hook-declarations" >}}).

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
from flink_agentic_streams.api.decorators import chat_model_setup, hook, tool
from flink_agentic_streams.api.hooks import ToolHookContext
from flink_agentic_streams.api.tools import ToolResponse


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
import org.apache.flink.agenticstreams.api.annotation.ChatModelSetup;
import org.apache.flink.agenticstreams.api.annotation.Hook;
import org.apache.flink.agenticstreams.api.annotation.Tool;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.tools.ToolResponse;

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
from flink_agentic_streams.api.hooks import Hook, HookTarget, ToolHookPoint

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
import org.apache.flink.agenticstreams.api.hooks.Hook;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.hooks.ToolHookContext;
import org.apache.flink.agenticstreams.api.hooks.ToolHookPoint;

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

At startup, Flink Agentic Streams discovers MCP tools, then validates bindings.
An unknown MCP server or a missing tool named explicitly in a binding
causes startup to fail. A pattern may match no tools.
Flink Agentic Streams resolves matching bindings when the agent retrieves a tool.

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
  Rejection is final and stops the chain.
- `reject_tool_call(reason)` (Python) and `rejectToolCall(reason)` (Java) send
  the reason to the model, just like `ToolResponse.error(reason)`. Include only
  information the model may see. If a hook throws an unexpected exception, the
  model receives a generic failure message instead. See
  [Reporting failures]({{< ref "docs/development/calling-llms/tool_use#reporting-failures" >}}).
- The call ID and tool name of `ctx.result` / `getResult()` are not set yet inside
  hooks. Read the tool name from the request.
- Each post-hook receives an independent snapshot of the effective request
  and can only replace the result.
- In Python, calling `tool.call()` directly returns a `ToolResponse` if a
  pre-hook supplies the result or any post-hook runs. Otherwise, it returns
  the tool's original value.
- Function tools convert ordinary exceptions to a failed response before post-hooks
  run.
- During recovery, hooks are skipped when the saved result of the entire
  tool call is reused. Otherwise, hooks may run again. See
  [Consistency]({{< ref "docs/operations/consistency#recovery-guarantees-and-user-responsibilities" >}})
  for handling external side effects.

## Chat Model Hooks

Chat hooks run when you call `chat()` on a setup obtained from the runner
context and on each attempt by the built-in chat action, including retries
and follow-up requests after tool calls. Internal routing judges and native
output conversion do not start another hook chain.

Declare hooks with `pre_hooks` and `post_hooks` in Python (`@chat_model_setup`)
or `preHooks` and `postHooks` in Java (`@ChatModelSetup`). Return the supplied
`ChatHookContext` from each hook.

This pre-hook disables all tools for each request to an existing setup
named `main_model`.

{{< tabs "Register chat model hooks" >}}
{{< tab "Python" >}}
```python
from flink_agentic_streams.api.hooks import ChatHookContext, ChatHookPoint, Hook, HookTarget


def answer_only(ctx: ChatHookContext) -> ChatHookContext:
    ctx.try_replace_tool_names([])
    return ctx


agent.add_resource("answer_only", ResourceType.HOOK, Hook.from_callable(answer_only))
agent.add_hooks(
    HookTarget.chat_models(["main_model"]),
    hook_point=ChatHookPoint.PRE_CHAT,
    hooks=["answer_only"],
)
```
{{< /tab >}}
{{< tab "Java" >}}
```java
import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.ChatHookPoint;
import org.apache.flink.agenticstreams.api.hooks.Hook;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;

public class ChatHooks {
    public static ChatHookContext answerOnly(ChatHookContext ctx) {
        ctx.tryReplaceToolNames(List.of());
        return ctx;
    }
}

var method = ChatHooks.class.getMethod("answerOnly", ChatHookContext.class);
agent.addResource("answerOnly", ResourceType.HOOK, Hook.fromMethod(method));
var target = HookTarget.chatModels(List.of("main_model"));
agent.addHooks(target, ChatHookPoint.PRE_CHAT, List.of("answerOnly"));
```
{{< /tab >}}
{{< /tabs >}}

### Chat Hook Execution

At each hook point, inherited hooks run first, followed by hooks on the setup
declaration and then matching bindings in registration order. A hook bound
twice runs twice.

1. `ChatHookPoint.PRE_CHAT` runs after the application prompt is rendered and
   before the framework adds schema, skill discovery or final-answer
   instructions. Pre-hooks can replace messages, the model within the setup,
   JSON-compatible model parameters and tool resource names. Hooks see the
   requested model or, if omitted, the setup's configured model. Model
   parameters contain only per-call overrides. The setup name and output
   schema are read-only.
2. The action chooses the schema instruction using the effective model and
   parameters. The setup applies provider defaults. If native structured output
   needs a second call, the action reuses the effective model and applicable
   overrides, omitting tools and tool-specific parameters.
   Calling `setResultMessage()` (Java) or `set_result_message()` (Python) in a
   pre-hook skips the remaining pre-hooks and both provider calls.
3. `ChatHookPoint.POST_CHAT` runs once on the resulting answer. Each post-hook
   sees a snapshot of the effective request before provider defaults and
   framework instructions are applied. The same methods replace the assistant
   message, including tool calls, while preserving invocation metadata.
4. The action validates the output schema before quality signals evaluate the
   final response against the original rendered messages. Tool calls are
   checked against the effective selection before execution.

Hooks in the caller's language see the native output schema. For cross-language
calls, Java hooks read `PythonOutputSchema.getDescription()` and Python hooks
read `JavaOutputSchema.description`. The description is the fully qualified
class name or the caller's string representation of the Flink row type.
Without an output schema, hooks see `null` (Java) or `None` (Python).

After pre-hooks run, the framework checks that all added tools are registered,
even for cached answers. Adding a tool authorizes its use for that round.
Removing `load_skill` also skips the skill discovery prompt for that round.

During forced termination or when a direct `chat()` call explicitly passes
an empty tool list, `areToolsAllowed()` (Java) or `tools_allowed` (Python)
is false. The framework ignores non-empty tool lists, logs a warning
and keeps other argument changes. In a pre-hook, `tryReplaceToolNames()`
(Java) and `try_replace_tool_names()` (Python) return false for an ignored
list and true for an accepted one, including an empty list.

A direct `chat()` call runs hooks on the calling thread. It does not add
durable execution or retries. The following policies apply to the built-in
chat action.

| Outcome | Same-model retry | Routing |
| --- | --- | --- |
| Pre-hook rejects the request | No | Fallback if enabled |
| A hook throws or selects an unknown tool | No | Fallback if enabled |
| The candidate cannot apply a required native schema | No | Fallback if enabled |
| Initial provider call fails | Configured retries | Fallback after retries |
| Native conversion or schema validation fails | Only when no further escalation is possible | Escalate if possible, otherwise use the retry and fallback policy |

Fallback applies to routed initial requests when enabled. Tool follow-ups can
escalate but do not fall back.

The chat action counts reported token usage toward the budget even if a
post-hook fails. A pre-hook supplying a cached answer consumes no
provider tokens.

The runtime records the pre-hook result before preparing the selected tools.
If recovery resumes at the provider call, the pre-hooks do not run again.
Hooks whose results were not recorded may run again.
