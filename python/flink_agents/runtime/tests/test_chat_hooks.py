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

from flink_agents.api.agents.agent import Agent
from flink_agents.api.chat_message import ChatMessage
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.decorators import chat_model_setup, hook
from flink_agents.api.hooks import (
    CallRejectedError,
    ChatHookContext,
    Hook,
    HookBinding,
    HookExecutionError,
)
from flink_agents.api.resource import ResourceDescriptor, ResourceType
from flink_agents.api.yaml.loader import _build_agent
from flink_agents.api.yaml.specs import AgentSpec, YamlAgentsDocument
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agents.runtime.resource_cache import ResourceCache
from flink_agents.runtime.tests.chat_hook_bridge import RecordingSetup


def append_root(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.with_request(
        replace(
            ctx.request,
            messages=[ChatMessage.user(ctx.request.messages[-1].text + "-root")],
        )
    )


def append_child(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.with_request(
        replace(
            ctx.request,
            messages=[ChatMessage.user(ctx.request.messages[-1].text + "-child")],
        )
    )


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


def test_scoped_inheritance_shadowing_and_lifecycle():
    root = ResourceCache(
        {},
        hook_bindings=[bind("model", ["root"]), bind("model", ["post"], "post_chat")],
    )
    model = setup()
    root.put("model", ResourceType.CHAT_MODEL, model)
    root.put("root", ResourceType.HOOK, Hook.from_callable(append_root))
    root.put("post", ResourceType.HOOK, Hook.from_callable(post))
    child = ResourceCache({}, parent=root, hook_bindings=[bind("model", ["child"])])
    child.put("child", ResourceType.HOOK, Hook.from_callable(append_child))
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
        "model", model, (lambda c: c.with_result(cached), skipped), (post,)
    )
    assert view.chat([]).text == "cached-post"
    assert not model.calls
    skipped.assert_not_called()
    view = HookedChatModelSetup(
        "model", model, (lambda c: c.reject("denied"),), (skipped,)
    )
    with pytest.raises(CallRejectedError, match="denied"):
        view.chat([])
    skipped.assert_not_called()


def test_each_post_hook_sees_independent_effective_request():
    model = setup()
    observed = []

    def modify(ctx) -> ChatHookContext:
        ctx.request.model_params["nested"]["x"] = 2
        return ctx

    def record(ctx) -> ChatHookContext:
        observed.append(ctx.request.model_params["nested"]["x"])
        return ctx

    view = HookedChatModelSetup("model", model, (), (modify, record))
    params = {"nested": {"x": 1}}
    view.chat([ChatMessage.user("x")], **params)
    assert observed == [1]
    assert params == {"nested": {"x": 1}}


@pytest.mark.parametrize(
    "operation",
    [
        lambda c: c.with_request(c.request),
        lambda c: c.reject("denied"),
        lambda c: None,
        lambda c: c.with_result("wrong"),
    ],
)
def test_invalid_post_operations_fail(operation):
    view = HookedChatModelSetup("model", setup(), (), (operation,))
    with pytest.raises(HookExecutionError):
        view.chat([ChatMessage.user("x")])


def test_hook_exception_keeps_cause_and_cancellation_propagates():
    def fail(ctx) -> NoReturn:
        msg = "broken"
        raise ValueError(msg)

    with pytest.raises(HookExecutionError) as error:
        HookedChatModelSetup("m", setup(), (fail,), ()).chat([])
    assert isinstance(error.value.__cause__, ValueError)

    def cancel(ctx) -> NoReturn:
        msg = "stop"
        raise InterruptedError(msg)

    with pytest.raises(InterruptedError):
        HookedChatModelSetup("m", setup(), (cancel,), ()).chat([])


def test_explicit_tools_and_prepared_request_are_not_prepared_twice():
    model = setup()
    seen = []

    def record(ctx) -> ChatHookContext:
        seen.append(ctx.request)
        return ctx

    view = HookedChatModelSetup("m", model, (record,), ())
    messages = [ChatMessage.user("input")]
    view.chat(messages, prompt_args={"name": "a"}, temperature=0.4)
    view.chat(messages, tools=[], temperature=0.8)
    assert len(seen) == 2
    assert len(model.calls) == 2
    assert seen[0].tools is None
    assert seen[0].prompt_args == {"name": "a"}
    assert seen[1].tools == []
    assert seen[1].prompt_args is None
    assert model.calls[1][2] == {"tools": [], "temperature": 0.8}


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
    from flink_agents.plan.configuration import AgentConfiguration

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
    model = HookedChatModelSetup("test-model", delegate, (fail,), ())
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
    model = HookedChatModelSetup("test-model", delegate, (record,), (post,))
    ctx, events, _, _ = _create_mock_runner_context(
        model, max_retries=3, retry_wait_interval_sec=0
    )
    asyncio.run(chat(uuid4(), "test-model", [ChatMessage.user("hi")], {}, None, ctx))
    assert len(seen) == 2
    assert len(delegate.calls) == 2
    assert not events[-1].is_failed
    assert events[-1].retry_count == 1


def test_unknown_targets_and_points_fail():
    with pytest.raises(ValueError, match="point"):
        ResourceCache({}, hook_bindings=[bind("model", ["audit"], "unknown")])
    cache = ResourceCache({}, hook_bindings=[bind("model", ["audit"])])
    with pytest.raises(ValueError, match="target"):
        cache.validate_chat_hooks()


def test_snapshot_failure_is_a_hook_failure_before_provider_call():
    class CannotCopy:
        def __deepcopy__(self, memo) -> NoReturn:
            msg = "cannot copy"
            raise ValueError(msg)

    model = setup()
    view = HookedChatModelSetup("model", model, (), (post,))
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

    model = HookedChatModelSetup("model", setup(), (fail,), ())
    invoke = _invoke_finalization if finalizing else _invoke_chat
    with pytest.raises(UncapturableException) as error:
        invoke(model, [], None)
    assert error.value is fault


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("messages", ["not a message"]),
        ("tools", ["not a tool"]),
        ("model_params", []),
        ("prompt_args", []),
        ("output_schema", {}),
    ],
)
def test_invalid_pre_hook_requests_are_hook_failures(field, value):
    def invalid(ctx) -> ChatHookContext:
        return ctx.with_request(replace(ctx.request, **{field: value}))

    with pytest.raises(HookExecutionError):
        HookedChatModelSetup("model", setup(), (invalid,), ()).chat(
            [ChatMessage.user("x")]
        )


