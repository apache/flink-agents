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
from uuid import uuid4

import pytest
from pyflink.common.typeinfo import RowTypeInfo, Types

from flink_agents.api.agents.agent import Agent
from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.decorators import chat_model_setup, hook
from flink_agents.api.hooks import (
    CallRejectedError,
    ChatHookContext,
    HookBinding,
    HookExecutionError,
)
from flink_agents.api.resource import ResourceDescriptor, ResourceType
from flink_agents.api.tools.tool import Tool
from flink_agents.api.yaml.loader import _build_agent
from flink_agents.api.yaml.specs import AgentSpec, YamlAgentsDocument
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.function import JavaFunction, PythonFunction
from flink_agents.plan.function_hook import FunctionHook
from flink_agents.plan.resource_provider import JavaSerializableResourceProvider
from flink_agents.runtime.resource_cache import ResourceCache
from flink_agents.runtime.tests.chat_hook_bridge import RecordingSetup


def _append(ctx: ChatHookContext, suffix: str) -> ChatHookContext:
    args = ctx.request.arguments
    message = ChatMessage.user(args.messages[-1].text + suffix)
    return ctx.with_arguments(replace(args, messages=[message]))


def append_root(ctx: ChatHookContext) -> ChatHookContext:
    return _append(ctx, "-root")


def append_child(ctx: ChatHookContext) -> ChatHookContext:
    return _append(ctx, "-child")


def change_model(ctx: ChatHookContext) -> ChatHookContext:
    return replace(ctx, request=replace(ctx.request, model_name="other"))


def clear_model(ctx: ChatHookContext) -> ChatHookContext:
    return replace(ctx, request=replace(ctx.request, model_name=None))


