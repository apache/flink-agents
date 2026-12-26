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
import asyncio
import threading
from concurrent.futures import ThreadPoolExecutor
from datetime import date, datetime, timedelta, timezone
from types import SimpleNamespace
from typing import Any
from unittest.mock import ANY, MagicMock, patch
from uuid import uuid4

import pytest

from flink_agents.api.chat_message import ChatMessage, ToolCallBlock
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.core_options import AgentExecutionOptions
from flink_agents.api.events.chat_event import ChatRequestEvent
from flink_agents.api.events.event import Event
from flink_agents.api.events.tool_event import ToolRequestEvent, ToolResponseEvent
from flink_agents.api.memory_object import MemoryObject
from flink_agents.api.react_loop_budget import ReActLoopBudget
from flink_agents.api.resource import ResourceType
from flink_agents.api.runner_context import Outcome
from flink_agents.api.tools import (
    InjectedArg,
    ToolExecutionMetadataProvider,
    ToolResponse,
)
from flink_agents.api.tools.tool import ToolType
from flink_agents.api.trace import (
    ExecutionEntityTypes,
    ExecutionProblemCategories,
    ExecutionReporter,
    ToolExecutionMetadataKeys,
)
from flink_agents.plan.actions import tool_call_action
from flink_agents.plan.actions.chat_model_action import (
    process_chat_request_or_tool_response,
)
from flink_agents.plan.actions.tool_call_action import process_tool_request
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.exceptions import UncapturableException
from flink_agents.plan.function import PythonFunction
from flink_agents.plan.tools.function_tool import FunctionTool
from flink_agents.plan.tools.hooked_tool import HookedTool
from flink_agents.runtime.durable_execution import durable_identity_for_call


def _by_id(event: ToolResponseEvent) -> dict[str, ToolResponse]:
    return {response.call_id: response for response in event.responses}


def query_order(order_id: str, tenant_id: str) -> str:
    return f"{tenant_id}:{order_id}"


def _query_order_tool(
    injected_args: dict[str, InjectedArg] | None = None,
) -> FunctionTool:
    return FunctionTool(
        func=PythonFunction.from_callable(query_order),
        injected_args=injected_args
        or {"tenant_id": InjectedArg.from_config("tenant_id")},
    )


def _expected_durable_function_id(
    order_id: str,
    tenant_id: str = "tenant-1",
) -> str:
    tool = _query_order_tool()
    function_id = durable_identity_for_call(
        tool.call,
        (),
        {"order_id": order_id, "tenant_id": tenant_id},
    )
    return function_id


def _request(model, tool_calls) -> ToolRequestEvent:
    return ToolRequestEvent(
        [
            ToolCallBlock(
                call_id=c["id"],
                name=c["function"]["name"],
                input=c["function"]["arguments"],
            )
            for c in tool_calls
        ],
        model=model,
    )


class _TestDurableFuture:
    def __init__(
        self, func: Any, args: tuple[Any, ...], kwargs: dict[str, Any]
    ) -> None:
        self.func = func
        self.args = args
        self.kwargs = kwargs

    async def _execute(self) -> Any:
        return self.func(*self.args, **self.kwargs)

    def __await__(self) -> Any:
        return self._execute().__await__()


def _stub_gather(ctx: Any, execute_all: Any) -> None:
    ctx.durable_execute_async = lambda func, *args, **kwargs: _TestDurableFuture(
        func, args, kwargs
    )

    async def gather(*futures: _TestDurableFuture) -> list[Outcome]:
        return await execute_all(list(futures))

    ctx.gather = gather


class _Context:
    def __init__(
        self,
        config: Any | None = None,
        injected_args: dict[str, InjectedArg] | None = None,
        sensory_memory: Any | None = None,
        short_term_memory: Any | None = None,
    ) -> None:
        if config is None:
            self.config = AgentConfiguration({"tenant_id": "tenant-1"})
            self.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, False)
        else:
            self.config = config
        self.injected_args = injected_args or {
            "tenant_id": InjectedArg.from_config("tenant_id")
        }
        self.sensory_memory = sensory_memory
        self.short_term_memory = short_term_memory
        self.sent_events = []
        self.durable_execute_calls = []
        self.durable_execute_async_calls = []
        self.gather_calls = []
        self.gather_outcomes = None

    def get_resource(self, name: str, type: ResourceType) -> FunctionTool:
        if type == ResourceType.CHAT_MODEL:
            return SimpleNamespace(get_tool_names=lambda: {"query_order", "missing"})
        assert type == ResourceType.TOOL
        if name != "query_order":
            msg = f"Tool `{name}` does not exist."
            raise ValueError(msg)
        return FunctionTool(
            func=PythonFunction.from_callable(query_order),
            injected_args=self.injected_args,
        )

    def durable_execute(self, func: Any, *args: Any, **kwargs: Any) -> Any:
        self.durable_execute_calls.append((func, args, kwargs))
        kwargs.pop("durable_id", None)
        return func(*args, **kwargs)

    def durable_execute_async(self, func: Any, *args: Any, **kwargs: Any) -> Any:
        self.durable_execute_async_calls.append((func, args, kwargs))
        kwargs.pop("durable_id", None)

        async def execute() -> Any:
            return func(*args, **kwargs)

        return execute()

    async def gather(self, *futures: Any) -> list[Outcome]:
        call_count = len(futures)
        self.gather_calls.append(
            self.durable_execute_async_calls[-call_count:] if call_count else []
        )
        if self.gather_outcomes is not None:
            for future in futures:
                future.close()
            return self.gather_outcomes
        outcomes = []
        for future in futures:
            try:
                outcomes.append(Outcome.success(await future))
            except Exception as error:  # noqa: PERF203
                outcomes.append(Outcome.failure(error))
        return outcomes

    def send_event(self, event: Any) -> None:
        self.sent_events.append(event)


class _Memory:
    def __init__(self, values: dict[str, Any]) -> None:
        self.values = values

    def is_exist(self, path: str) -> bool:
        return path in self.values

    def get(self, path: str) -> Any:
        return self.values[path]


class _NestedMemoryObject(MemoryObject):
    def get(self, path_or_ref: Any) -> Any:
        return None

    def set(self, path: str, value: Any) -> Any:
        raise NotImplementedError

    def new_object(
        self, path: str, *, overwrite: bool = False
    ) -> "_NestedMemoryObject":
        raise NotImplementedError

    def is_exist(self, path: str) -> bool:
        return False

    def get_field_names(self) -> list[str]:
        return []

    def get_fields(self) -> dict[str, Any]:
        return {}


class _WrongConfig:
    def get(self, option: Any) -> bool:
        assert option in (
            AgentExecutionOptions.TOOL_CALL_ASYNC,
            AgentExecutionOptions.ASYNC_BATCH_PARALLELISM,
        )
        return False


def test_restored_tool_request_reaches_action_as_concrete_type() -> None:
    """A built-in event restored from JSON reaches the action as concrete.

    Follow-up (review: consumers use the concrete event directly instead of
    ``from_event``): the runtime restores built-in events at the JSON boundary,
    so ``process_tool_request`` reads ``tool_calls``/``model`` off the concrete
    subclass. If restoration degraded to a generic ``Event``, the isinstance
    assertion and the attribute access inside the action would both fail.
    """
    restored = Event.from_json(tool_request().model_dump_json())

    assert isinstance(restored, ToolRequestEvent)
    ctx = _Context()
    asyncio.run(process_tool_request(restored, ctx))
    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "tenant-1:order-1"
    assert _by_id(response)["call-1"].is_success() is True


