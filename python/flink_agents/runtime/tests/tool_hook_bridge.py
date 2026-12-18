################################################################################
#  Licensed to the Apache Software Foundation (ASF) under one
#  or more contributor license agreements.  See the NOTICE file
#  distributed with this work for additional information
#  regarding copyright ownership.  The ASF licenses this file
#  to you under the Apache License, Version 2.0 (the
#  "License"); you may not use this file except in compliance
#  with the License.  You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#  distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
# limitations under the License.
#################################################################################
"""Deterministic tool hook functions for the embedded interpreter test."""

from collections.abc import Callable, Iterator
from contextlib import contextmanager
from typing import Any
from unittest.mock import ANY, AsyncMock, patch

from flink_agents.api.agents.agent import Agent
from flink_agents.api.function import JavaFunction as ApiJavaFunction
from flink_agents.api.hooks import Hook, HookTarget, ToolHookContext, ToolHookPoint
from flink_agents.api.resource import ResourceType
from flink_agents.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agents.api.tools.tool_response import ToolResponse
from flink_agents.integrations.mcp.mcp import MCPServer, MCPTool
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.function import JavaFunction
from flink_agents.plan.hook import Hook as PlanHook
from flink_agents.plan.tools.hooked_tool import HookedTool
from flink_agents.runtime.resource_cache import ResourceCache

_JAVA_TOOL_HOOK_CONTEXT = "org.apache.flink.agents.api.hooks.ToolHookContext"


def echo(value: str, options: dict[str, str]) -> Any:
    label = options["label"]
    options["label"] = "tool"
    return ToolResponse.text(value + "-" + label)


def raw_echo(value: str, options: dict[str, str]) -> str:
    return value


def run_unnamed_tool_hooks(adapter, class_name: str) -> str:
    class UnnamedTool(Tool):
        def tool_type(self) -> ToolType:
            return ToolType.FUNCTION

        def call(self, value: str) -> str:
            return value

    delegate = UnnamedTool()
    bound = _bind_java_hook(adapter, class_name, "unnamedJava", delegate)
    return HookedTool(delegate, (bound,), (bound,)).call(value="ok").get_text()


def prepare_python(ctx: ToolHookContext) -> ToolHookContext:
    kwargs = ctx.request.kwargs
    value = kwargs["value"]
    if value == "deny":
        ctx.reject_tool_call("blocked")
        return ctx
    if value == "none":
        return ctx.set_result(ToolResponse.text("null"))
    if value != "skip":
        kwargs["value"] = "updated"
        kwargs["options"]["label"] = "edited"
        return ctx.set_result(ToolResponse.text("cached")) if value == "cached" else ctx
    return ctx.replace_arguments(
        args=ctx.request.args, kwargs={"value": "updated"}
    ).set_result(ToolResponse.text("cached"))


def append_python(ctx: ToolHookContext) -> ToolHookContext:
    value = ctx.request.kwargs["value"]
    ctx.request.kwargs["value"] = "changed"
    if "options" in ctx.request.kwargs:
        ctx.request.kwargs["options"]["label"] = "first"
    return ctx.set_result(
        ToolResponse.text(ctx.result.get_text() + "-" + value + "-python")
    )


def record_python(ctx: ToolHookContext) -> ToolHookContext:
    assert ctx.request.kwargs["value"] in ("updated", "none")
    if "options" in ctx.request.kwargs:
        label = "original" if ctx.request.kwargs["value"] == "none" else "edited"
        assert ctx.request.kwargs["options"] == {"label": label}
    ctx.result.metadata["python"] = ctx.result.get_text()
    return ctx


def verify_returned_request(ctx: ToolHookContext) -> ToolHookContext:
    assert ctx.request.args == ("updated",)
    assert "note" not in ctx.request.kwargs
    return ctx


def call_java_plan(payload: str, adapter: Any) -> str:
    plan = AgentPlan.model_validate_json(payload)
    cache = ResourceCache(
        plan.resource_providers, plan.config, hook_bindings=plan.hook_bindings
    )
    cache.set_java_resource_adapter(adapter)
    try:
        tool = cache.get_resource("mixed", ResourceType.TOOL)
        return tool.call(value="ok", options={"label": "original"}).metadata["java"]
    finally:
        cache.close()


def invalid_java_hook_plan(class_name: str) -> str:
    agent = Agent().add_resource("echo", ResourceType.TOOL, Tool.from_callable(echo))
    fn = ApiJavaFunction(
        qualname=class_name,
        method_name="missing",
        parameter_types=[_JAVA_TOOL_HOOK_CONTEXT],
    )
    agent.add_resource("bad", ResourceType.HOOK, Hook(func=fn))
    agent.add_hooks(
        HookTarget.tools(["echo"]), hook_point=ToolHookPoint.POST_CALL, hooks=["bad"]
    )
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    return plan.model_dump_json(serialize_as_any=True)