def post(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.with_result(
        ChatResult(message=ChatMessage.assistant(ctx.result.text + "-post"))
    )


def bind(name, hooks, point="pre_chat"):
    return HookBinding(
        resource_type=ResourceType.CHAT_MODEL,
        target_name=name,
        hook_point=point,
        hooks=hooks,
    )


def setup():
    return RecordingSetup(connection="connection", model="fixture", calls=[])


def test_context_cannot_be_constructed_by_callers() -> None:
    with pytest.raises(TypeError):
        ChatHookContext()
    with pytest.raises(TypeError):
        ChatHookContext(request=None)


def test_scoped_inheritance_shadowing_and_lifecycle():
    root = ResourceCache(
        {},
        hook_bindings=[
            bind("model", ["root"]),
            bind("model", ["post"], "post_chat"),
        ],
    )
    model = setup()
    root.put("model", ResourceType.CHAT_MODEL, model)
    root.put(
        "root",
        ResourceType.HOOK,
        FunctionHook(function=PythonFunction.from_callable(append_root)),
    )
    root.put(
        "post",
        ResourceType.HOOK,
        FunctionHook(function=PythonFunction.from_callable(post)),
    )
    child = ResourceCache({}, parent=root, hook_bindings=[bind("model", ["child"])])
    child.put(
        "child",
        ResourceType.HOOK,
        FunctionHook(function=PythonFunction.from_callable(append_child)),
    )
    view = child.get_resource("model", ResourceType.CHAT_MODEL)
    assert view is child.get_resource("model", ResourceType.CHAT_MODEL)
    assert view.chat([ChatMessage.user("x")]).text == "x-root-child-post"
    assert (
        root.get_resource("model", ResourceType.CHAT_MODEL)
        .chat([ChatMessage.user("x")])
        .text
        == "x-root-post"
    )
    assert view.model == "fixture"
    assert view.model_kwargs == {"temperature": 0.1}
    assert view.prepare_request_messages([])[0].text == "prepared"
    assert view.will_apply_native_structured_output(object())
    replacement = setup()
    child.put("model", ResourceType.CHAT_MODEL, replacement)
    assert (
        child.get_resource("model", ResourceType.CHAT_MODEL)
        .chat([ChatMessage.user("x")])
        .text
        == "x-child"
    )
    child.close()
    assert model.closed == 0
    assert replacement.closed == 1
    root.close()
    assert model.closed == 1


def test_short_circuit_enters_post_and_rejection_skips_everything():
    model = setup()
    skipped = MagicMock()
    cached = ChatResult(message=ChatMessage.assistant("cached"))
    view = HookedChatModelSetup(
        model, (lambda c: c.with_result(cached), skipped), (post,)
    )
    assert view.chat([]).text == "cached-post"
    assert not model.calls
    skipped.assert_not_called()
    view = HookedChatModelSetup(model, (lambda c: c.reject("denied"),), (skipped,))
    with pytest.raises(CallRejectedError, match="denied"):
        view.chat([])
    skipped.assert_not_called()


def test_each_post_hook_sees_independent_effective_request():
    model = setup()
    observed = []

    def modify(ctx) -> ChatHookContext:
        ctx.request.arguments.model_params["nested"]["x"] = 2
        return ctx

    def record(ctx) -> ChatHookContext:
        observed.append(ctx.request.arguments.model_params["nested"]["x"])
        return ctx

    view = HookedChatModelSetup(model, (), (modify, record))
    params = {"nested": {"x": 1}}
    view.chat([ChatMessage.user("x")], **params)
    assert observed == [1]
    assert params == {"nested": {"x": 1}}


@pytest.mark.parametrize(
    "operation",
    [
        lambda c: c.with_arguments(c.request.arguments),
        lambda c: c.reject("denied"),
        lambda c: c.with_result("wrong"),
    ],
)
def test_invalid_post_operations_fail(operation):
    view = HookedChatModelSetup(setup(), (), (operation,))
    with pytest.raises(HookExecutionError):
        view.chat([ChatMessage.user("x")])


def test_hook_exception_keeps_cause_and_cancellation_propagates():
    def fail(ctx) -> NoReturn:
        msg = "broken"
        raise ValueError(msg)

    with pytest.raises(HookExecutionError) as error:
        HookedChatModelSetup(setup(), (fail,), ()).chat([])
    assert isinstance(error.value.__cause__, ValueError)

    def cancel(ctx) -> NoReturn:
        msg = "stop"
        raise InterruptedError(msg)

    with pytest.raises(InterruptedError):
        HookedChatModelSetup(setup(), (cancel,), ()).chat([])


def test_explicit_tools_and_prepared_request_are_not_prepared_twice():
    model = setup()
    seen = []

    def record(ctx) -> ChatHookContext:
        seen.append(ctx.request)
        return ctx

    view = HookedChatModelSetup(model, (record,), ())
    messages = [ChatMessage.user("input")]
    view.chat(messages, prompt_args={"name": "a"}, model="override")
    view.chat(messages, tools=[], temperature=0.8)
    tool = MagicMock(spec=Tool)
    view.chat(messages, tools=[tool])
    assert len(seen) == 3
    assert seen[0].model_name == "fixture"
    assert seen[0].arguments.model_params == {"model": "override"}
    assert seen[0].arguments.tools is None
    assert seen[0].arguments.prompt_args == {"name": "a"}
    assert seen[1].arguments.tools == []
    assert seen[1].arguments.prompt_args is None
    assert seen[2].arguments.tools[0] is tool
    assert model.calls == [
        ([ChatMessage.user("input")], {"name": "a"}, {"model": "override"}),
        ([ChatMessage.user("input")], None, {"tools": [], "temperature": 0.8}),
        (messages, None, {"tools": [tool]}),
    ]


def test_local_hook_can_replace_output_schema():
    original = OutputSchema(output_schema=ChatMessage)
    replacement = OutputSchema(output_schema=ChatResult)

    def replace_schema(ctx: ChatHookContext) -> ChatHookContext:
        args = ctx.request.arguments
        assert args.output_schema is original
        return ctx.with_arguments(replace(args, output_schema=replacement))

    model = setup()
    view = HookedChatModelSetup(model, (replace_schema,), ())
    view.chat([ChatMessage.user("x")], tools=[], output_schema=original)
    assert model.calls[0][2]["output_schema"] is replacement


class DeclaredAgent(Agent):
    @hook
    @staticmethod
    def audit(ctx: ChatHookContext) -> ChatHookContext:
        return ctx

    @chat_model_setup(pre_hooks=["audit"], post_hooks=["audit"])
    @staticmethod
    def model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz="flink_agents.runtime.tests.chat_hook_bridge.RecordingSetup",
            connection="connection",
            model="fixture",
        )


