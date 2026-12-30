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
"""Behavioral tests for scoped model setup hooks."""

import asyncio
from dataclasses import replace
from typing import Any, NoReturn
from unittest.mock import MagicMock

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage, ToolCallBlock
from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelSetup
from flink_agentic_streams.api.chat_result import ChatResult, TokenUsage
from flink_agentic_streams.api.hooks import (
    CallRejectedError,
    ChatCallArguments,
    ChatCallRequest,
    ChatHookContext,
    ChatHookPoint,
    HookBinding,
    HookExecutionError,
    HookTarget,
    ToolHookContext,
    ToolHookPoint,
)
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceType
from flink_agentic_streams.api.tools.tool import Tool
from flink_agentic_streams.api.tools.tool_response import ToolResponse
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.chat.chat_hook_chain import ChatHookChain, NamedChatHook
from flink_agentic_streams.plan.chat.chat_tool_resolver import ChatToolResolver
from flink_agentic_streams.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.function import JavaFunction, PythonFunction
from flink_agentic_streams.plan.hook import Hook
from flink_agentic_streams.plan.resource_provider import (
    JavaSerializableResourceProvider,
)
from flink_agentic_streams.runtime.resource_cache import ResourceCache


def _append(ctx: ChatHookContext, suffix: str) -> ChatHookContext:
    args = ctx.request.arguments
    message = ChatMessage.user(args.messages[-1].text + suffix)
    return ctx.replace_arguments(replace(args, messages=[message]))


def tool_hook(ctx: ToolHookContext) -> ToolHookContext:
    return ctx.set_result(ToolResponse.text("from-tool-hook"))


def append_root(ctx: ChatHookContext) -> ChatHookContext:
    return _append(ctx, "-root")


def append_child(ctx: ChatHookContext) -> ChatHookContext:
    return _append(ctx, "-child")