def run_java_tool_hooks(adapter, class_name: str, value: str) -> str:
    agent = Agent().add_resource("echo", ResourceType.TOOL, Tool.from_callable(echo))
    fn = ApiJavaFunction(
        qualname=class_name,
        method_name="appendJava",
        parameter_types=[_JAVA_TOOL_HOOK_CONTEXT],
    )
    agent.add_resource(
        "prepare",
        ResourceType.HOOK,
        Hook(func=fn.model_copy(update={"method_name": "prepareJava"})),
    )
    agent.add_hooks(
        HookTarget.tools(["echo"]), hook_point=ToolHookPoint.PRE_CALL, hooks=["prepare"]
    )
    agent.add_resource(
        "record",
        ResourceType.HOOK,
        Hook(func=fn.model_copy(update={"method_name": "recordJava"})),
    )
    agent.add_resource(
        "verify", ResourceType.HOOK, Hook.from_callable(verify_returned_request)
    )
    agent.add_resource("suffix", ResourceType.HOOK, Hook(func=fn))
    agent.add_hooks(
        HookTarget.tools(["echo"]),
        hook_point=ToolHookPoint.POST_CALL,
        hooks=["suffix", "record", "verify"],
    )
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    cache = ResourceCache(plan.resource_providers, hook_bindings=plan.hook_bindings)
    cache.set_java_resource_adapter(adapter)
    try:
        tool = cache.get_resource("echo", ResourceType.TOOL)
        response = tool.call(value, options={"label": "original"})
        return response.metadata["java"]
    finally:
        cache.close()


def prepare_mcp(ctx: ToolHookContext) -> ToolHookContext:
    ctx.request.kwargs["value"] += "-pre"
    return ctx


class EchoMCPServer(MCPServer):
    """Expose one tool through discovery without contacting a remote server."""

    def list_tools(self) -> list[MCPTool]:
        return [
            MCPTool(
                metadata=ToolMetadata(name="echo", description="Echo", args_schema={}),
                mcp_server=self,
            )
        ]

    def list_prompts(self) -> list:
        return []


def _bind_java_hook(
    adapter, class_name: str, method: str, delegate: Tool
) -> Callable[[ToolHookContext], ToolHookContext]:
    fn = JavaFunction(
        qualname=class_name,
        method_name=method,
        parameter_types=[_JAVA_TOOL_HOOK_CONTEXT],
    )
    hook = PlanHook(function=fn)
    hook.set_java_resource_adapter(adapter)
    return hook.for_tool(delegate)


@contextmanager
def _mock_mcp_remote() -> Iterator[AsyncMock]:
    from mcp.types import CallToolResult, TextContent

    with patch.object(MCPServer, "_get_session") as session:
        remote = AsyncMock(
            return_value=CallToolResult(
                content=[TextContent(type="text", text="remote")]
            )
        )
        session.return_value.__aenter__.return_value.call_tool = remote
        yield remote


def call_mcp_with_java_hooks(adapter, class_name: str, positional: bool) -> str:
    delegate = EchoMCPServer(endpoint="http://unused.invalid").list_tools()[0]
    pre = _bind_java_hook(adapter, class_name, "prepareJava", delegate)
    post = _bind_java_hook(adapter, class_name, "appendJava", delegate)
    tool = HookedTool(delegate, (pre,), (post,))
    arguments = {"value": "ok", "options": {"label": "original"}}
    expected = {"value": "updated", "options": {"label": "edited"}}
    if positional:
        # Unpacking this key into kwargs would collide with MCPServer's tool_name.
        arguments["tool_name"] = expected["tool_name"] = "nested"
    with _mock_mcp_remote() as remote:
        result = tool.call(arguments) if positional else tool.call(**arguments)
        remote.assert_awaited_once_with("echo", expected, read_timeout_seconds=ANY)
        if positional:
            post_only = HookedTool(delegate, (), (post,))
            raw, ignored = {"value": "raw"}, {"value": "ignored"}
            for args, kwargs in [((raw,), {}), ((ignored,), raw), ((raw, ignored), {})]:
                assert post_only.call(*args, **kwargs).get_text() == "remote-raw-java"
                remote.assert_awaited_with("echo", raw, read_timeout_seconds=ANY)
    return result.get_text()


def call_mcp_tool(adapter: Any, positional: bool) -> str:
    from flink_agents.api.trace.tool_execution_metadata_keys import (
        ToolExecutionMetadataKeys,
    )
    from flink_agents.runtime.python_java_utils import get_resource_context

    tool = get_resource_context(adapter).get_resource("echo", ResourceType.TOOL)
    assert tool.name == "echo"
    assert tool.metadata.description == "Echo"
    assert tool.tool_type() == ToolType.MCP
    assert tool.get_tool_execution_metadata({}) == {
        ToolExecutionMetadataKeys.MCP_SERVER: "local"
    }
    arguments = {"value": "ok", "options": {"label": "original"}}
    if positional:
        arguments.update({"tool_name": "nested", "self": "value"})
    expected = {**arguments, "value": "ok-pre"}
    with _mock_mcp_remote() as remote:
        result = tool.call(arguments) if positional else tool.call(**arguments)
        remote.assert_awaited_once_with("echo", expected, read_timeout_seconds=ANY)
    return result.get_text()