def test_declarations_and_plan_roundtrip():
    plan = AgentPlan.from_agent(DeclaredAgent(), AgentConfiguration())
    restored = AgentPlan.model_validate_json(plan.model_dump_json())
    assert restored.hook_bindings == [
        bind("model", ["audit"]),
        bind("model", ["audit"], "post_chat"),
    ]


def test_yaml_binds_hooks_without_forwarding_provider_options():
    spec = AgentSpec.model_validate(
        {
            "name": "agent",
            "hooks": [
                {
                    "name": "audit",
                    "function": "flink_agents.runtime.tests.test_chat_hooks:post",
                }
            ],
            "chat_model_setups": [
                {
                    "name": "model",
                    "clazz": "flink_agents.runtime.tests.chat_hook_bridge.RecordingSetup",
                    "pre_hooks": ["audit"],
                    "post_hooks": [],
                }
            ],
        }
    )
    agent = _build_agent(spec)
    assert agent.hook_bindings == (bind("model", ["audit"]),)
    arguments = agent.resources[ResourceType.CHAT_MODEL]["model"].arguments
    assert "pre_hooks" not in arguments
    assert "post_hooks" not in arguments
    with pytest.raises(ValueError, match="Top-level"):
        YamlAgentsDocument.model_validate(
            {
                "chat_model_setups": [
                    {
                        "name": "model",
                        "clazz": "flink_agents.runtime.tests.chat_hook_bridge.RecordingSetup",
                        "pre_hooks": ["audit"],
                    }
                ]
            }
        )


@pytest.mark.parametrize(
    "error", [CallRejectedError("denied"), HookExecutionError("broken")]
)
def test_hook_failure_is_not_retried_by_builtin_action(error):
    from flink_agents.plan.actions.chat_model_action import chat
    from flink_agents.plan.tests.actions.test_chat_model_action_retry import (
        _create_mock_runner_context,
    )

    calls = []

    def fail(ctx) -> ChatHookContext:
        calls.append(ctx)
        if isinstance(error, CallRejectedError):
            return ctx.reject(str(error))
        raise error

    delegate = setup()
    model = HookedChatModelSetup(delegate, (fail,), ())
    ctx, events, _, _ = _create_mock_runner_context(
        model, max_retries=3, retry_wait_interval_sec=0
    )
    asyncio.run(chat(uuid4(), "test-model", [ChatMessage.user("hi")], {}, None, ctx))
    assert len(calls) == 1
    assert delegate.calls == []
    assert events[-1].is_failed
    assert events[-1].retry_count == 0


def test_provider_retry_reenters_setup_hooks():
    from flink_agents.plan.actions.chat_model_action import chat
    from flink_agents.plan.tests.actions.test_chat_model_action_retry import (
        _create_mock_runner_context,
    )

    class FlakySetup(RecordingSetup):
        def chat(self, messages, prompt_args=None, **kwargs: Any) -> ChatResult:
            result = super().chat(messages, prompt_args, **kwargs)
            if len(self.calls) == 1:
                msg = "transient provider failure"
                raise RuntimeError(msg)
            return result

    seen = []

    def record(ctx) -> ChatHookContext:
        seen.append(ctx.request)
        return ctx

    delegate = FlakySetup(connection="connection", model="fixture")
    model = HookedChatModelSetup(delegate, (record,), (post,))
    ctx, events, _, _ = _create_mock_runner_context(
        model, max_retries=3, retry_wait_interval_sec=0
    )
    asyncio.run(chat(uuid4(), "test-model", [ChatMessage.user("hi")], {}, None, ctx))
    assert len(seen) == 2
    assert len(delegate.calls) == 2
    assert not events[-1].is_failed
    assert events[-1].retry_count == 1