def test_tool_response_echoes_context_on_success_and_failure() -> None:
    context = {"task": "lookup", "item_id": "42"}
    ctx = _Context()
    event = _request(
        model=None,
        tool_calls=[
            {
                "id": "call-1",
                "type": "function",
                "function": {
                    "name": "query_order",
                    "arguments": {"order_id": "order-1"},
                },
            }
        ],
    )
    event.attributes["user_context"] = context
    event = ToolRequestEvent.from_event(event)
    event.set_attachment("trace", "keep-on-request")

    asyncio.run(process_tool_request(event, ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert response.user_context == context
    assert "chat_request_id" not in response.attributes
    assert response.request_id == event.id
    assert _by_id(response)["call-1"].get_text() == "tenant-1:order-1"
    assert response.attachments == {}
    assert _by_id(response)["call-1"].is_success() is True
    _func, _args, executed = ctx.durable_execute_calls[0]
    assert "user_context" not in executed
    assert executed["order_id"] == "order-1"

    missing = ToolRequestEvent(
        model="model",
        tool_calls=[
            ToolCallBlock(
                call_id="call-1", name="missing_tool", input={"order_id": "order-1"}
            )
        ],
        user_context=context,
    )
    failed_ctx = _Context()
    asyncio.run(process_tool_request(missing, failed_ctx))
    failure = ToolResponseEvent.from_event(failed_ctx.sent_events[0])
    assert _by_id(failure)["call-1"].is_success() is False
    assert failure.user_context == context
    assert "chat_request_id" not in failure.attributes
    assert failure.attachments == {}


def test_tool_response_omits_context_when_the_request_does() -> None:
    ctx = _Context()
    asyncio.run(process_tool_request(tool_request(), ctx))
    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert response.user_context is None
    assert "user_context" not in response.attributes


def test_tool_response_copies_the_chat_request_id_on_success_and_failure() -> None:
    chat_request_id = uuid4()
    ok = tool_request()
    ok = ToolRequestEvent(
        model=ok.model, tool_calls=ok.tool_calls, chat_request_id=chat_request_id
    )
    ctx = _Context()
    asyncio.run(process_tool_request(ok, ctx))
    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert response.chat_request_id == chat_request_id
    assert response.request_id == ok.id

    missing = ToolRequestEvent(
        model="model",
        tool_calls=[
            ToolCallBlock(
                call_id="call-1", name="missing_tool", input={"order_id": "order-1"}
            )
        ],
        chat_request_id=chat_request_id,
    )
    failed_ctx = _Context()
    asyncio.run(process_tool_request(missing, failed_ctx))
    failure = ToolResponseEvent.from_event(failed_ctx.sent_events[0])
    assert _by_id(failure)["call-1"].is_success() is False
    assert failure.chat_request_id == chat_request_id


def test_chat_requests_cannot_omit_the_model() -> None:
    request = ToolRequestEvent(
        tool_calls=tool_request().tool_calls, chat_request_id=uuid4()
    )
    with pytest.raises(ValueError, match="requires a model"):
        asyncio.run(process_tool_request(request, _Context()))


def test_tool_call_action_injects_args_from_config_without_mutating_request() -> None:
    ctx = _Context()
    arguments = {"order_id": "order-1"}
    event = _request(
        model="model",
        tool_calls=[
            {
                "id": "call-1",
                "type": "function",
                "function": {"name": "query_order", "arguments": arguments},
            }
        ],
    )

    asyncio.run(process_tool_request(event, ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "tenant-1:order-1"
    assert _by_id(response)["call-1"].is_success() is True
    assert all(r.is_success() for r in response.responses)
    assert arguments == {"order_id": "order-1"}


def test_tool_call_action_overrides_model_supplied_injected_argument() -> None:
    ctx = _Context()
    arguments = {"order_id": "order-1", "tenant_id": "model-tenant"}
    event = _request(
        model="model",
        tool_calls=[
            {
                "id": "call-1",
                "type": "function",
                "function": {"name": "query_order", "arguments": arguments},
            }
        ],
    )

    asyncio.run(process_tool_request(event, ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].is_success() is True
    assert _by_id(response)["call-1"].get_text() == "tenant-1:order-1"
    assert all(r.is_success() for r in response.responses)
    assert arguments == {"order_id": "order-1", "tenant_id": "model-tenant"}


def test_tool_call_action_injects_args_from_sensory_memory() -> None:
    ctx = _Context(
        injected_args={
            "tenant_id": InjectedArg.from_sensory_memory("request.tenant_id")
        },
        sensory_memory=_Memory({"request.tenant_id": "tenant-sensory"}),
    )

    asyncio.run(process_tool_request(tool_request(), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "tenant-sensory:order-1"
    assert _by_id(response)["call-1"].is_success() is True


def test_tool_call_action_injects_args_from_short_term_memory() -> None:
    ctx = _Context(
        injected_args={
            "tenant_id": InjectedArg.from_short_term_memory("session.tenant_id")
        },
        short_term_memory=_Memory({"session.tenant_id": "tenant-short"}),
    )

    asyncio.run(process_tool_request(tool_request(), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "tenant-short:order-1"
    assert _by_id(response)["call-1"].is_success() is True


def test_tool_call_action_reports_missing_config_injected_arg() -> None:
    ctx = _Context(AgentConfiguration({}))
    event = _request(
        model="model",
        tool_calls=[
            {
                "id": "call-1",
                "type": "function",
                "function": {
                    "name": "query_order",
                    "arguments": {"order_id": "order-1", "tenant_id": "model-tenant"},
                },
            }
        ],
    )

    asyncio.run(process_tool_request(event, ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "Tool `query_order` execute failed."
    assert _by_id(response)["call-1"].is_success() is False
    assert (
        _by_id(response)["call-1"].error_message
        == "Missing config for injected tool parameter: tenant_id"
    )


def test_tool_call_action_reports_missing_memory_path() -> None:
    ctx = _Context(
        injected_args={
            "tenant_id": InjectedArg.from_sensory_memory("request.tenant_id")
        },
        sensory_memory=_Memory({}),
    )

    asyncio.run(process_tool_request(tool_request(), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "Tool `query_order` execute failed."
    assert _by_id(response)["call-1"].is_success() is False
    assert (
        _by_id(response)["call-1"].error_message
        == "Missing memory path for injected tool parameter: request.tenant_id"
    )


def test_tool_call_action_reports_nested_memory_path() -> None:
    ctx = _Context(
        injected_args={
            "tenant_id": InjectedArg.from_sensory_memory("request.tenant_id")
        },
        sensory_memory=_Memory({"request.tenant_id": _NestedMemoryObject()}),
    )

    asyncio.run(process_tool_request(tool_request(), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "Tool `query_order` execute failed."
    assert _by_id(response)["call-1"].is_success() is False
    assert (
        _by_id(response)["call-1"].error_message
        == "Memory path for injected tool parameter must reference a value: request.tenant_id"
    )


def test_tool_call_action_reports_uninitialized_memory() -> None:
    ctx = _Context(
        injected_args={
            "tenant_id": InjectedArg.from_sensory_memory("request.tenant_id")
        },
    )

    asyncio.run(process_tool_request(tool_request(), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "Tool `query_order` execute failed."
    assert _by_id(response)["call-1"].is_success() is False
    assert (
        _by_id(response)["call-1"].error_message
        == "Cannot inject tool parameter from sensory_memory because memory is not initialized."
    )


def test_tool_call_action_exposes_wrong_config_type() -> None:
    ctx = _Context(config=_WrongConfig())

    asyncio.run(process_tool_request(tool_request(), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "Tool `query_order` execute failed."
    assert _by_id(response)["call-1"].is_success() is False
    assert (
        _by_id(response)["call-1"].error_message
        == "'_WrongConfig' object has no attribute 'conf_data'"
    )


def test_tool_call_action_uses_sync_execution_in_test_context() -> None:
    ctx = _Context()

    assert ctx.config.get(AgentExecutionOptions.TOOL_CALL_ASYNC) is False


def test_tool_call_action_uses_parallel_batch_for_multiple_tools() -> None:
    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 4)
    ctx = _Context(config=config)

    asyncio.run(process_tool_request(tool_request("call-1", "call-2"), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert {r.call_id: r.get_text() for r in response.responses} == {
        "call-1": "tenant-1:order-call-1",
        "call-2": "tenant-1:order-call-2",
    }
    assert {r.call_id: r.is_success() for r in response.responses} == {
        "call-1": True,
        "call-2": True,
    }
    assert len(ctx.gather_calls) == 1
    assert [
        durable_identity_for_call(func, args, kwargs)
        for func, args, kwargs in ctx.gather_calls[0]
    ] == [
        _expected_durable_function_id("order-call-1"),
        _expected_durable_function_id("order-call-2"),
    ]
    assert len(ctx.durable_execute_async_calls) == 2


def test_parallel_tool_calls_report_independent_occurrences() -> None:
    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 4)
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION

    def call_tool(**kwargs: Any) -> str | ToolResponse:
        query = kwargs["query"]
        if query == "call-2":
            message = "call-2 failed"
            raise RuntimeError(message)
        if query == "call-3":
            return ToolResponse.error("call-3 rejected")
        return "ok"

    tool.call = MagicMock(side_effect=call_tool)
    ctx = MagicMock(spec=ExecutionReporter)
    ctx.config = config
    ctx.get_resource = MagicMock(
        side_effect=lambda name, kind: SimpleNamespace(
            get_tool_names=lambda: {"search", "load_skill"}
        )
        if kind == ResourceType.CHAT_MODEL
        else tool
    )
    sent_events = []
    ctx.send_event = MagicMock(side_effect=sent_events.append)

    async def execute_all(callables: list[Any]) -> list[Outcome]:
        outcomes = []
        for durable_call in callables:
            try:
                outcomes.append(
                    Outcome.success(
                        durable_call.func(
                            *durable_call.args, **(durable_call.kwargs or {})
                        )
                    )
                )
            except Exception as error:  # noqa: PERF203
                outcomes.append(Outcome.failure(error))
        return outcomes

    _stub_gather(ctx, execute_all)

    request = _request(
        model="model-a",
        tool_calls=[
            {
                "id": call_id,
                "function": {
                    "name": "search",
                    "arguments": {"query": call_id},
                },
            }
            for call_id in ("call-1", "call-2", "call-3")
        ],
    )

    asyncio.run(process_tool_request(request, ctx))

    assert ctx.report_execution_created.call_count == 3
    assert ctx.report_execution_started_at.call_count == 3
    assert ctx.report_execution_succeeded_at.call_count == 1
    assert ctx.report_execution_failed_at.call_count == 2
    terminal_call_ids = {
        report.args[3][ToolExecutionMetadataKeys.TOOL_CALL_ID]
        for report in (
            ctx.report_execution_succeeded_at.call_args_list
            + ctx.report_execution_failed_at.call_args_list
        )
    }
    assert terminal_call_ids == {"call-1", "call-2", "call-3"}

    response = ToolResponseEvent.from_event(sent_events[0])
    assert {r.call_id: r.is_success() for r in response.responses} == {
        "call-1": True,
        "call-2": False,
        "call-3": False,
    }
    assert {r.call_id: r.error_message for r in response.responses if r.is_error()} == {
        "call-2": "call-2 failed",
        "call-3": "call-3 rejected",
    }


def test_parallel_tool_calls_report_their_own_completion_timestamps() -> None:
    base = datetime(2026, 1, 1, tzinfo=timezone.utc)
    first_finished_at = base + timedelta(milliseconds=20)
    second_finished_at = base + timedelta(milliseconds=150)
    clock = [base]
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION

    def call_tool(**kwargs: Any) -> str:
        clock[0] = (
            first_finished_at if kwargs["query"] == "call-1" else second_finished_at
        )
        return "ok"

    tool.call.side_effect = call_tool
    ctx, _ = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    ctx.config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 2)

    async def execute_all(callables: list[Any]) -> list[Outcome]:
        clock[0] = base
        first = callables[0].func(*callables[0].args, **(callables[0].kwargs or {}))
        clock[0] = base + timedelta(milliseconds=100)
        second = callables[1].func(*callables[1].args, **(callables[1].kwargs or {}))
        return [Outcome.success(first), Outcome.success(second)]

    _stub_gather(ctx, execute_all)
    request = _request(
        model="model-a",
        tool_calls=[
            {
                "id": call_id,
                "function": {
                    "name": "search",
                    "arguments": {"query": call_id},
                },
            }
            for call_id in ("call-1", "call-2")
        ],
    )

    with (
        patch.object(tool_call_action, "datetime") as datetime_mock,
        patch("flink_agents.plan.tools.async_tool.datetime", datetime_mock),
    ):
        datetime_mock.now.side_effect = lambda tz: clock[0]
        asyncio.run(process_tool_request(request, ctx))

    terminal_timestamps = {
        call.args[3][ToolExecutionMetadataKeys.TOOL_CALL_ID]: call.args[-1]
        for call in ctx.report_execution_succeeded_at.call_args_list
    }
    assert terminal_timestamps == {
        "call-1": "2026-01-01T00:00:00.020000Z",
        "call-2": "2026-01-01T00:00:00.150000Z",
    }


def test_response_processing_failure_does_not_repeat_occurrences() -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call.return_value = "ok"
    ctx, sent_events = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    ctx.config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 3)

    async def execute_all(callables: list[Any]) -> list[Outcome]:
        return [
            Outcome.success(call.func(*call.args, **(call.kwargs or {})))
            for call in callables
        ]

    _stub_gather(ctx, execute_all)
    failure = RuntimeError("response processing failed")
    with patch(
        "flink_agents.plan.actions.tool_call_action.to_tool_response",
        side_effect=[ToolResponse.text("ok"), failure, ToolResponse.text("ok")],
    ):
        asyncio.run(process_tool_request(parallel_trace_request(), ctx))

    assert_occurrence_reports(
        ctx, ["call-1", "call-2", "call-3"], ["call-1", "call-3"], ["call-2"]
    )
    assert {r.call_id: r.is_success() for r in sent_events[0].responses} == {
        "call-1": True,
        "call-2": False,
        "call-3": True,
    }
    assert ctx.report_execution_failed_at.call_args.args[4] is failure


@pytest.mark.parametrize("mode", ["sync", "serial_async", "parallel"])
def test_durable_failure_is_reported_as_tool_failure(mode: str) -> None:
    failure = RuntimeError("persist failed")
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call.return_value = "ok"
    ctx, sent_events = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, mode != "sync")
    ctx.config.set(
        AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 3 if mode == "parallel" else 1
    )

    def execute(func: Any, **kwargs: Any) -> Any:
        func(**kwargs)
        raise failure

    async def execute_async(func: Any, **kwargs: Any) -> Any:
        return execute(func, **kwargs)

    async def execute_all(callables: list[Any]) -> list[Outcome]:
        outcomes = []
        for call in callables:
            result = call.func(*call.args, **(call.kwargs or {}))
            outcomes.append(
                Outcome.failure(failure)
                if call.kwargs["query"] == "call-2"
                else Outcome.success(result)
            )
        return outcomes

    ctx.durable_execute = execute
    ctx.durable_execute_async = execute_async
    if mode == "parallel":
        _stub_gather(ctx, execute_all)

    asyncio.run(process_tool_request(parallel_trace_request(), ctx))

    assert_occurrence_reports(
        ctx,
        ["call-1", "call-2", "call-3"],
        ["call-1", "call-3"] if mode == "parallel" else [],
        ["call-2"] if mode == "parallel" else ["call-1", "call-2", "call-3"],
    )
    assert all(
        call.args[4] is failure
        for call in ctx.report_execution_failed_at.call_args_list
    )
    assert _by_id(sent_events[0])["call-2"].is_success() is False
    assert _by_id(sent_events[0])["call-2"].error_message == "persist failed"


def test_parallel_batch_failure_before_invocation_retains_created_executions() -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    ctx, _ = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    ctx.config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 3)
    failure_message = "batch failed before invocation"

    async def execute_all(callables: list[Any]) -> list[Outcome]:
        raise RuntimeError(failure_message)

    _stub_gather(ctx, execute_all)

    asyncio.run(process_tool_request(parallel_trace_request(), ctx))

    created_call_ids = {
        call.args[3][ToolExecutionMetadataKeys.TOOL_CALL_ID]
        for call in ctx.report_execution_created.call_args_list
    }
    assert created_call_ids == {"call-1", "call-2", "call-3"}
    ctx.report_execution_started_at.assert_not_called()
    ctx.report_execution_succeeded_at.assert_not_called()
    ctx.report_execution_failed_at.assert_not_called()
    tool.call.assert_not_called()


def test_timeout_reports_failure_without_repeating_on_late_completion() -> None:
    failure = TimeoutError("request timed out")
    started = threading.Event()
    release = threading.Event()
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION

    def call_tool(**kwargs: Any) -> str:
        started.set()
        assert release.wait(5)
        return "ok"

    tool.call.side_effect = call_tool
    ctx, sent_events = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    ctx.config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 1)
    worker = ThreadPoolExecutor(max_workers=1)
    pending = []
    reporting_started_at = []
    ctx.report_execution_started_at.side_effect = (
        lambda *args: reporting_started_at.append(datetime.now(timezone.utc))
    )

    async def execute_async(func: Any, **kwargs: Any) -> Any:
        pending.append(worker.submit(func, **kwargs))
        assert started.wait(5)
        raise failure

    ctx.durable_execute_async = execute_async
    try:
        asyncio.run(
            process_tool_request(
                _request(model="model-a", tool_calls=[trace_tool_call()]), ctx
            )
        )
        assert_occurrence_reports(ctx, ["call-1"], [], ["call-1"])
        assert ctx.report_execution_failed_at.call_args.args[4] is failure
        finished_at = ctx.report_execution_failed_at.call_args.args[-1]
        assert (
            datetime.fromisoformat(finished_at.replace("Z", "+00:00"))
            <= (reporting_started_at[0])
        )
        assert _by_id(sent_events[0])["call-1"].is_success() is False
    finally:
        release.set()
        worker.shutdown(wait=True)

    assert pending[0].result() == "ok"
    assert_occurrence_reports(ctx, ["call-1"], [], ["call-1"])


@pytest.mark.parametrize("complete_during_reporting", [False, True])
def test_parallel_timeout_timestamp_precedes_response_processing_and_reporting(
    complete_during_reporting: bool,
) -> None:
    failure = TimeoutError("batch timed out")
    release = threading.Event()
    started = {call_id: threading.Event() for call_id in ("call-2", "call-3")}
    base = datetime(2026, 1, 1, tzinfo=timezone.utc)
    clock = [base]
    observed_at = base + timedelta(seconds=1)
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION

    def call_tool(**kwargs: Any) -> str:
        call_id = kwargs["query"]
        if call_id != "call-1":
            started[call_id].set()
            assert release.wait(5)
        return "ok"

    tool.call.side_effect = call_tool
    ctx, sent_events = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    ctx.config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 3)
    pending = []
    record_outcome = tool_call_action._record_outcome

    def process_response(*args: Any) -> Outcome:
        clock[0] = base + timedelta(seconds=2)
        return record_outcome(*args)

    def report_started(*args: Any) -> None:
        clock[0] = base + timedelta(seconds=3)
        if complete_during_reporting:
            release.set()
            for future in pending:
                future.result(timeout=5)

    ctx.report_execution_started_at.side_effect = report_started
    with (
        ThreadPoolExecutor(max_workers=2) as workers,
        patch.object(tool_call_action, "datetime") as datetime_mock,
        patch("flink_agents.plan.tools.async_tool.datetime", datetime_mock),
        patch.object(tool_call_action, "_record_outcome", side_effect=process_response),
    ):
        datetime_mock.now.side_effect = lambda tz: clock[0]

        async def execute_all(callables: list[Any]) -> list[Outcome]:
            first = callables[0]
            result = first.func(*first.args, **(first.kwargs or {}))
            pending.extend(
                workers.submit(call.func, *call.args, **(call.kwargs or {}))
                for call in callables[1:]
            )
            assert all(event.wait(5) for event in started.values())
            clock[0] = observed_at
            return [
                Outcome.success(result),
                Outcome.failure(failure),
                Outcome.failure(failure),
            ]

        _stub_gather(ctx, execute_all)
        try:
            asyncio.run(process_tool_request(parallel_trace_request(), ctx))
            timestamps = [
                call.args[-1] for call in ctx.report_execution_failed_at.call_args_list
            ]
            assert timestamps == ["2026-01-01T00:00:01Z"] * 2
            assert {r.call_id: r.is_success() for r in sent_events[0].responses} == {
                "call-1": True,
                "call-2": False,
                "call-3": False,
            }
        finally:
            release.set()
            for future in pending:
                future.result(timeout=5)

    assert_occurrence_reports(
        ctx, ["call-1", "call-2", "call-3"], ["call-1"], ["call-2", "call-3"]
    )


@pytest.mark.parametrize("starts_after_observation", [False, True])
def test_parallel_timeout_omits_starts_after_result_observation(
    starts_after_observation: bool,
) -> None:
    failure = TimeoutError("batch timed out")
    base = datetime(2026, 1, 1, tzinfo=timezone.utc)
    observed_at = base + timedelta(seconds=1)
    delayed_start = (
        observed_at + timedelta(seconds=1) if starts_after_observation else observed_at
    )
    clock = [base]
    delayed = []
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call.return_value = "ok"
    ctx, sent_events = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    ctx.config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 3)

    async def execute_all(callables: list[Any]) -> list[Outcome]:
        first = callables[0]
        result = first.func(*first.args, **(first.kwargs or {}))
        delayed.extend(callables[1:])
        clock[0] = observed_at
        return [
            Outcome.success(result),
            Outcome.failure(failure),
            Outcome.failure(failure),
        ]

    def report_started(*args: Any) -> None:
        if args[3][ToolExecutionMetadataKeys.TOOL_CALL_ID] == "call-1":
            # The delayed calls enter after the Action has observed the timeout.
            clock[0] = delayed_start
            for call in delayed:
                call.func(*call.args, **(call.kwargs or {}))

    _stub_gather(ctx, execute_all)
    ctx.report_execution_started_at.side_effect = report_started
    with (
        patch.object(tool_call_action, "datetime") as datetime_mock,
        patch("flink_agents.plan.tools.async_tool.datetime", datetime_mock),
    ):
        datetime_mock.now.side_effect = lambda tz: clock[0]
        asyncio.run(process_tool_request(parallel_trace_request(), ctx))

    starts = ["call-1"] if starts_after_observation else ["call-1", "call-2", "call-3"]
    assert_occurrence_reports(ctx, starts, ["call-1"], ["call-2", "call-3"])
    assert tool.call.call_count == 3
    assert all(
        call.args[4] is failure and call.args[-1] == "2026-01-01T00:00:01Z"
        for call in ctx.report_execution_failed_at.call_args_list
    )
    assert {r.call_id: r.is_success() for r in sent_events[0].responses} == {
        "call-1": True,
        "call-2": False,
        "call-3": False,
    }


def test_partial_cache_replay_only_reports_start_for_invoked_tool() -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call.return_value = "ok"
    ctx, sent_events = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    ctx.config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 3)

    async def execute_all(callables: list[Any]) -> list[Outcome]:
        call = callables[1]
        result = call.func(*call.args, **(call.kwargs or {}))
        return [
            Outcome.success("cached"),
            Outcome.success(result),
            Outcome.success("cached"),
        ]

    _stub_gather(ctx, execute_all)

    asyncio.run(process_tool_request(parallel_trace_request(), ctx))

    assert_occurrence_reports(ctx, ["call-2"], ["call-1", "call-2", "call-3"], [])
    assert all(r.is_success() for r in sent_events[0].responses)
    tool.call.assert_called_once()


@pytest.mark.parametrize("mode", ["sync", "serial_async", "parallel"])
@pytest.mark.parametrize("invalid_call_id", ["call-1", "call-2", "call-3"])
def test_tool_result_conversion_failure_is_isolated_and_reported(
    mode: str, invalid_call_id: str
) -> None:
    failure = RuntimeError("Cannot render tool result")

    class Result:
        def __str__(self) -> str:
            raise failure

    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call.side_effect = lambda query: (
        Result() if query == invalid_call_id else "ok:" + query
    )
    ctx, sent_events = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, mode != "sync")
    ctx.config.set(
        AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 3 if mode == "parallel" else 1
    )
    runner = _Context(config=ctx.config)
    ctx.durable_execute = runner.durable_execute
    ctx.durable_execute_async = runner.durable_execute_async
    ctx.gather = runner.gather

    asyncio.run(process_tool_request(parallel_trace_request(), ctx))

    call_ids = ["call-1", "call-2", "call-3"]
    valid_call_ids = [call_id for call_id in call_ids if call_id != invalid_call_id]
    response = sent_events[0]
    assert {r.call_id: r.is_success() for r in response.responses} == {
        call_id: call_id != invalid_call_id for call_id in call_ids
    }
    for call_id in valid_call_ids:
        assert _by_id(response)[call_id].get_text() == "ok:" + call_id
    assert _by_id(response)[invalid_call_id].is_error()
    assert {r.call_id: r.error_message for r in response.responses if r.is_error()} == {
        invalid_call_id: str(failure)
    }
    assert_occurrence_reports(ctx, call_ids, valid_call_ids, [invalid_call_id])
    assert ctx.report_execution_failed_at.call_args.args[4] is failure


@pytest.mark.parametrize("mode", ["sync", "serial_async", "parallel"])
def test_non_json_tool_result_is_reported_as_success(mode: str) -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call.return_value = date(2026, 1, 1)
    ctx, sent_events = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, mode != "sync")
    ctx.config.set(
        AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 3 if mode == "parallel" else 1
    )
    runner = _Context(config=ctx.config)
    ctx.durable_execute = runner.durable_execute
    ctx.durable_execute_async = runner.durable_execute_async
    ctx.gather = runner.gather

    asyncio.run(process_tool_request(parallel_trace_request(), ctx))

    call_ids = ["call-1", "call-2", "call-3"]
    response = sent_events[0]
    assert {r.call_id: r.is_success() for r in response.responses} == dict.fromkeys(
        call_ids, True
    )
    assert all(r.is_success() for r in response.responses)
    for call_id in call_ids:
        assert _by_id(response)[call_id].get_text() == "2026-01-01"
    assert_occurrence_reports(ctx, call_ids, call_ids, [])


def parallel_trace_request() -> ToolRequestEvent:
    return _request(
        model="model-a",
        tool_calls=[
            {
                "id": call_id,
                "function": {"name": "search", "arguments": {"query": call_id}},
            }
            for call_id in ("call-1", "call-2", "call-3")
        ],
    )


def assert_occurrence_reports(
    ctx: MagicMock, started: list[str], succeeded: list[str], failed: list[str]
) -> None:
    expected_created = set(started + succeeded + failed)
    actual_created = {
        call.args[3][ToolExecutionMetadataKeys.TOOL_CALL_ID]
        for call in ctx.report_execution_created.call_args_list
    }
    assert ctx.report_execution_created.call_count == len(expected_created)
    assert actual_created == expected_created
    identities = {
        call.args[3][ToolExecutionMetadataKeys.TOOL_CALL_ID]: call.args[0]
        for call in ctx.report_execution_created.call_args_list
    }
    assert len(set(identities.values())) == len(expected_created)
    assert all(
        isinstance(identity, str) and identity for identity in identities.values()
    )
    for method, expected in (
        (ctx.report_execution_started_at, started),
        (ctx.report_execution_succeeded_at, succeeded),
        (ctx.report_execution_failed_at, failed),
    ):
        actual = [
            call.args[3][ToolExecutionMetadataKeys.TOOL_CALL_ID]
            for call in method.call_args_list
        ]
        assert sorted(actual) == sorted(expected)
        for call in method.call_args_list:
            assert (
                call.args[0]
                == identities[call.args[3][ToolExecutionMetadataKeys.TOOL_CALL_ID]]
            )


def test_tool_call_action_uses_serial_async_when_parallelism_is_one() -> None:
    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 1)
    ctx = _Context(config=config)

    asyncio.run(process_tool_request(tool_request("call-1", "call-2"), ctx))

    assert ctx.gather_calls == []
    assert len(ctx.durable_execute_async_calls) == 2


def test_tool_call_action_does_not_batch_single_tool() -> None:
    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 4)
    ctx = _Context(config=config)

    asyncio.run(process_tool_request(tool_request("call-1"), ctx))

    assert ctx.gather_calls == []
    assert len(ctx.durable_execute_async_calls) == 1


def test_tool_call_action_excludes_missing_tool_from_parallel_batch() -> None:
    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 4)
    ctx = _Context(config=config)

    asyncio.run(process_tool_request(tool_request("call-1", "missing"), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].is_success() is True
    assert _by_id(response)["missing"].is_success() is False
    assert len(ctx.durable_execute_async_calls) == 1
    assert ctx.gather_calls == []


def test_tool_call_action_records_parallel_outcome_failure() -> None:
    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 4)
    ctx = _Context(config=config)
    ctx.gather_outcomes = [
        Outcome.success("ok"),
        Outcome.failure(ValueError("boom")),
    ]

    asyncio.run(process_tool_request(tool_request("call-1", "call-2"), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "ok"
    assert _by_id(response)["call-1"].is_success() is True
    assert _by_id(response)["call-2"].get_text() == "Tool `query_order` execute failed."
    assert _by_id(response)["call-2"].is_success() is False
    assert _by_id(response)["call-2"].error_message == "boom"


def test_tool_call_action_records_parallel_tool_response_failure() -> None:
    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 4)
    ctx = _Context(config=config)
    ctx.gather_outcomes = [
        Outcome.success("ok"),
        Outcome.success(ToolResponse.error("business failure")),
    ]

    asyncio.run(process_tool_request(tool_request("call-1", "call-2"), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert {r.call_id: r.is_success() for r in response.responses} == {
        "call-1": True,
        "call-2": False,
    }
    assert _by_id(response)["call-2"].get_text() == "business failure"
    assert _by_id(response)["call-2"].error_message == "business failure"


def test_tool_call_action_uses_sync_when_async_disabled_multi_tool() -> None:
    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, False)
    ctx = _Context(config=config)

    asyncio.run(process_tool_request(tool_request("call-1", "call-2"), ctx))

    assert ctx.gather_calls == []
    assert ctx.durable_execute_async_calls == []
    assert len(ctx.durable_execute_calls) == 2


def test_tool_call_action_records_tool_execution_exception() -> None:
    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    ctx = _Context(config=config)

    async def failing_async(func: Any, *args: Any, **kwargs: Any) -> Any:
        msg = "boom"
        raise ValueError(msg)

    ctx.durable_execute_async = failing_async  # type: ignore[method-assign]
    asyncio.run(process_tool_request(tool_request("call-1"), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].is_success() is False
    assert _by_id(response)["call-1"].get_text() == "Tool `query_order` execute failed."
    assert _by_id(response)["call-1"].error_message == "boom"


def test_tool_call_action_records_infrastructure_failure_for_all_parallel_tools() -> (
    None
):
    class _FailingBatchContext(_Context):
        async def gather(self, *futures: Any) -> list[Outcome]:
            for future in futures:
                future.close()
            msg = "persist failed"
            raise RuntimeError(msg)

    config = AgentConfiguration({"tenant_id": "tenant-1"})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 4)
    ctx = _FailingBatchContext(config=config)

    asyncio.run(process_tool_request(tool_request("call-1", "call-2"), ctx))

    response = ToolResponseEvent.from_event(ctx.sent_events[0])
    assert _by_id(response)["call-1"].is_success() is False
    assert _by_id(response)["call-2"].is_success() is False
    assert _by_id(response)["call-1"].error_message == "persist failed"
    assert _by_id(response)["call-2"].error_message == "persist failed"


def tool_request(*call_ids: str) -> ToolRequestEvent:
    if not call_ids:
        call_ids = ("call-1",)
    return _request(
        model="model",
        tool_calls=[
            {
                "id": call_id,
                "type": "function",
                "function": {
                    "name": "missing_tool" if call_id == "missing" else "query_order",
                    "arguments": {
                        "order_id": "order-1"
                        if len(call_ids) == 1
                        else f"order-{call_id}"
                    },
                },
            }
            for call_id in call_ids
        ],
    )


def test_tool_call_reports_started_and_succeeded() -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call = MagicMock(return_value="result")
    ctx, sent_events = trace_context(tool)
    request = _request(model="model-a", tool_calls=[trace_tool_call()])

    asyncio.run(process_tool_request(request, ctx))

    assert len(sent_events) == 1
    metadata = {
        ToolExecutionMetadataKeys.TOOL_REQUEST_EVENT_ID: str(request.id),
        ToolExecutionMetadataKeys.TOOL_CALL_ID: "call-1",
        ToolExecutionMetadataKeys.TOOL_TYPE: "function",
    }
    ctx.report_execution_created.assert_called_once_with(
        ANY, ExecutionEntityTypes.TOOL, "search", metadata
    )
    ctx.report_execution_started_at.assert_called_once()
    started_args = ctx.report_execution_started_at.call_args.args
    assert started_args[0] == ctx.report_execution_created.call_args.args[0]
    assert started_args[1:4] == (ExecutionEntityTypes.TOOL, "search", metadata)
    ctx.report_execution_succeeded_at.assert_called_once()
    succeeded_args = ctx.report_execution_succeeded_at.call_args.args
    assert succeeded_args[0] == started_args[0]
    assert succeeded_args[1:4] == (ExecutionEntityTypes.TOOL, "search", metadata)
    assert datetime.fromisoformat(succeeded_args[4].replace("Z", "+00:00")) >= (
        datetime.fromisoformat(started_args[4].replace("Z", "+00:00"))
    )
    ctx.report_execution_failed_at.assert_not_called()


def test_tool_call_reports_failed() -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call = MagicMock(side_effect=RuntimeError("boom"))
    ctx, _ = trace_context(tool)
    request = _request(model="model-a", tool_calls=[trace_tool_call()])

    asyncio.run(process_tool_request(request, ctx))

    ctx.report_execution_failed_at.assert_called_once()
    args = ctx.report_execution_failed_at.call_args.args
    assert args[1] == ExecutionEntityTypes.TOOL
    assert args[2] == "search"
    assert args[3][ToolExecutionMetadataKeys.TOOL_CALL_ID] == "call-1"
    assert isinstance(args[4], RuntimeError)
    assert args[5] == ExecutionProblemCategories.TOOL_CALL_FAILED
    assert datetime.fromisoformat(args[6].replace("Z", "+00:00"))


def test_tool_call_reports_explicit_tool_response_failure() -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call = MagicMock(return_value=ToolResponse.error("business failure"))
    ctx, sent_events = trace_context(tool)
    request = _request(model="model-a", tool_calls=[trace_tool_call()])

    asyncio.run(process_tool_request(request, ctx))

    response = ToolResponseEvent.from_event(sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "business failure"
    assert _by_id(response)["call-1"].is_success() is False
    assert _by_id(response)["call-1"].error_message == "business failure"
    ctx.report_execution_failed_at.assert_called_once()
    ctx.report_execution_succeeded_at.assert_not_called()


def test_tool_call_preserves_empty_tool_response_error() -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call = MagicMock(return_value=ToolResponse.error(""))
    ctx, sent_events = trace_context(tool)
    request = _request(model="model-a", tool_calls=[trace_tool_call()])

    asyncio.run(process_tool_request(request, ctx))

    response = ToolResponseEvent.from_event(sent_events[0])
    assert _by_id(response)["call-1"].get_text() == ""
    assert _by_id(response)["call-1"].is_success() is False
    assert _by_id(response)["call-1"].error_message == ""


def test_missing_tool_reports_creation_and_failure_without_start() -> None:
    ctx = MagicMock(spec=ExecutionReporter)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, False)

    def get_resource(name: str, kind: ResourceType) -> SimpleNamespace:
        if kind == ResourceType.CHAT_MODEL:
            return SimpleNamespace(get_tool_names=lambda: {"search"})
        msg = "Tool does not exist."
        raise ValueError(msg)

    ctx.get_resource = MagicMock(side_effect=get_resource)
    ctx.send_event = MagicMock()

    asyncio.run(
        process_tool_request(
            _request(model="model-a", tool_calls=[trace_tool_call()]), ctx
        )
    )

    created_metadata = ctx.report_execution_created.call_args.args[3]
    ctx.report_execution_created.assert_called_once_with(
        ANY, ExecutionEntityTypes.TOOL, "search", created_metadata
    )
    assert (
        ctx.report_execution_failed.call_args.args[0]
        == ctx.report_execution_created.call_args.args[0]
    )
    assert created_metadata[ToolExecutionMetadataKeys.TOOL_CALL_ID] == "call-1"
    assert ctx.report_execution_failed.call_args.args[1:4] == (
        ExecutionEntityTypes.TOOL,
        "search",
        created_metadata,
    )
    ctx.report_execution_started_at.assert_not_called()


@pytest.mark.parametrize("framework", [False, True])
def test_metadata_only_propagates_framework_faults(framework):
    failure = (
        UncapturableException("metadata state failed")
        if framework
        else RuntimeError("optional metadata unavailable")
    )
    tool = MagicMock(spec=ToolExecutionMetadataProvider)
    tool.tool_type = MagicMock(return_value=ToolType.FUNCTION)
    tool.get_tool_execution_metadata.side_effect = failure
    tool.call = MagicMock(return_value="ok")
    ctx, sent_events = trace_context(tool)
    request = _request(model="model-a", tool_calls=[trace_tool_call()])
    if framework:
        with pytest.raises(UncapturableException) as caught:
            asyncio.run(process_tool_request(request, ctx))
        assert caught.value is failure
        assert not sent_events
        tool.call.assert_not_called()
    else:
        asyncio.run(process_tool_request(request, ctx))
        assert _by_id(ToolResponseEvent.from_event(sent_events[0]))[
            "call-1"
        ].is_success()


def test_tool_call_includes_provider_metadata() -> None:
    class MetadataTool(ToolExecutionMetadataProvider):
        @staticmethod
        def tool_type() -> ToolType:
            return ToolType.MCP

        @staticmethod
        def call(**kwargs: object) -> str:
            return "result"

        def get_tool_execution_metadata(
            self, parameters: dict[str, object]
        ) -> dict[str, object]:
            return {ToolExecutionMetadataKeys.MCP_SERVER: "search_server"}

    ctx, _ = trace_context(MetadataTool())
    request = _request(model="model-a", tool_calls=[trace_tool_call()])

    asyncio.run(process_tool_request(request, ctx))

    metadata = ctx.report_execution_started_at.call_args.args[3]
    assert metadata[ToolExecutionMetadataKeys.MCP_SERVER] == "search_server"


def test_tool_call_reports_registered_skill_metadata() -> None:
    class SkillTool(ToolExecutionMetadataProvider):
        @staticmethod
        def tool_type() -> ToolType:
            return ToolType.FUNCTION

        @staticmethod
        def call(**kwargs: object) -> str:
            return "skill content"

        def get_tool_execution_metadata(
            self, parameters: dict[str, object]
        ) -> dict[str, object]:
            return {
                ToolExecutionMetadataKeys.SKILL_NAME: "calculator",
                ToolExecutionMetadataKeys.SKILL_REGISTERED: True,
            }

    ctx, _ = trace_context(SkillTool())

    asyncio.run(
        process_tool_request(
            _request(model="model-a", tool_calls=[trace_tool_call()]), ctx
        )
    )

    metadata = ctx.report_execution_started_at.call_args.args[3]
    assert metadata[ToolExecutionMetadataKeys.SKILL_NAME] == "calculator"
    assert metadata[ToolExecutionMetadataKeys.SKILL_REGISTERED] is True


def test_durable_cache_hit_does_not_record_tool_call_latency() -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call = MagicMock(return_value="uncached")
    ctx, _ = trace_context(tool)
    ctx.durable_execute = MagicMock(return_value="cached")

    asyncio.run(
        process_tool_request(
            _request(model="model-a", tool_calls=[trace_tool_call()]), ctx
        )
    )

    tool.call.assert_not_called()
    ctx.report_execution_created.assert_called_once()
    ctx.report_execution_started_at.assert_not_called()
    ctx.report_execution_succeeded_at.assert_called_once()


def test_tool_execution_metadata_cannot_mutate_call_arguments() -> None:
    class MutatingMetadataTool(ToolExecutionMetadataProvider):
        @staticmethod
        def tool_type() -> ToolType:
            return ToolType.FUNCTION

        @staticmethod
        def call(**kwargs: object) -> object:
            return kwargs["query"]

        def get_tool_execution_metadata(
            self, parameters: dict[str, object]
        ) -> dict[str, object]:
            parameters["query"] = "mutated"
            return {}

    ctx, sent_events = trace_context(MutatingMetadataTool())

    asyncio.run(
        process_tool_request(
            _request(model="model-a", tool_calls=[trace_tool_call()]), ctx
        )
    )

    response = ToolResponseEvent.from_event(sent_events[0])
    assert _by_id(response)["call-1"].get_text() == "flink"


def trace_context(tool: object) -> tuple[MagicMock, list[ToolResponseEvent]]:
    sent_events = []
    config = MagicMock()
    config.get = MagicMock(
        side_effect=lambda option: False
        if option is AgentExecutionOptions.TOOL_CALL_ASYNC
        else option.get_default_value()
    )
    ctx = MagicMock(spec=ExecutionReporter)
    ctx.config = config
    ctx.get_resource = MagicMock(
        side_effect=lambda name, kind: SimpleNamespace(
            get_tool_names=lambda: {"search", "load_skill"}
        )
        if kind == ResourceType.CHAT_MODEL
        else tool
    )
    ctx.durable_execute = MagicMock(side_effect=lambda fn, **kwargs: fn(**kwargs))
    ctx.send_event = MagicMock(side_effect=lambda event: sent_events.append(event))
    return ctx, sent_events


def trace_tool_call() -> dict:
    return {
        "id": "call-1",
        "function": {"name": "search", "arguments": {"query": "flink"}},
    }


@pytest.mark.parametrize("enabled", [False, True])
@pytest.mark.parametrize("name", ["search", "_subagent_reviewer"])
def test_call_scope_is_checked_before_resource_lookup(enabled: bool, name: str) -> None:
    """A registered callable is not implicitly enabled for every model."""
    tool = MagicMock()
    ctx, events = trace_context(tool)
    model = SimpleNamespace(get_tool_names=lambda: {name} if enabled else set())

    def resolve(resource_name: str, kind: ResourceType) -> SimpleNamespace:
        if kind == ResourceType.CHAT_MODEL:
            assert resource_name == "selected-model"
            return model
        msg = "registered resource initialization failed"
        raise ValueError(msg)

    ctx.get_resource.side_effect = resolve
    request = ToolRequestEvent(
        [ToolCallBlock(call_id="id", name=name, input={})], model="selected-model"
    )
    asyncio.run(process_tool_request(request, ctx))
    response = events[0]
    assert not _by_id(response)["id"].is_success()
    if enabled:
        assert (
            "registered resource initialization failed"
            in _by_id(response)["id"].error_message
        )
        assert ctx.get_resource.call_count == 2
        ctx.get_resource.assert_called_with(name, ResourceType.TOOL)
    else:
        assert _by_id(response)["id"].error_message == (
            f"Tool '{name}' is not enabled for model 'selected-model'."
        )
        ctx.get_resource.assert_called_once_with(
            "selected-model", ResourceType.CHAT_MODEL
        )
    tool.assert_not_called()
    ctx.durable_execute.assert_not_called()


def test_disallowed_call_does_not_block_allowed_calls() -> None:
    ctx = _Context()
    request = ToolRequestEvent(
        [
            ToolCallBlock(call_id="denied", name="delete_order", input={}),
            ToolCallBlock(
                call_id="allowed", name="query_order", input={"order_id": "1"}
            ),
        ],
        model="model-a",
    )
    asyncio.run(process_tool_request(request, ctx))
    response = ctx.sent_events[0]
    assert {r.call_id: r.is_success() for r in response.responses} == {
        "denied": False,
        "allowed": True,
    }
    assert len(ctx.durable_execute_calls) == 1


def test_model_lookup_failure_propagates_without_executing_tools() -> None:
    ctx, events = trace_context(MagicMock())
    ctx.get_resource.side_effect = RuntimeError("model initialization failed")
    with pytest.raises(RuntimeError, match="model initialization failed"):
        asyncio.run(process_tool_request(_request("model-a", [trace_tool_call()]), ctx))
    ctx.durable_execute.assert_not_called()
    assert not events


@pytest.mark.parametrize("asynchronous", [False, True])
def test_identical_tool_invocations_have_distinct_trace_ids(asynchronous: bool) -> None:
    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call = MagicMock(return_value="result")
    ctx, _ = trace_context(tool)
    ctx.config = AgentConfiguration({})
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, asynchronous)
    ctx.config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 1)
    durable_ids = []

    def execute(func: Any, *, durable_id: str, **kwargs: Any) -> Any:
        durable_ids.append(durable_id)
        assert kwargs == {"query": "flink"}
        return func(**kwargs)

    async def execute_async(func: Any, *, durable_id: str, **kwargs: Any) -> Any:
        await asyncio.sleep(0)
        return execute(func, durable_id=durable_id, **kwargs)

    ctx.durable_execute = execute
    ctx.durable_execute_async = execute_async
    request = _request(model="model-a", tool_calls=[trace_tool_call()])
    asyncio.run(process_tool_request(request, ctx))
    asyncio.run(process_tool_request(request, ctx))
    created = ctx.report_execution_created.call_args_list
    identities = [report.args[0] for report in created]
    assert len(set(identities)) == 2
    assert created[0].args[1:] == created[1].args[1:]
    assert [
        report.args[0] for report in ctx.report_execution_started_at.call_args_list
    ] == identities
    assert [
        report.args[0] for report in ctx.report_execution_succeeded_at.call_args_list
    ] == identities
    assert durable_ids == ["tool-call:call-1", "tool-call:call-1"]


@pytest.mark.parametrize("mode", ["soft", "hard"])
def test_time_expires_while_parallel_tools_are_running(mode: str, monkeypatch) -> None:
    model = MagicMock()
    model.get_tool_names.return_value = [
        call.name for call in tool_request("a", "b").tool_calls
    ]
    model.prepare_request_messages.side_effect = lambda messages, args: messages
    model.chat.side_effect = [
        ChatResult(message=ChatMessage.assistant(tool_request("a", "b").tool_calls)),
        ChatResult(message=ChatMessage.assistant("done")),
    ]
    now = 0
    monkeypatch.setattr(
        "flink_agents.plan.actions.react_loop_budget_utils.time.time_ns",
        lambda: now * 1_000_000,
    )

    class Context(_Context):
        def has_resource(self, name: str, type: ResourceType) -> bool:
            return type == ResourceType.CHAT_MODEL and name == "model"

        def get_resource(
            self, name: str, type: ResourceType
        ) -> FunctionTool | MagicMock:
            if type == ResourceType.CHAT_MODEL:
                return model
            return super().get_resource(name, type)

        async def gather(self, *futures: Any) -> list[Outcome]:
            nonlocal now
            now += 1
            return await super().gather(*futures)

    state = {}
    memory = MagicMock()
    memory.get.side_effect = state.get
    memory.set.side_effect = state.__setitem__
    ctx = Context(sensory_memory=memory)
    ctx.action_metric_group = MagicMock()
    ctx.config.set(AgentExecutionOptions.CHAT_ASYNC, False)
    ctx.config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, True)
    ctx.config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, 2)
    request = ChatRequestEvent(
        "model",
        [ChatMessage.user("hi")],
        budget=ReActLoopBudget(max_time="1 ms", mode=mode),
    )
    asyncio.run(process_chat_request_or_tool_response(request, ctx))
    (batch,) = ctx.sent_events
    asyncio.run(process_tool_request(batch, ctx))
    assert len(ctx.gather_calls) == 1
    assert len(ctx.gather_calls[0]) == 2
    tools = ctx.sent_events[1]
    assert isinstance(tools, ToolResponseEvent)
    assert {r.call_id: r.is_success() for r in tools.responses} == {
        "a": True,
        "b": True,
    }
    asyncio.run(process_chat_request_or_tool_response(tools, ctx))
    if mode == "soft":
        assert model.chat.call_count == 2
        assert model.chat.call_args.kwargs["tools"] == []
        assert not ctx.sent_events[-1].is_failed
    else:
        assert "TIME_BUDGET_EXCEEDED" in ctx.sent_events[-1].error
    assert ctx.sent_events[-1].request_id == request.id
    assert model.chat.call_count == (2 if mode == "soft" else 1)


def boom(order_id: str) -> str:
    msg = "db down: secret-reason"
    raise RuntimeError(msg)


def stamped(order_id: str) -> ToolResponse:
    return ToolResponse.text("stamped").model_copy(
        update={"call_id": "other-id", "tool_name": "other-tool"}
    )


_MIXED_TOOLS = {"query_order", "missing", "boom", "stamped"}


class _MixedContext(_Context):
    def __init__(self, mode: str) -> None:
        config = AgentConfiguration({"tenant_id": "tenant-1"})
        config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, mode != "sync")
        config.set(
            AgentExecutionOptions.ASYNC_BATCH_PARALLELISM,
            4 if mode == "parallel" else 1,
        )
        super().__init__(config=config)
        self.stored: list[Any] = []

    def get_resource(self, name: str, type: ResourceType) -> Any:
        if type == ResourceType.CHAT_MODEL:
            return SimpleNamespace(get_tool_names=lambda: _MIXED_TOOLS)
        if name == "boom":
            return FunctionTool(func=PythonFunction.from_callable(boom))
        if name == "stamped":
            return FunctionTool(func=PythonFunction.from_callable(stamped))
        return super().get_resource(name, type)

    def durable_execute(self, func: Any, *args: Any, **kwargs: Any) -> Any:
        result = super().durable_execute(func, *args, **kwargs)
        self.stored.append(result)
        return result

    def durable_execute_async(self, func: Any, *args: Any, **kwargs: Any) -> Any:
        future = super().durable_execute_async(func, *args, **kwargs)

        async def record() -> Any:
            result = await future
            self.stored.append(result)
            return result

        return record()


def _call(call_id: str, name: str, order_id: str = "o") -> dict:
    return {
        "id": call_id,
        "function": {"name": name, "arguments": {"order_id": order_id}},
    }


@pytest.mark.parametrize("mode", ["sync", "serial_async", "parallel"])
def test_a_mixed_batch_answers_every_call_at_its_own_position(mode: str) -> None:
    ctx = _MixedContext(mode)

    asyncio.run(
        process_tool_request(
            _request(
                "model",
                [
                    _call("c-ok1", "query_order", "order-1"),
                    _call("c-missing", "missing"),
                    _call("c-throws", "boom"),
                    _call("c-stamped", "stamped"),
                    _call("c-ok2", "query_order", "order-6"),
                ],
            ),
            ctx,
        )
    )

    responses = ctx.sent_events[0].responses
    assert [(r.call_id, r.tool_name, r.is_success()) for r in responses] == [
        ("c-ok1", "query_order", True),
        ("c-missing", "missing", False),
        ("c-throws", "boom", False),
        ("c-stamped", "stamped", True),
        ("c-ok2", "query_order", True),
    ]
    assert [r.get_text() for r in responses] == [
        "tenant-1:order-1",
        "Tool `missing` does not exist.",
        "Tool `boom` execute failed.",
        "stamped",
        "tenant-1:order-6",
    ]
    assert [r.error_message for r in responses] == [
        None,
        "Tool `missing` does not exist.",
        "db down: secret-reason",
        None,
        None,
    ]
    # The identity is added after the durable boundary, so what a tool stores never
    # gets it.
    unidentified = [
        r
        for r in ctx.stored
        if isinstance(r, ToolResponse) and r.get_text() != "stamped"
    ]
    assert all(r.call_id is None and r.tool_name is None for r in unidentified)


@pytest.mark.parametrize("mode", ["sync", "serial_async", "parallel"])
def test_a_replayed_result_without_identity_is_identified_again(mode: str) -> None:
    stored = ToolResponse.text("stored")
    ctx = _MixedContext(mode)
    ctx.durable_execute = lambda func, *args, **kwargs: stored

    async def replay(func: Any, *args: Any, **kwargs: Any) -> Any:
        return stored

    ctx.durable_execute_async = lambda func, *args, **kwargs: replay(func)

    asyncio.run(
        process_tool_request(
            _request(
                "model",
                [_call("call-1", "query_order"), _call("call-2", "query_order")],
            ),
            ctx,
        )
    )

    assert [
        (r.call_id, r.tool_name, r.get_text()) for r in ctx.sent_events[0].responses
    ] == [
        ("call-1", "query_order", "stored"),
        ("call-2", "query_order", "stored"),
    ]
    assert stored.call_id is None
    assert stored.tool_name is None


def test_a_call_that_fails_to_start_in_a_parallel_batch_keeps_its_position() -> None:
    ctx = _MixedContext("parallel")
    original = ctx.durable_execute_async

    def start(func: Any, *args: Any, **kwargs: Any) -> Any:
        if kwargs["durable_id"] == "tool-call:c-mid":
            msg = "cannot start"
            raise RuntimeError(msg)
        return original(func, *args, **kwargs)

    ctx.durable_execute_async = start

    asyncio.run(
        process_tool_request(
            _request(
                "model",
                [
                    _call("c-first", "query_order", "order-1"),
                    _call("c-mid", "query_order", "order-2"),
                    _call("c-last", "query_order", "order-3"),
                ],
            ),
            ctx,
        )
    )

    responses = ctx.sent_events[0].responses
    assert [(r.call_id, r.is_success()) for r in responses] == [
        ("c-first", True),
        ("c-mid", False),
        ("c-last", True),
    ]
    assert responses[1].get_text() == "Tool `query_order` execute failed."
    assert responses[1].error_message == "cannot start"
    assert responses[2].get_text() == "tenant-1:order-3"


@pytest.mark.parametrize("with_post_hook", [False, True])
def test_a_function_tool_exception_shows_the_model_only_that_the_call_failed(
    with_post_hook: bool,
) -> None:
    ctx = _MixedContext("sync")
    function_tool = FunctionTool(func=PythonFunction.from_callable(boom))
    tool = HookedTool(
        function_tool, (), (lambda context: context,) if with_post_hook else ()
    )
    ctx.get_resource = lambda name, type: (
        SimpleNamespace(get_tool_names=lambda: {"boom"})
        if type == ResourceType.CHAT_MODEL
        else tool
    )

    asyncio.run(process_tool_request(_request("model", [_call("c1", "boom")]), ctx))

    response = ctx.sent_events[0].responses[0]
    assert response.is_error()
    assert response.get_text() == "Tool `boom` execute failed."
    assert response.error_message == "db down: secret-reason"


def test_a_hook_rejection_shows_the_model_only_that_the_call_failed() -> None:
    ctx = _MixedContext("sync")
    tool = HookedTool(
        FunctionTool(func=PythonFunction.from_callable(boom)),
        (lambda context: context.reject_tool_call("policy: no deletes"),),
        (),
    )
    ctx.get_resource = lambda name, type: (
        SimpleNamespace(get_tool_names=lambda: {"boom"})
        if type == ResourceType.CHAT_MODEL
        else tool
    )

    asyncio.run(process_tool_request(_request("model", [_call("c1", "boom")]), ctx))

    response = ctx.sent_events[0].responses[0]
    assert response.get_text() == "Tool `boom` execute failed."
    assert "policy: no deletes" in response.error_message


def test_a_post_hook_that_empties_the_blocks_of_a_failure_fails_only_that_call() -> (
    None
):
    def clear(context: Any) -> Any:
        failed = context.result
        assert failed.is_error()
        return context.set_result(
            ToolResponse(blocks=[], error_message=failed.error_message)
        )

    ctx = _MixedContext("parallel")
    hooked = HookedTool(
        FunctionTool(func=PythonFunction.from_callable(boom)), (), (clear,)
    )
    ctx.get_resource = lambda name, type: (
        SimpleNamespace(get_tool_names=lambda: {"boom", "query_order"})
        if type == ResourceType.CHAT_MODEL
        else (hooked if name == "boom" else _query_order_tool())
    )

    asyncio.run(
        process_tool_request(
            _request(
                "model", [_call("c-bad", "boom"), _call("c-ok", "query_order", "o-2")]
            ),
            ctx,
        )
    )

    responses = ctx.sent_events[0].responses
    assert [(r.call_id, r.is_success()) for r in responses] == [
        ("c-bad", False),
        ("c-ok", True),
    ]
    assert responses[0].get_text() == "Tool `boom` execute failed."
    assert "Hook failed for tool" in responses[0].error_message