def test_java_model_reference_does_not_reopen_cache_owned_setup():
    from flink_agents.plan.resource.java.java_chat_model import JavaChatModelSetup

    java = MagicMock()
    java.getSkills.return_value = []
    wrapper = JavaChatModelSetup(java, MagicMock(), managed=True)
    wrapper.open()
    java.open.assert_not_called()


def test_child_scope_uses_its_java_context_for_foreign_hooks():
    from flink_agents.runtime.flink_runner_context import FlinkRunnerContext

    ctx = FlinkRunnerContext.__new__(FlinkRunnerContext)
    ctx._j_runner_context = MagicMock()
    ctx._j_runner_context.getActiveScopePlanJson.return_value = "child"
    bridge = MagicMock()
    ctx._FlinkRunnerContext__j_resource_adapter = bridge
    cache = ResourceCache({})
    ctx._FlinkRunnerContext__scoped_resource_caches = {"child": (None, cache)}
    assert ctx._FlinkRunnerContext__active_resource_cache() is cache
    assert ctx._FlinkRunnerContext__active_resource_cache() is cache
    bridge.withResourceContext.assert_called_once_with(
        ctx._j_runner_context.currentResourceCache().getResourceContext()
    )
    assert (
        cache.get_java_resource_adapter()._bridge
        is bridge.withResourceContext.return_value
    )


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
        return_value=HookedChatModelSetup("model", model, (), (post,))
    )
    assert ctx.eager_materialize(ResourceType.CHAT_MODEL.value) == {"model": model}


def test_wrapped_java_model_keeps_bridge_async_restrictions(monkeypatch):
    from flink_agents.plan.actions import chat_model_action
    from flink_agents.plan.chat.hooked_chat_model import unwrap_chat_model
    from flink_agents.plan.resource.java.java_chat_model import JavaChatModelSetup

    delegate = JavaChatModelSetup(MagicMock(), MagicMock())
    model = HookedChatModelSetup("model", delegate, (), ())
    monkeypatch.setattr(chat_model_action, "support_async", lambda: False)
    assert not chat_model_action._chat_async(MagicMock(), model)
    assert unwrap_chat_model(model) is delegate