def test_unsupported_chat_hook_point_fails_at_initialization():
    with pytest.raises(ValueError, match="pre-chat.*model"):
        ResourceCache({}, hook_bindings=[bind("model", ["audit"], "pre-chat")])


def test_unknown_chat_hook_target_fails_validation():
    cache = ResourceCache({}, hook_bindings=[bind("model", ["audit"])])
    with pytest.raises(ValueError, match="target"):
        cache.validate_chat_hooks()


def test_snapshot_failure_is_a_hook_failure_before_provider_call():
    class CannotCopy:
        def __deepcopy__(self, memo) -> NoReturn:
            msg = "cannot copy"
            raise ValueError(msg)

    model = setup()
    view = HookedChatModelSetup(model, (), (post,))
    with pytest.raises(HookExecutionError, match="snapshot"):
        view.chat([], extra=CannotCopy())
    assert model.calls == []


@pytest.mark.parametrize("finalizing", [False, True])
def test_framework_fault_in_hook_escapes_provider_capture(finalizing):
    from flink_agents.plan.actions.chat_model_action import (
        _invoke_chat,
        _invoke_finalization,
    )
    from flink_agents.plan.exceptions import UncapturableException

    fault = UncapturableException(ValueError("framework failure"))

    def fail(ctx) -> ChatHookContext:
        raise fault

    model = HookedChatModelSetup(setup(), (fail,), ())
    invoke = _invoke_finalization if finalizing else _invoke_chat
    with pytest.raises(UncapturableException) as error:
        invoke(model, [], None)
    assert error.value is fault


@pytest.mark.parametrize("hook", [change_model, clear_model])
def test_pre_hook_cannot_change_model_name(hook):
    invalid = FunctionHook(function=PythonFunction.from_callable(hook))
    model = setup()
    with pytest.raises(HookExecutionError, match="invalid chat context"):
        HookedChatModelSetup(model, (invalid.for_chat(),), ()).chat(
            [ChatMessage.user("x")]
        )
    assert not model.calls


def test_with_arguments_preserves_model_and_other_arguments():
    def limit(ctx) -> ChatHookContext:
        args = ctx.request.arguments
        updated = ctx.with_arguments(
            replace(args, model_params={**args.model_params, "max_tokens": 256})
        )
        assert updated.request.model_name == "fixture"
        assert "max_tokens" not in args.model_params
        return updated

    model = setup()
    messages = [ChatMessage.user("x")]
    view = HookedChatModelSetup(model, (limit,), ())
    view.chat(messages, tools=[], temperature=0.5)
    assert model.calls == [
        (messages, None, {"tools": [], "temperature": 0.5, "max_tokens": 256})
    ]


@pytest.mark.parametrize(
    "changes",
    [
        {"messages": ["not a message"]},
        {"tools": ["not a tool"]},
        {"model_params": []},
        {"model_params": {"messages": []}},
        {"model_params": {"prompt_args": {}}},
        {"model_params": {"tools": []}},
        {"model_params": {"output_schema": {}}},
        {"prompt_args": []},
        {"output_schema": {}},
        {"prompt_args": {"name": "Ada"}, "tools": []},
    ],
)
def test_invalid_pre_hook_arguments_are_hook_failures(changes):
    def invalid(ctx) -> ChatHookContext:
        return ctx.with_arguments(replace(ctx.request.arguments, **changes))

    model = setup()
    with pytest.raises(HookExecutionError):
        HookedChatModelSetup(model, (invalid,), ()).chat([ChatMessage.user("x")])
    assert not model.calls


def test_pre_hook_cannot_inject_tools_in_place():
    def inject(ctx) -> ChatHookContext:
        ctx.request.arguments.model_params["tools"] = []
        return ctx

    model = setup()
    with pytest.raises(HookExecutionError) as failure:
        HookedChatModelSetup(model, (inject,), ()).chat([ChatMessage.user("x")])
    assert "tools" in str(failure.value.__cause__)
    assert not model.calls


def test_java_model_reference_does_not_reopen_cache_owned_setup():
    from flink_agents.plan.resource.java.java_chat_model import JavaChatModelSetup

    java = MagicMock()
    java.getConnectionName.return_value = "server"
    java.getModel.return_value = "fixture"
    java.getSkills.return_value = []
    wrapper = JavaChatModelSetup(java, MagicMock(), managed=True)
    wrapper.open()
    java.open.assert_not_called()