def post(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.set_result_message(ChatMessage.assistant(ctx.result.text + "-post"))


def bind(name, hooks, point=ChatHookPoint.PRE_CHAT):
    return HookBinding(
        target=HookTarget.chat_models([name]),
        hook_point=point,
        hooks=hooks,
    )


def request(name: str = "model", **kwargs: Any) -> ChatCallRequest:
    return ChatCallRequest(
        name, ChatCallArguments([ChatMessage.user("hello")]), **kwargs
    )


def echo():
    model = MagicMock(spec=BaseChatModelSetup, model="default", resource_context=None)
    model.render_prompt.side_effect = lambda messages, args: messages
    model.inject_framework_instructions.side_effect = (
        lambda messages, *args, **kwargs: messages
    )
    model.get_tool_names.return_value = []
    model.chat.side_effect = lambda messages, **kwargs: ChatResult(
        message=ChatMessage.assistant(messages[0].text)
    )
    return model


def invoke(setup):
    return setup.chat([ChatMessage.user("hello")]).text


def choose_model(ctx: ChatHookContext) -> ChatHookContext:
    args = ctx.request.arguments
    assert ctx.request.setup_name == "m"
    assert args.model_params == {"temperature": 1}
    assert args.messages[0].text == "rendered"
    return ctx.replace_arguments(
        replace(
            args,
            model_name=args.model_name + "-selected",
            model_params={"temperature": 0},
        )
    )


def test_direct_calls_use_the_requested_model_and_per_call_overrides():
    model = echo()
    model.render_prompt.side_effect = lambda messages, args: [
        ChatMessage.system(args["prompt"])
    ]
    model.chat.side_effect = lambda messages, **kwargs: ChatResult(
        message=ChatMessage.assistant(kwargs["model"])
    )
    cache = ResourceCache(
        {},
        hook_bindings=[
            bind("m", ["choose"]),
            bind("m", ["post"], ChatHookPoint.POST_CHAT),
        ],
    )
    try:
        for name, func in (("choose", choose_model), ("post", post)):
            cache.put(
                name,
                ResourceType.HOOK,
                Hook(function=PythonFunction.from_callable(func)),
            )
        plain = echo()
        cache.put("plain", ResourceType.CHAT_MODEL, plain)
        cache.put("m", ResourceType.CHAT_MODEL, model)
        assert cache.get_resource("plain", ResourceType.CHAT_MODEL) is plain
        view = cache.get_resource("m", ResourceType.CHAT_MODEL)
        prompt = {"prompt": "rendered"}
        assert (
            view.chat([], prompt, model="override", temperature=1).text
            == "override-selected-post"
        )
        assert view.chat([], prompt, temperature=1).text == "default-selected-post"
        assert model.chat.call_args.kwargs["temperature"] == 0
        assert view.model == "default"
        view.model = "updated"
        assert model.model == "updated"
    finally:
        cache.close()


def select_lookup(ctx: ChatHookContext) -> ChatHookContext:
    ctx.try_replace_tool_names(["lookup"])
    return ctx


def test_inherited_hooks_use_child_tools_and_preserve_explicit_tools():
    from flink_agentic_streams.runtime.python_java_utils import get_resource

    root = ResourceCache({}, hook_bindings=[bind("m", ["select"])])
    child = ResourceCache({}, parent=root)
    try:
        model = echo()
        root.put("m", ResourceType.CHAT_MODEL, model)
        root.put(
            "select",
            ResourceType.HOOK,
            Hook(function=PythonFunction.from_callable(select_lookup)),
        )
        local, supplied = MagicMock(spec=Tool), MagicMock(spec=Tool)
        local.name = supplied.name = "lookup"
        child.put("lookup", ResourceType.TOOL, local)
        view = child.get_resource("m", ResourceType.CHAT_MODEL)
        invoke(view)
        assert model.chat.call_args.kwargs["tools"] == [local]
        view.chat([ChatMessage.user("hello")], prompt_args=None, tools=[supplied])
        assert model.chat.call_args.kwargs["tools"] == [supplied]
        view.chat([ChatMessage.user("hello")], prompt_args=None, tools=[])
        assert model.chat.call_args.kwargs["tools"] == []
        model.render_prompt.assert_called_once()
        assert get_resource(child, "m", ResourceType.CHAT_MODEL.value) is model
    finally:
        child.close()
        root.close()


def test_same_named_tool_and_model_have_independent_caches():
    cache = ResourceCache(
        {},
        hook_bindings=[
            HookBinding(
                target=HookTarget.all_tools(),
                hook_point=ToolHookPoint.PRE_CALL,
                hooks=["tool_hook"],
            ),
            HookBinding(
                target=HookTarget.all_chat_models(),
                hook_point=ChatHookPoint.PRE_CHAT,
                hooks=["root"],
            ),
            HookBinding(
                target=HookTarget.chat_models_matching("m"),
                hook_point=ChatHookPoint.PRE_CHAT,
                hooks=["child"],
            ),
        ],
    )
    try:
        for name, func in (("root", append_root), ("child", append_child)):
            cache.put(
                name,
                ResourceType.HOOK,
                Hook(function=PythonFunction.from_callable(func)),
            )
        tool = MagicMock(spec=Tool, metadata=None, resource_context=None)
        cache.put("m", ResourceType.TOOL, tool)
        for name in ("m", "more"):
            cache.put(name, ResourceType.CHAT_MODEL, echo())
        with pytest.raises(KeyError, match="tool_hook"):
            cache.validate_hook_bindings()
        cache.put(
            "tool_hook",
            ResourceType.HOOK,
            Hook(function=PythonFunction.from_callable(tool_hook)),
        )
        cache.validate_hook_bindings()
        matched = cache.get_resource("m", ResourceType.CHAT_MODEL)
        assert invoke(matched) == "hello-root-child"
        assert (
            invoke(cache.get_resource("more", ResourceType.CHAT_MODEL)) == "hello-root"
        )
        assert cache.get_resource("m", ResourceType.CHAT_MODEL) is matched
        wrapped = cache.get_resource("m", ResourceType.TOOL)
        assert wrapped.call().get_text() == "from-tool-hook"
        cache.put("m", ResourceType.CHAT_MODEL, echo())
        assert cache.get_resource("m", ResourceType.CHAT_MODEL) is not matched
        assert cache.get_resource("m", ResourceType.TOOL) is wrapped
    finally:
        cache.close()


def test_scoped_inheritance_shadowing_and_lifecycle():
    root = ResourceCache(
        {},
        hook_bindings=[
            bind("model", ["root"]),
            bind("model", ["post"], ChatHookPoint.POST_CHAT),
        ],
    )
    model = echo()
    root.put("model", ResourceType.CHAT_MODEL, model)
    root.put(
        "root",
        ResourceType.HOOK,
        Hook(function=PythonFunction.from_callable(append_root)),
    )
    root.put(
        "post",
        ResourceType.HOOK,
        Hook(function=PythonFunction.from_callable(post)),
    )
    child = ResourceCache(
        {}, parent=root, hook_bindings=[bind("model", ["child", "child"])]
    )
    child.put(
        "child",
        ResourceType.HOOK,
        Hook(function=PythonFunction.from_callable(append_child)),
    )
    child.put(
        "root",
        ResourceType.HOOK,
        Hook(function=PythonFunction.from_callable(append_child)),
    )
    try:
        assert child.get_resource("model", ResourceType.CHAT_MODEL)._delegate is model
        assert (
            invoke(child.get_resource("model", ResourceType.CHAT_MODEL))
            == "hello-root-child-child-post"
        )
        assert (
            invoke(root.get_resource("model", ResourceType.CHAT_MODEL))
            == "hello-root-post"
        )
        replacement = echo()
        child.put("model", ResourceType.CHAT_MODEL, replacement)
        assert (
            invoke(child.get_resource("model", ResourceType.CHAT_MODEL))
            == "hello-child-child"
        )
    finally:
        child.close()
        model.close.assert_not_called()
        root.close()
    model.close.assert_called_once()
    replacement.close.assert_called_once()


def test_direct_chat_skips_provider_on_cache_hit_or_rejection():
    model = echo()
    scope = MagicMock()
    resolver = ChatToolResolver(scope, lambda name: name == "lookup")

    def unexpected(ctx: ChatHookContext) -> NoReturn:
        pytest.fail("Unexpected hook")

    unused = NamedChatHook("unexpected", unexpected)
    cached = ChatHookChain(
        (
            NamedChatHook("select", select_lookup),
            NamedChatHook(
                "cache",
                lambda ctx: ctx.set_result_message(ChatMessage.assistant("hit")),
            ),
            unused,
        ),
        (NamedChatHook("post", post),),
    )
    result = HookedChatModelSetup("m", model, cached, resolver).chat(
        [ChatMessage.user("hello")]
    )
    assert result.text == "hit-post"
    assert result.usage is None

    missing = ChatToolResolver(scope, lambda _: False)
    with pytest.raises(
        HookExecutionError, match="Unknown tool selected by chat hook: lookup"
    ):
        invoke(HookedChatModelSetup("m", model, cached, missing))
    scope.get_resource.assert_not_called()

    rejected = ChatHookChain(
        (NamedChatHook("reject", lambda ctx: ctx.reject_chat_call("denied")), unused),
        (unused,),
    )
    with pytest.raises(CallRejectedError, match="denied"):
        invoke(HookedChatModelSetup("m", model, rejected, resolver))
    model.chat.assert_not_called()


def test_post_hooks_can_replace_only_the_message():
    original = ToolCallBlock(call_id="call", name="search", input={"query": " Flink "})
    replacement = ToolCallBlock(call_id="call", name="search", input={"query": "Flink"})
    usage = TokenUsage(
        prompt_tokens=2, completion_tokens=3, prompt_token_details={"cached": 1}
    )
    result = ChatResult(
        message=ChatMessage.assistant("answer"),
        model="fast",
        response_id="id",
        usage=usage,
        finish_reason="length",
        metadata={"nested": {"value": "safe"}},
    )

    def update(ctx: ChatHookContext) -> ChatHookContext:
        observed = ctx.result
        observed.metadata["nested"].clear()
        observed.usage.prompt_token_details.clear()
        return ctx.set_result_message(ChatMessage.assistant([original]))

    def check(ctx: ChatHookContext) -> ChatHookContext:
        observed = ctx.result
        assert observed.tool_calls == (original,)
        assert observed.usage.prompt_token_details == {"cached": 1}
        assert observed.metadata == {"nested": {"value": "safe"}}
        return ctx.set_result_message(ChatMessage.assistant([replacement]))

    updated = ChatHookChain(
        post=(NamedChatHook("update", update), NamedChatHook("check", check))
    ).run_post(request(), result)
    assert updated.tool_calls == (replacement,)
    assert updated.model == "fast"
    assert updated.response_id == "id"
    assert updated.finish_reason == "length"
    assert updated.usage == usage
    assert result.text == "answer"


def test_request_changes_are_scoped_to_one_attempt_and_post_reads_are_isolated():
    schema = OutputSchema(output_schema=ChatMessage)
    args = ChatCallArguments(
        [ChatMessage.user("hello")], model_params={"options": {"k": "v"}}
    )
    original = ChatCallRequest("model", args, schema)

    def change(ctx: ChatHookContext) -> ChatHookContext:
        current = ctx.request.arguments
        current.model_params["options"].clear()
        return ctx.replace_arguments(
            replace(current, model_name="fast", tool_names=["search"])
        )

    def mutate(ctx: ChatHookContext) -> ChatHookContext:
        ctx.request.arguments.messages[0].metadata["mutated"] = True
        return ctx

    def check(ctx: ChatHookContext) -> ChatHookContext:
        assert "mutated" not in ctx.request.arguments.messages[0].metadata
        return ctx

    chain = ChatHookChain(
        (NamedChatHook("change", change),),
        (NamedChatHook("mutate", mutate), NamedChatHook("check", check)),
    )
    effective = chain.run_pre(original).request
    assert effective.setup_name == "model"
    assert effective.output_schema == schema
    assert effective.arguments.model_name == "fast"
    assert effective.arguments.tool_names == ("search",)
    assert effective.arguments.model_params == {"options": {}}
    assert args.model_params == {"options": {"k": "v"}}
    chain.run_post(effective, ChatResult(message=ChatMessage.assistant("ok")))


def test_disabled_tools_do_not_block_other_argument_changes(caplog):
    def update(ctx: ChatHookContext) -> ChatHookContext:
        assert not ctx.try_replace_tool_names(["search"])
        assert ctx.try_replace_tool_names([])
        return ctx.replace_arguments(
            replace(ctx.request.arguments, model_name="fast", tool_names=["search"])
        )

    chain = ChatHookChain((NamedChatHook("update", update),))
    effective = chain.run_pre(request(tools_allowed=False)).request.arguments
    assert effective.tool_names == ()
    assert effective.model_name == "fast"
    assert caplog.text.count("Ignoring tool selection") == 2


@pytest.mark.parametrize(
    "operation",
    [
        lambda ctx: ctx.reject_chat_call("late"),
        lambda ctx: ctx.replace_arguments(ctx.request.arguments),
        select_lookup,
        lambda ctx: ctx.set_result_message(ChatMessage.user("invalid")),
        lambda ctx: None,
    ],
)
def test_invalid_post_operations_fail(operation):
    chain = ChatHookChain(post=(NamedChatHook("invalid", operation),))
    with pytest.raises(HookExecutionError, match="Hook 'invalid' failed for model m"):
        chain.run_post(request("m"), ChatResult(message=ChatMessage.assistant("ok")))


def fail(ctx: ChatHookContext) -> ChatHookContext:
    msg = "invalid temperature"
    raise ValueError(msg)


def test_reports_the_failing_hook_by_registration_name():
    cache = ResourceCache({}, hook_bindings=[bind("m", ["audit"])])
    try:
        cache.put(
            "audit",
            ResourceType.HOOK,
            Hook(function=PythonFunction.from_callable(fail)),
        )
        cache.put("m", ResourceType.CHAT_MODEL, echo())
        setup = cache.get_resource("m", ResourceType.CHAT_MODEL)
        with pytest.raises(
            HookExecutionError, match="Hook 'audit' failed for model m"
        ) as exc:
            invoke(setup)
        assert str(exc.value.__cause__) == "invalid temperature"
    finally:
        cache.close()


def test_cancellation_propagates():
    def cancel(ctx: ChatHookContext) -> NoReturn:
        raise asyncio.CancelledError

    with pytest.raises(asyncio.CancelledError):
        ChatHookChain((NamedChatHook("cancel", cancel),)).run_pre(request())


def test_unsupported_chat_hook_point_fails_at_initialization():
    with pytest.raises(ValueError, match="pre-chat.*model"):
        ResourceCache({}, hook_bindings=[bind("model", ["audit"], "pre-chat")])


def test_unknown_chat_hook_target_fails_validation():
    cache = ResourceCache({}, hook_bindings=[bind("model", ["audit"])])
    with pytest.raises(ValueError, match="Unknown chat model hook target: model"):
        cache.validate_hook_bindings()


def _java_chat_hook() -> Hook:
    return Hook(
        function=JavaFunction(
            qualname="Hooks", method_name="audit", parameter_types=["ChatHookContext"]
        )
    )


def test_foreign_hook_rejects_schema_before_crossing_the_bridge():
    hook = _java_chat_hook()
    adapter = MagicMock()
    hook.set_java_resource_adapter(adapter)
    chain = ChatHookChain((NamedChatHook("audit", hook.for_chat()),))
    with pytest.raises(HookExecutionError) as error:
        chain.run_pre(request(output_schema=OutputSchema(output_schema=ChatMessage)))
    assert "output schemas" in str(error.value.__cause__)
    adapter.invokeJavaChatHook.assert_not_called()


def test_child_scope_uses_its_java_context_for_foreign_hooks():
    from flink_agentic_streams.runtime.flink_runner_context import FlinkRunnerContext

    root = Agent().add_resource(
        "model",
        ResourceType.CHAT_MODEL,
        ResourceDescriptor(clazz="fixture.Chat", connection="server"),
    )
    plan = AgentPlan.from_agent(root, AgentConfiguration())
    providers = {
        "audit": JavaSerializableResourceProvider(
            name="audit",
            type=ResourceType.HOOK,
            module="org.apache.flink.agenticstreams.plan.hooks",
            clazz="org.apache.flink.agenticstreams.plan.hooks.Hook",
            serializedResource=_java_chat_hook().model_dump_json(),
        )
    }
    child = AgentPlan(
        actions={},
        resource_providers={ResourceType.HOOK: providers},
        hook_bindings=[bind("model", ["audit"])],
    ).model_dump_json()
    runner, bridge, scoped = MagicMock(), MagicMock(), MagicMock()
    scoped.invokeJavaChatHook.side_effect = lambda *args: args[-1]
    ctx = FlinkRunnerContext(runner, plan.model_dump_json(), MagicMock(), bridge)
    try:
        with pytest.raises(RuntimeError, match="Java chat hook needs a Java runtime"):
            ctx.initialize_resource_scope("standalone", child, None)

        ctx.initialize_resource_scope("child", child, scoped)
        runner.getActiveScopeName.return_value = "child"
        ctx.get_resource_cache().put("model", ResourceType.CHAT_MODEL, echo())
        assert invoke(ctx.get_resource("model", ResourceType.CHAT_MODEL)) == "hello"
        runner.checkMailboxThread.assert_called()
        scoped.invokeJavaChatHook.assert_called_once()
        bridge.invokeJavaChatHook.assert_not_called()
    finally:
        ctx.close()