def _java_chat_hook() -> FunctionHook:
    return FunctionHook(
        function=JavaFunction(
            qualname="Hooks", method_name="audit", parameter_types=["ChatHookContext"]
        )
    )


@pytest.mark.parametrize(
    ("options", "error"),
    [
        ({"tools": [MagicMock(spec=Tool)]}, "non-empty tool lists"),
        ({"output_schema": OutputSchema(output_schema=ChatMessage)}, "output schemas"),
        (
            {
                "output_schema": OutputSchema(
                    output_schema=RowTypeInfo([Types.STRING()], ["answer"])
                )
            },
            "output schemas",
        ),
    ],
)
@pytest.mark.parametrize("stage", ["pre", "post"])
def test_java_chat_hook_rejects_unsupported_arguments(options, error, stage):
    hook = _java_chat_hook()
    adapter = MagicMock()
    hook.set_java_resource_adapter(adapter)
    model = setup()
    hooks = (hook.for_chat(),)
    view = HookedChatModelSetup(
        model, hooks if stage == "pre" else (), hooks if stage == "post" else ()
    )
    with pytest.raises(HookExecutionError) as failure:
        view.chat([ChatMessage.user("x")], **options)
    assert error in str(failure.value.__cause__)
    adapter.invokeJavaChatHook.assert_not_called()
    assert len(model.calls) == (1 if stage == "post" else 0)


def test_child_scope_uses_its_java_context_for_foreign_hooks():
    from flink_agents.runtime.flink_runner_context import FlinkRunnerContext

    root = Agent().add_resource("model", ResourceType.CHAT_MODEL, DeclaredAgent.model())
    plan = AgentPlan.from_agent(root, AgentConfiguration())
    providers = {
        "audit": JavaSerializableResourceProvider(
            name="audit",
            type=ResourceType.HOOK,
            module="org.apache.flink.agents.plan.hooks",
            clazz="org.apache.flink.agents.plan.hooks.FunctionHook",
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
        ctx.initialize_resource_scope("standalone", child, None)
        runner.getActiveScopeName.return_value = "standalone"
        with pytest.raises(RuntimeError, match="Java chat hook needs a Java runtime"):
            ctx.get_resource("model", ResourceType.CHAT_MODEL)

        ctx.initialize_resource_scope("child", child, scoped)
        runner.getActiveScopeName.return_value = "child"
        model = ctx.get_resource("model", ResourceType.CHAT_MODEL)
        assert model.chat([ChatMessage.user("x")]).text == "x"
        scoped.invokeJavaChatHook.assert_called_once()
        bridge.invokeJavaChatHook.assert_not_called()
    finally:
        ctx.close()


def test_eager_materialization_exports_raw_model_for_java_chain():
    from flink_agents.runtime.tests.test_eager_materialize import (
        _context,
        _python_provider,
    )

    ctx, cache = _context(
        {ResourceType.CHAT_MODEL: {"model": _python_provider("model")}}
    )
    model = setup()
    cache.get_resource = MagicMock(
        return_value=HookedChatModelSetup(model, (), (post,))
    )
    assert ctx.eager_materialize(ResourceType.CHAT_MODEL.value) == {"model": model}


def test_wrapped_java_model_keeps_bridge_async_restrictions(monkeypatch):
    from flink_agents.plan.actions import chat_model_action
    from flink_agents.plan.chat.hooked_chat_model import unwrap_chat_model
    from flink_agents.plan.resource.java.java_chat_model import JavaChatModelSetup

    java = MagicMock()
    java.getConnectionName.return_value = "server"
    java.getModel.return_value = "fixture"
    delegate = JavaChatModelSetup(java, MagicMock())
    model = HookedChatModelSetup(delegate, (), ())
    monkeypatch.setattr(chat_model_action, "support_async", lambda: False)
    assert not chat_model_action._chat_async(MagicMock(), model)
    assert unwrap_chat_model(model) is delegate
