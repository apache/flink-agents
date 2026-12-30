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
import os
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass, replace
from datetime import timedelta
from pathlib import Path
from typing import Any, Callable, Dict, List, Sequence
from unittest.mock import MagicMock

import cloudpickle
import pytest
from pydantic import BaseModel

from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole
from flink_agentic_streams.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
)
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.core_options import AgentExecutionOptions
from flink_agentic_streams.api.events.context_retrieval_event import (
    ContextRetrievalRequestEvent,
)
from flink_agentic_streams.api.hooks import ChatHookContext
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import AsyncFuture, DurableFuture
from flink_agentic_streams.api.tests.model_configurations import ChatSetupConfiguration
from flink_agentic_streams.api.tools.tool import Tool
from flink_agentic_streams.api.trace import ExecutionReporter
from flink_agentic_streams.api.vector_stores.vector_store import (
    Document,
    VectorStoreQueryResult,
)
from flink_agentic_streams.plan.actions.context_retrieval_action import (
    process_context_retrieval_request,
)
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.exceptions import UncapturableException
from flink_agentic_streams.runtime.durable_exception import (
    deserialize_durable_exception,
)
from flink_agentic_streams.runtime.durable_execution import (
    durable_identity_for_call,
)
from flink_agentic_streams.runtime.flink_runner_context import (
    FlinkRunnerContext,
    create_async_thread_pool,
)


@dataclass
class _StoredCallResult:
    function_id: str
    status: str
    result_payload: bytes | None = None
    exception_payload: bytes | None = None


def _stored_call(
    func: Callable[..., Any],
    *args: Any,
    status: str,
    **kwargs: Any,
) -> _StoredCallResult:
    function_id = durable_identity_for_call(func, args, kwargs or None)
    return _StoredCallResult(
        function_id=function_id,
        status=status,
    )


class _FakeJavaRunnerContext:
    def checkMailboxThread(self) -> None:
        pass

    def getActiveScopeName(self) -> None:
        return None

    def __init__(self) -> None:
        self.call_results: list[_StoredCallResult] = []
        self.current_call_index = 0
        self.operations: list[str] = []

    def getCurrentCallIndex(self) -> int:
        return self.current_call_index

    def getCurrentCallResultFields(self) -> list[Any] | None:
        self.operations.append("peek")
        if self.current_call_index < len(self.call_results):
            current = self.call_results[self.current_call_index]
            return [
                current.function_id,
                current.status,
                current.result_payload,
                current.exception_payload,
            ]
        return None

    def recordCallCompletion(
        self,
        function_id: str,
        result_payload: bytes | None,
        exception_payload: bytes | None,
    ) -> None:
        self.operations.append("record")
        status = "FAILED" if exception_payload is not None else "SUCCEEDED"
        self.call_results.append(
            _StoredCallResult(
                function_id=function_id,
                status=status,
                result_payload=result_payload,
                exception_payload=exception_payload,
            )
        )
        self.current_call_index += 1

    def appendPendingCall(self, function_id: str) -> None:
        self.operations.append("append_pending")
        self.call_results.append(
            _StoredCallResult(
                function_id=function_id,
                status="PENDING",
            )
        )

    def finalizeCurrentCall(
        self,
        function_id: str,
        result_payload: bytes | None,
        exception_payload: bytes | None,
    ) -> None:
        self.operations.append("finalize")
        current = self.call_results[self.current_call_index]
        assert current.status == "PENDING"
        assert current.function_id == function_id
        self.call_results[self.current_call_index] = _StoredCallResult(
            function_id=function_id,
            status="FAILED" if exception_payload is not None else "SUCCEEDED",
            result_payload=result_payload,
            exception_payload=exception_payload,
        )
        self.current_call_index += 1

    def clearCallResultsFromCurrentIndexAndPersist(self) -> None:
        self.operations.append("clear")
        self.call_results = self.call_results[: self.current_call_index]

    def reservePendingBatch(self, function_ids: list[str]) -> None:
        self.operations.append(f"reserve:{len(function_ids)}")
        for function_id in function_ids:
            self.call_results.append(
                _StoredCallResult(
                    function_id=function_id,
                    status="PENDING",
                )
            )

    def finalizeCallAt(
        self,
        index: int,
        function_id: str,
        result_payload: bytes | None,
        exception_payload: bytes | None,
    ) -> None:
        self.operations.append(f"finalize_at:{index}")
        current = self.call_results[index]
        assert current.status == "PENDING"
        assert current.function_id == function_id
        self.call_results[index] = _StoredCallResult(
            function_id=function_id,
            status="FAILED" if exception_payload is not None else "SUCCEEDED",
            result_payload=result_payload,
            exception_payload=exception_payload,
        )

    def clearCallResultsFromAndPersist(self, index: int) -> None:
        self.operations.append(f"clear_at:{index}")
        self.call_results = self.call_results[:index]

    def advanceCallIndexBy(self, count: int) -> None:
        self.operations.append(f"advance:{count}")
        self.current_call_index += count


def _create_runner_context(
    j_runner_context: _FakeJavaRunnerContext,
    config: AgentConfiguration | None = None,
    executor_workers: int = 2,
) -> FlinkRunnerContext:
    ctx = FlinkRunnerContext.__new__(FlinkRunnerContext)
    ctx._j_runner_context = j_runner_context
    ctx.executor = create_async_thread_pool(executor_workers)
    ctx._FlinkRunnerContext__agent_plan = None
    ctx._FlinkRunnerContext__ltm = None
    ctx._FlinkRunnerContext__config = config or AgentConfiguration({})
    return ctx


def _close_runner_context(ctx: FlinkRunnerContext) -> None:
    ctx.executor.shutdown(wait=True)


@pytest.mark.parametrize("asynchronous", [False, True])
@pytest.mark.parametrize("failure", ["provider", "reject", "post"])
def test_chat_failure_outcome_replays_without_provider_call(
    asynchronous: bool, failure: str
) -> None:
    from flink_agentic_streams.api.hooks import CallRejectedError, HookExecutionError
    from flink_agentic_streams.plan.actions.chat_model_action import (
        _chat_with_retries,
        _ChatAttemptFailed,
        _InvocationFailure,
    )
    from flink_agentic_streams.plan.chat.chat_hook_chain import (
        ChatHookChain,
        ChatRuntimeContext,
        NamedChatHook,
    )
    from flink_agentic_streams.plan.chat.chat_tool_resolver import ChatToolResolver
    from flink_agentic_streams.plan.chat.hooked_chat_model import HookedChatModelSetup

    class Runner(ExecutionReporter, ChatRuntimeContext):
        pass

    steps = []
    prepared_on = []

    def resolve_tool(name: str, resource_type: ResourceType) -> Tool:
        assert resource_type == ResourceType.TOOL
        prepared_on.append((name, threading.current_thread()))
        tool = MagicMock(spec=Tool)
        tool.name = name
        return tool

    def pre(c: ChatHookContext) -> ChatHookContext:
        steps.append("pre")
        if failure == "reject":
            return c.reject_chat_call("denied")
        return c.replace_arguments(replace(c.request.arguments, tool_names=["extra"]))

    def post(c: ChatHookContext) -> ChatHookContext:
        steps.append("post")
        msg = "post failed"
        raise ValueError(msg)

    model = MagicMock(model="m", skills=None)
    model.resource_context.get_resource.side_effect = resolve_tool
    model.get_tool_names.return_value = []
    model._get_tools.return_value = []
    model.render_prompt.return_value = []
    if failure == "provider":
        model.chat.side_effect = ValueError("provider unavailable")
    else:
        model.chat.return_value = ChatResult(message=ChatMessage.assistant("draft"))
    expected, reason = {
        "provider": (_InvocationFailure, "ValueError: provider unavailable"),
        "reject": (CallRejectedError, "denied"),
        "post": (HookExecutionError, "ValueError: post failed"),
    }[failure]
    store = _FakeJavaRunnerContext()
    for _ in range(2):
        store.current_call_index = 0
        runner = _create_runner_context(store)
        ctx = MagicMock(spec=Runner)
        hooks = ChatHookChain(
            (NamedChatHook("pre", pre),), (NamedChatHook("post", post),)
        )
        ctx.action_metric_group = None
        ctx.sensory_memory = MagicMock()
        ctx.config = AgentConfiguration(
            {
                "chat.async": asynchronous,
                "model.max-retries": 0 if failure == "provider" else 2,
            }
        )
        ctx.durable_execute = runner.durable_execute
        ctx.durable_execute_async = runner.durable_execute_async
        ctx.durable_chat_async = runner.durable_chat_async
        resolver = ChatToolResolver(
            model.resource_context, lambda name: name == "extra"
        )
        ctx.get_resource = MagicMock(
            return_value=HookedChatModelSetup("m", model, hooks, resolver)
        )
        try:
            with pytest.raises(_ChatAttemptFailed, match=reason) as exc:
                _run_async(_chat_with_retries(uuid.uuid4(), "m", [], {}, None, ctx))
            assert isinstance(exc.value.error, expected)
        finally:
            _close_runner_context(runner)
    assert steps == (["pre", "post"] if failure == "post" else ["pre"])
    assert model.chat.call_count == (0 if failure == "reject" else 1)
    assert prepared_on == (
        [] if failure == "reject" else [("extra", threading.current_thread())]
    )
    assert [r.function_id for r in store.call_results] == (
        ["chat:pre"] if failure == "reject" else ["chat:pre", "chat"]
    )
    assert all(r.exception_payload is None for r in store.call_results)


@pytest.mark.parametrize("rag_async", [False, True])
def test_retrieval_replays_saved_documents(rag_async: bool) -> None:
    request = ContextRetrievalRequestEvent(query="flink", vector_store="docs")
    saved = VectorStoreQueryResult(documents=[Document(content="cached")])
    journal = _FakeJavaRunnerContext()
    journal.call_results.append(
        _StoredCallResult("rag-async", "SUCCEEDED", cloudpickle.dumps(saved))
    )
    ctx = _create_runner_context(journal, AgentConfiguration({"rag.async": rag_async}))
    store = MagicMock()
    store.query.return_value = VectorStoreQueryResult(documents=[])
    ctx.get_resource = MagicMock(return_value=store)
    ctx.send_event = MagicMock()
    try:
        _run_async(process_context_retrieval_request(request, ctx))
    finally:
        _close_runner_context(ctx)
    store.query.assert_not_called()
    ctx.send_event.assert_called_once()
    assert ctx.send_event.call_args.args[0].documents == saved.documents


def test_default_ids_survive_worker_restart(tmp_path: Path) -> None:
    """Record both calls in one interpreter and replay them under a different seed."""
    worker = (
        "from flink_agentic_streams.runtime.tests.test_flink_runner_context_reconcilable "
        "import _run_set_calls\n_run_set_calls()"
    )
    for seed in ("1", "2"):
        subprocess.run(
            [sys.executable, "-c", worker, str(tmp_path / "calls.pkl")],
            cwd=Path(__file__).resolve().parents[3],
            env={**os.environ, "PYTHONHASHSEED": seed},
            check=True,
            timeout=30,
        )


def _run_set_calls() -> None:
    path = Path(sys.argv[1])
    replay = path.exists()
    store = _FakeJavaRunnerContext()
    if replay:
        store.call_results = cloudpickle.loads(path.read_bytes())

    def query(filters) -> list[str]:
        if replay:
            pytest.fail("repeated a saved call")
        return sorted(filters["tags"])

    ctx = _create_runner_context(store)
    try:
        filters = {"tags": {"red", "blue"}}
        result = ctx.durable_execute(query, filters)
        assert result == ["blue", "red"]
        result = _run_async(ctx.durable_execute_async(query, filters=filters))
        assert result == ["blue", "red"]
        if not replay:
            path.write_bytes(cloudpickle.dumps(store.call_results))
    finally:
        _close_runner_context(ctx)


@pytest.mark.parametrize("asynchronous", [False, True])
def test_unsupported_argument_requires_id_before_journal_access(asynchronous):
    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    call = MagicMock(return_value="ok")
    items = [ChatMessage.user("hello")]
    execute = ctx.durable_execute_async if asynchronous else ctx.durable_execute
    try:
        with pytest.raises(TypeError, match="ChatMessage.*durable_id"):
            execute(call, items)
        call.assert_not_called()
        assert store.operations == []

        for _ in range(2):
            store.current_call_index = 0
            result = execute(call, items, durable_id="chat")
            assert (_run_async(result) if asynchronous else result) == "ok"
        call.assert_called_once_with(items)
        assert store.call_results[0].function_id == "chat"
    finally:
        _close_runner_context(ctx)


@pytest.mark.parametrize("reconciler", [None, lambda: "unexpected"])
def test_sync_call_keeps_id_when_callable_mutates_arguments(reconciler):
    """Replay starts with the original list even though the first call emptied it."""
    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    calls = []

    def consume(items) -> str:
        calls.append(items.pop())
        return "ok"

    try:
        for _ in range(2):
            store.current_call_index = 0
            assert ctx.durable_execute(consume, [1], reconciler=reconciler) == "ok"
        assert calls == [1]
    finally:
        _close_runner_context(ctx)


def _drain(iterator: Any) -> object:
    while True:
        try:
            iterator.send(None)
        except StopIteration as e:  # noqa: PERF203
            return e.value


def _run_async(result: Any) -> object:
    return _drain(result.__await__())


_WORKER_START_TIMEOUT_SECONDS = 30.0


def _await_workers(started: list[threading.Event]) -> None:
    deadline = time.monotonic() + _WORKER_START_TIMEOUT_SECONDS
    for index, event in enumerate(started):
        remaining = max(deadline - time.monotonic(), 0.0)
        assert event.wait(remaining), f"async worker {index} never started"


def _run_async_after_workers_started(
    result: Any, started: list[threading.Event]
) -> object:
    """Run a batch, pausing after submission until its workers have begun.

    A batch deadline is wall-clock from the first submission, so a test asserting
    that a slot was *started* when the timeout hits cannot leave thread startup
    racing that deadline: under CI load the worker has not begun yet and the slot
    is persisted as PENDING instead of FAILED. One generator step submits the
    batch; waiting there until every worker reports it began makes "started but
    unfinished" hold by construction, and the deadline has certainly passed by the
    time driving resumes.
    """
    iterator = result.__await__()
    iterator.send(None)
    _await_workers(started)
    return _drain(iterator)


class _ReplayAnswer(BaseModel):
    result: int


class _CountingConnection(BaseChatModelConnection):
    """Answers prose without a schema and JSON with one, counting each request.

    The first ``failing_schema_calls`` schema-carrying requests raise.
    """

    unconstrained_calls: int = 0
    schema_carrying_calls: int = 0
    failing_schema_calls: int = 0

    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        if output_schema is None:
            self.unconstrained_calls += 1
            return ChatResult(message=ChatMessage.assistant("the answer is 42"))
        self.schema_carrying_calls += 1
        if self.schema_carrying_calls <= self.failing_schema_calls:
            msg = "conversion call failed"
            raise RuntimeError(msg)
        return ChatResult(message=ChatMessage.assistant('{"result": 42}'))


class _NativeSetup(BaseChatModelSetup):
    _setup_configuration = ChatSetupConfiguration

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        return {}

    def will_apply_native_structured_output(
        self, output_schema: OutputSchema | None
    ) -> bool:
        return output_schema is not None


@pytest.mark.parametrize("asynchronous", [False, True])
@pytest.mark.parametrize(
    "finalization_failures", [0, 1], ids=["first-attempt", "after-retry"]
)
def test_native_finalization_replays_both_calls_without_provider_calls(
    asynchronous: bool, finalization_failures: int
) -> None:
    from flink_agentic_streams.plan.actions.chat_model_action import chat

    connection = _CountingConnection(failing_schema_calls=finalization_failures)
    chat_model = _NativeSetup(connection="c", model="m")
    chat_model._resolved_connection = connection
    store = _FakeJavaRunnerContext()
    sent_events: list = []

    def run_once() -> None:
        store.current_call_index = 0
        runner = _create_runner_context(store)
        ctx = MagicMock(spec=ExecutionReporter)
        ctx.has_resource = MagicMock(return_value=False)
        ctx.get_resource = MagicMock(return_value=chat_model)
        ctx.action_metric_group = None
        ctx.sensory_memory = MagicMock()
        ctx.sensory_memory.get = MagicMock(return_value=None)
        ctx.send_event = MagicMock(side_effect=sent_events.append)
        ctx.config = MagicMock()
        ctx.config.get = MagicMock(
            side_effect=lambda option: {
                id(AgentExecutionOptions.CHAT_ASYNC): asynchronous,
                id(AgentExecutionOptions.MODEL_MAX_RETRIES): finalization_failures,
                id(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL): timedelta(0),
            }.get(id(option), option.get_default_value())
        )
        ctx.durable_execute = runner.durable_execute
        ctx.durable_execute_async = runner.durable_execute_async
        try:
            _run_async(
                chat(
                    uuid.uuid4(),
                    "test-model",
                    [ChatMessage.of(MessageRole.USER, "hi")],
                    {},
                    OutputSchema(output_schema=_ReplayAnswer),
                    ctx,
                )
            )
        finally:
            _close_runner_context(runner)

    attempts = finalization_failures + 1
    run_once()
    calls_made = (connection.unconstrained_calls, connection.schema_carrying_calls)
    assert calls_made == (attempts, attempts)
    journal = [r.function_id for r in store.call_results]
    loop_id, finalize_id = journal[:2]
    assert loop_id != finalize_id
    assert journal == [loop_id, finalize_id] * attempts

    run_once()

    # A recovered run replays every answer, a failed finalization included, from
    # its own record.
    assert (connection.unconstrained_calls, connection.schema_carrying_calls) == (
        calls_made
    )
    assert [r.function_id for r in store.call_results] == journal
    assert store.current_call_index == len(journal)
    assert len(sent_events) == 2
    for event in sent_events:
        assert event.structured_output == _ReplayAnswer(result=42)


def _preload_pending(
    j_runner_context: _FakeJavaRunnerContext,
    func: Callable[..., Any],
    *args: Any,
    **kwargs: Any,
) -> None:
    j_runner_context.call_results.append(
        _StoredCallResult(
            function_id=durable_identity_for_call(func, args, kwargs or None),
            status="PENDING",
        )
    )


def _call_value(value: str) -> str:
    return f"call:{value}"


def test_flink_runner_context_sync_with_reconciler_executes_original_call() -> None:
    """Start a new durable call when no pending state exists."""
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)
    reconciler_called = False

    def reconciler() -> str:
        nonlocal reconciler_called
        reconciler_called = True
        return "reconciled:order-1"

    try:
        result = ctx.durable_execute(_call_value, "order-1", reconciler=reconciler)
    finally:
        _close_runner_context(ctx)

    assert result == "call:order-1"
    assert reconciler_called is False
    assert j_runner_context.operations == ["peek", "append_pending", "finalize"]
    assert j_runner_context.call_results[0].status == "SUCCEEDED"


def test_flink_runner_context_sync_reconciler_success() -> None:
    """Persist a recovered success without re-executing the original call."""
    j_runner_context = _FakeJavaRunnerContext()
    call_count = 0

    def tracked_call(value: str) -> str:
        nonlocal call_count
        call_count += 1
        return _call_value(value)

    _preload_pending(j_runner_context, tracked_call, "order-1")
    ctx = _create_runner_context(j_runner_context)

    try:
        result = ctx.durable_execute(
            tracked_call,
            "order-1",
            reconciler=lambda: "reconciled:order-1",
        )
    finally:
        _close_runner_context(ctx)

    assert result == "reconciled:order-1"
    assert call_count == 0
    assert j_runner_context.operations == ["peek", "finalize"]
    assert cloudpickle.loads(j_runner_context.call_results[0].result_payload) == (
        "reconciled:order-1"
    )


def test_flink_runner_context_sync_reconciler_exception_persists_failure() -> None:
    """Persist a recovered failure from the reconciler and re-raise it."""
    j_runner_context = _FakeJavaRunnerContext()
    call_count = 0

    def tracked_call(value: str) -> str:
        nonlocal call_count
        call_count += 1
        return _call_value(value)

    _preload_pending(j_runner_context, tracked_call, "order-1")
    ctx = _create_runner_context(j_runner_context)

    def reconciler() -> str:
        error_message = "failed:order-1"
        raise ValueError(error_message)

    try:
        with pytest.raises(ValueError, match="failed:order-1"):
            ctx.durable_execute(tracked_call, "order-1", reconciler=reconciler)
    finally:
        _close_runner_context(ctx)

    assert call_count == 0
    assert j_runner_context.operations == ["peek", "finalize"]
    assert j_runner_context.call_results[0].status == "FAILED"
    persisted_exception = deserialize_durable_exception(
        j_runner_context.call_results[0].exception_payload
    )
    assert isinstance(persisted_exception, ValueError)
    assert str(persisted_exception) == "failed:order-1"
    assert j_runner_context.current_call_index == 1


@pytest.mark.parametrize("mode", ["sync", "reconcile", "async"])
def test_mismatch_discards_stale_calls_before_execution(mode: str) -> None:
    """A mismatched call invalidates the entire suffix, including saved results."""
    store = _FakeJavaRunnerContext()
    store.call_results.extend(
        [
            _StoredCallResult("wrong-id", "PENDING"),
            _StoredCallResult("later", "SUCCEEDED", cloudpickle.dumps("stale")),
        ]
    )
    ctx = _create_runner_context(store)
    reconciler = MagicMock() if mode == "reconcile" else None

    def call() -> str:
        assert [slot.function_id for slot in store.call_results] == (
            [] if mode == "sync" else ["new-id"]
        )
        return "fresh"

    try:
        if mode == "async":
            result = _run_async(ctx.durable_execute_async(call, durable_id="new-id"))
        else:
            result = ctx.durable_execute(
                call, durable_id="new-id", reconciler=reconciler
            )
        assert result == "fresh"
        assert ctx.durable_execute(lambda: "next", durable_id="later") == "next"
    finally:
        _close_runner_context(ctx)
    if reconciler is not None:
        reconciler.assert_not_called()
    assert [(slot.function_id, slot.status) for slot in store.call_results] == [
        ("new-id", "SUCCEEDED"),
        ("later", "SUCCEEDED"),
    ]


def test_flink_runner_context_durable_execute_reexecutes_pending_after_batch_reservation() -> (
    None
):
    """Finalize matching pending slots in place during serial recovery."""
    j_runner_context = _FakeJavaRunnerContext()
    first_call_count = 0
    second_call_count = 0

    def first_call() -> str:
        nonlocal first_call_count
        first_call_count += 1
        return "one"

    def second_call() -> str:
        nonlocal second_call_count
        second_call_count += 1
        return "two"

    first_id = durable_identity_for_call(first_call, (), None)
    second_id = durable_identity_for_call(second_call, (), None)
    j_runner_context.call_results = [
        _StoredCallResult(
            function_id=first_id,
            status="PENDING",
        ),
        _StoredCallResult(
            function_id=second_id,
            status="PENDING",
        ),
    ]
    ctx = _create_runner_context(j_runner_context)

    try:
        assert ctx.durable_execute(first_call) == "one"
        assert ctx.durable_execute(second_call) == "two"
    finally:
        _close_runner_context(ctx)

    assert first_call_count == 1
    assert second_call_count == 1
    assert j_runner_context.current_call_index == 2
    assert len(j_runner_context.call_results) == 2
    assert j_runner_context.call_results[0].status == "SUCCEEDED"
    assert j_runner_context.call_results[1].status == "SUCCEEDED"
    assert j_runner_context.operations.count("finalize") == 2
    assert "record" not in j_runner_context.operations


def test_flink_runner_context_durable_execute_async_reexecutes_pending_after_batch_reservation() -> (
    None
):
    """Finalize matching pending slots in place during async serial recovery."""
    j_runner_context = _FakeJavaRunnerContext()
    call_count = 0

    def tracked_call(value: str) -> str:
        nonlocal call_count
        call_count += 1
        return f"call:{value}"

    function_id = durable_identity_for_call(tracked_call, ("order-1",), None)
    j_runner_context.call_results = [
        _StoredCallResult(
            function_id=function_id,
            status="PENDING",
        ),
    ]
    ctx = _create_runner_context(j_runner_context)

    try:
        async_result = ctx.durable_execute_async(tracked_call, "order-1")
        result = _run_async(async_result)
    finally:
        _close_runner_context(ctx)

    assert result == "call:order-1"
    assert call_count == 1
    assert j_runner_context.current_call_index == 1
    assert len(j_runner_context.call_results) == 1
    assert j_runner_context.call_results[0].status == "SUCCEEDED"
    assert j_runner_context.operations == ["peek", "advance:1", "finalize_at:0"]


def test_flink_runner_context_async_writes_pending_on_await() -> None:
    """Defer pending-state writes for async execution until await time."""
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)
    reconciler_called = False

    def reconciler() -> str:
        nonlocal reconciler_called
        reconciler_called = True
        return "reconciled:order-1"

    try:
        async_result = ctx.durable_execute_async(
            _call_value,
            "order-1",
            reconciler=reconciler,
        )
        assert j_runner_context.call_results == []
        assert j_runner_context.operations == []
        result = _run_async(async_result)
    finally:
        _close_runner_context(ctx)

    assert result == "call:order-1"
    assert reconciler_called is False
    assert j_runner_context.operations == [
        "peek",
        "append_pending",
        "advance:1",
        "finalize_at:0",
    ]
    assert j_runner_context.call_results[0].status == "SUCCEEDED"


def test_async_tool_replays_internal_result_and_reruns_hooks() -> None:
    from flink_agentic_streams.api.hooks import HookExecutionError, ToolHookContext
    from flink_agentic_streams.api.tools.tool import ToolType
    from flink_agentic_streams.api.tools.tool_response import ToolResponse
    from flink_agentic_streams.plan.tools.async_tool import AsyncTool, ToolCallContext
    from flink_agentic_streams.runtime.tool_hooks import AsyncHookedTool

    events = []

    def fetch() -> str:
        events.append("fetch")
        return "raw"

    class DurableTool(Tool, AsyncTool):
        @classmethod
        def tool_type(cls) -> ToolType:
            return ToolType.FUNCTION

        def call(self, **kwargs: Any) -> str:
            pytest.fail("unexpected synchronous tool call")

        async def call_async(self, ctx, call_context, /, **kwargs: Any) -> AsyncFuture:
            return ctx.durable_execute_async(fetch, durable_id="fetch")

    def before(ctx: ToolHookContext) -> ToolHookContext:
        events.append("pre")
        return ctx

    def after(ctx: ToolHookContext) -> ToolHookContext:
        events.append("post")
        if events.count("post") == 1:
            msg = "failure after durable completion"
            raise RuntimeError(msg)
        return ctx.set_result(ToolResponse.text(ctx.result.get_text() + "-post"))

    def attempt(store: _FakeJavaRunnerContext) -> str:
        ctx = _create_runner_context(store)
        try:
            tool = AsyncHookedTool(DurableTool(), (before,), (after,))
            future = _run_async(tool.call_async(ctx, ToolCallContext()))
            return _run_async(future).get_text()
        finally:
            _close_runner_context(ctx)

    first = _FakeJavaRunnerContext()
    with pytest.raises(HookExecutionError):
        attempt(first)
    assert [slot.status for slot in first.call_results] == ["SUCCEEDED"]

    restored = _FakeJavaRunnerContext()
    restored.call_results = first.call_results.copy()
    assert attempt(restored) == "raw-post"
    assert events == ["pre", "fetch", "post", "pre", "post"]


def test_flink_runner_context_async_future_is_deferred_and_reusable() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)
    call_count = 0

    def tracked_call() -> str:
        nonlocal call_count
        call_count += 1
        return "value"

    try:
        future = ctx.durable_execute_async(tracked_call)

        assert j_runner_context.operations == []

        first_result = _run_async(future)
        call_index_after_first_await = j_runner_context.current_call_index
        second_result = _run_async(future)
    finally:
        _close_runner_context(ctx)

    assert first_result == second_result == "value"
    assert call_count == 1
    assert j_runner_context.current_call_index == call_index_after_first_await == 1


def test_flink_runner_context_gather_reserves_before_execution() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    config = AgentConfiguration(
        {"async.batch.timeout": "-1 ms", "async.batch.parallelism": 2}
    )
    ctx = _create_runner_context(j_runner_context, config=config)
    observed_states: list[list[str]] = []

    def inspect_reservation(value: str) -> str:
        observed_states.append(
            [result.status for result in j_runner_context.call_results]
        )
        return value

    try:
        first = ctx.durable_execute_async(inspect_reservation, "one")
        second = ctx.durable_execute_async(inspect_reservation, "two")

        assert j_runner_context.operations == []
        assert j_runner_context.call_results == []

        outcomes = _run_async(ctx.gather(first, second))

        call_index_after_gather = j_runner_context.current_call_index
        first_value = _run_async(first)
        second_value = _run_async(second)
    finally:
        _close_runner_context(ctx)

    assert [outcome.value for outcome in outcomes] == ["one", "two"]
    assert all(len(states) == 2 for states in observed_states)
    assert observed_states[0] == ["PENDING", "PENDING"]
    assert first_value == "one"
    assert second_value == "two"
    assert j_runner_context.current_call_index == call_index_after_gather == 2


def test_flink_runner_context_gather_caches_child_failure() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)
    call_count = 0

    def failing_call() -> None:
        nonlocal call_count
        call_count += 1
        msg = "call failed"
        raise ValueError(msg)

    try:
        future = ctx.durable_execute_async(failing_call)
        outcomes = _run_async(ctx.gather(future))
        call_index_after_gather = j_runner_context.current_call_index

        with pytest.raises(ValueError, match="call failed"):
            _run_async(future)
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].is_failure()
    assert call_count == 1
    assert j_runner_context.current_call_index == call_index_after_gather == 1


def test_gather_reuses_resolved_future_before_composition() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)
    call_count = 0

    def tracked_call() -> str:
        nonlocal call_count
        call_count += 1
        return "value"

    try:
        future = ctx.durable_execute_async(tracked_call)
        assert _run_async(future) == "value"
        operations_after_child = list(j_runner_context.operations)

        outcomes = _run_async(ctx.gather(future))
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].value == "value"
    assert call_count == 1
    assert j_runner_context.operations == operations_after_child
    assert j_runner_context.current_call_index == 1


def test_gather_reuses_resolved_future_after_composition() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)
    call_counts = {"one": 0, "two": 0}

    def tracked_call(value: str) -> str:
        call_counts[value] += 1
        return value

    try:
        first = ctx.durable_execute_async(tracked_call, "one")
        second = ctx.durable_execute_async(tracked_call, "two")
        gathered = ctx.gather(first, second)

        assert _run_async(first) == "one"
        outcomes = _run_async(gathered)
    finally:
        _close_runner_context(ctx)

    assert [outcome.value for outcome in outcomes] == ["one", "two"]
    assert call_counts == {"one": 1, "two": 1}
    assert j_runner_context.operations.count("append_pending") == 2
    assert j_runner_context.current_call_index == 2


def test_gather_reuses_resolved_failure_as_outcome() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)
    failure = ValueError("failed")
    call_count = 0

    def failing_call() -> None:
        nonlocal call_count
        call_count += 1
        raise failure

    try:
        future = ctx.durable_execute_async(failing_call)
        with pytest.raises(ValueError, match="failed"):
            _run_async(future)
        operations_after_child = list(j_runner_context.operations)

        outcomes = _run_async(ctx.gather(future))
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].error is failure
    assert call_count == 1
    assert j_runner_context.operations == operations_after_child
    assert j_runner_context.current_call_index == 1


def test_recovery_reexecutes_pending_call_after_cancellation() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)
    call_count = 0

    def cancelled_then_success() -> str:
        nonlocal call_count
        call_count += 1
        if call_count == 1:
            raise asyncio.CancelledError
        return "value"

    try:
        future = ctx.durable_execute_async(cancelled_then_success)
        with pytest.raises(asyncio.CancelledError):
            _run_async(future)

        assert j_runner_context.call_results[0].status == "PENDING"
        assert not future._is_done()
        j_runner_context.current_call_index = 0
        future = ctx.durable_execute_async(cancelled_then_success)

        outcomes = _run_async(ctx.gather(future))
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].value == "value"
    assert call_count == 2
    assert j_runner_context.current_call_index == 1


@pytest.mark.parametrize("use_reconciler", [False, True])
def test_recovery_reconciles_pending_call_after_cancellation(
    use_reconciler: bool,
) -> None:
    j_runner_context = _FakeJavaRunnerContext()
    call_count = 0
    reconciler_count = 0

    def durable_call() -> str:
        nonlocal call_count
        call_count += 1
        if not use_reconciler and call_count == 1:
            raise asyncio.CancelledError
        return "call-value"

    def reconciler() -> str:
        nonlocal reconciler_count
        reconciler_count += 1
        if reconciler_count == 1:
            raise asyncio.CancelledError
        return "reconciled-value"

    _preload_pending(j_runner_context, durable_call)
    ctx = _create_runner_context(j_runner_context)

    try:
        future = ctx.durable_execute_async(
            durable_call,
            reconciler=reconciler if use_reconciler else None,
        )
        with pytest.raises(asyncio.CancelledError):
            _run_async(future)

        assert j_runner_context.call_results[0].status == "PENDING"
        assert not future._is_done()
        j_runner_context.current_call_index = 0
        future = ctx.durable_execute_async(
            durable_call, reconciler=reconciler if use_reconciler else None
        )

        outcomes = _run_async(ctx.gather(future))
    finally:
        _close_runner_context(ctx)

    expected = "reconciled-value" if use_reconciler else "call-value"
    assert outcomes[0].value == expected
    assert call_count == (0 if use_reconciler else 2)
    assert reconciler_count == (2 if use_reconciler else 0)
    assert j_runner_context.current_call_index == 1


def test_flink_runner_context_async_reconciler_success() -> None:
    """Recover a successful async result through the reconciler."""
    j_runner_context = _FakeJavaRunnerContext()
    call_count = 0

    def tracked_call(value: str) -> str:
        nonlocal call_count
        call_count += 1
        return _call_value(value)

    _preload_pending(j_runner_context, tracked_call, "order-1")
    ctx = _create_runner_context(j_runner_context)

    try:
        async_result = ctx.durable_execute_async(
            tracked_call,
            "order-1",
            reconciler=lambda: "reconciled:order-1",
        )
        result = _run_async(async_result)
    finally:
        _close_runner_context(ctx)

    assert result == "reconciled:order-1"
    assert call_count == 0
    assert j_runner_context.operations == ["peek", "advance:1", "finalize_at:0"]


def test_flink_runner_context_async_reconciler_exception_persists_failure() -> None:
    """Persist an async reconciler failure and re-raise it."""
    j_runner_context = _FakeJavaRunnerContext()
    call_count = 0

    def tracked_call(value: str) -> str:
        nonlocal call_count
        call_count += 1
        return _call_value(value)

    _preload_pending(j_runner_context, tracked_call, "order-1")
    ctx = _create_runner_context(j_runner_context)

    def reconciler() -> str:
        error_message = "reconcile unavailable"
        raise RuntimeError(error_message)

    try:
        async_result = ctx.durable_execute_async(
            tracked_call,
            "order-1",
            reconciler=reconciler,
        )
        with pytest.raises(RuntimeError, match="reconcile unavailable"):
            _run_async(async_result)
    finally:
        _close_runner_context(ctx)

    assert call_count == 0
    assert j_runner_context.operations == ["peek", "advance:1", "finalize_at:0"]
    assert j_runner_context.call_results[0].status == "FAILED"
    persisted_exception = deserialize_durable_exception(
        j_runner_context.call_results[0].exception_payload
    )
    assert isinstance(persisted_exception, RuntimeError)
    assert str(persisted_exception) == "reconcile unavailable"
    assert j_runner_context.current_call_index == 1


def test_flink_runner_context_reconciler_kwarg_is_not_forwarded() -> None:
    """Keep the reserved reconciler kwarg out of the user function call."""
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)

    def collect_kwargs(**kwargs: Any) -> dict[str, Any]:
        return kwargs

    try:
        result = ctx.durable_execute(collect_kwargs, reconciler=lambda: "unused")
    finally:
        _close_runner_context(ctx)

    assert result == {}


def test_flink_runner_context_gather_runs_calls_in_parallel() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    parallelism = 3
    config = AgentConfiguration(
        {"async.batch.timeout": "-1 ms", "async.batch.parallelism": parallelism}
    )
    ctx = _create_runner_context(
        j_runner_context, config=config, executor_workers=parallelism
    )

    # A barrier trips only when every call is executing concurrently. If the
    # runtime instead ran them serially, the first call would block until the
    # timeout and raise BrokenBarrierError, deterministically failing the test
    # rather than relying on a fragile wall-clock threshold. On genuine
    # parallel execution the barrier releases immediately, so the success path
    # stays fast.
    barrier = threading.Barrier(parallelism, timeout=10)

    def concurrent_call(value: str) -> str:
        barrier.wait()
        return value

    try:
        outcomes = _run_async(
            ctx.gather(
                ctx.durable_execute_async(concurrent_call, "one"),
                ctx.durable_execute_async(concurrent_call, "two"),
                ctx.durable_execute_async(concurrent_call, "three"),
            )
        )
    finally:
        _close_runner_context(ctx)

    assert [outcome.value for outcome in outcomes] == ["one", "two", "three"]
    assert [result.status for result in j_runner_context.call_results] == [
        "SUCCEEDED",
        "SUCCEEDED",
        "SUCCEEDED",
    ]
    assert j_runner_context.current_call_index == 3


def test_flink_runner_context_gather_initial_batch() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)

    try:
        outcomes = _run_async(
            ctx.gather(
                ctx.durable_execute_async(_call_value, "one"),
                ctx.durable_execute_async(_call_value, "two"),
            )
        )
    finally:
        _close_runner_context(ctx)

    assert [outcome.value for outcome in outcomes] == ["call:one", "call:two"]
    assert [result.status for result in j_runner_context.call_results] == [
        "SUCCEEDED",
        "SUCCEEDED",
    ]
    assert j_runner_context.current_call_index == 2


def test_flink_runner_context_gather_finalize_failure_keeps_slot_pending(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    j_runner_context = _FakeJavaRunnerContext()
    # Establish a completed prefix before the second call fails serialization.
    ctx = _create_runner_context(
        j_runner_context, AgentConfiguration({"async.batch.parallelism": 1})
    )
    original = FlinkRunnerContext._serialize_call_payloads

    def failing_serialize(
        result: Any, exception: BaseException | None
    ) -> tuple[bytes | None, bytes | None]:
        if result == "two":
            msg = "serialize failed"
            raise RuntimeError(msg)
        return original(result, exception)

    monkeypatch.setattr(
        FlinkRunnerContext,
        "_serialize_call_payloads",
        staticmethod(failing_serialize),
    )

    try:
        with pytest.raises(RuntimeError, match="serialize failed"):
            _run_async(
                ctx.gather(
                    ctx.durable_execute_async(lambda: "one"),
                    ctx.durable_execute_async(lambda: "two"),
                )
            )
    finally:
        _close_runner_context(ctx)

    assert j_runner_context.call_results[0].status == "SUCCEEDED"
    assert j_runner_context.call_results[1].status == "PENDING"
    assert j_runner_context.current_call_index == 2
    assert "finalize_at:0" in j_runner_context.operations
    assert "finalize_at:1" not in j_runner_context.operations


def test_flink_runner_context_gather_recovers_partial_batch() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    call_count = 0

    def tracked_call(value: str) -> str:
        nonlocal call_count
        call_count += 1
        return _call_value(value)

    cached_function_id = durable_identity_for_call(tracked_call, ("one",), None)
    j_runner_context.call_results.extend(
        [
            _StoredCallResult(
                function_id=cached_function_id,
                status="SUCCEEDED",
                result_payload=cloudpickle.dumps("cached-one"),
            ),
            _stored_call(tracked_call, "two", status="PENDING"),
        ]
    )

    ctx = _create_runner_context(j_runner_context)
    try:
        outcomes = _run_async(
            ctx.gather(
                ctx.durable_execute_async(tracked_call, "one"),
                ctx.durable_execute_async(tracked_call, "two"),
            )
        )
    finally:
        _close_runner_context(ctx)

    assert [outcome.value for outcome in outcomes] == ["cached-one", "call:two"]
    assert call_count == 1
    assert j_runner_context.call_results[1].status == "SUCCEEDED"
    assert j_runner_context.current_call_index == 2


def test_flink_runner_context_gather_returns_cached_failure() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    cached_function_id = durable_identity_for_call(_call_value, ("one",), None)
    j_runner_context.call_results.append(
        _StoredCallResult(
            function_id=cached_function_id,
            status="FAILED",
            exception_payload=cloudpickle.dumps(ValueError("cached failure")),
        )
    )
    ctx = _create_runner_context(j_runner_context)

    try:
        outcomes = _run_async(ctx.gather(ctx.durable_execute_async(_call_value, "one")))
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].is_failure()
    assert isinstance(outcomes[0].error, ValueError)
    assert str(outcomes[0].error) == "cached failure"
    assert j_runner_context.current_call_index == 1


def test_flink_runner_context_gather_collects_failures() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_runner_context)

    def fail_call() -> str:
        msg = "failed"
        raise ValueError(msg)

    try:
        outcomes = _run_async(
            ctx.gather(
                ctx.durable_execute_async(_call_value, "one"),
                ctx.durable_execute_async(fail_call),
            )
        )
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].value == "call:one"
    assert outcomes[1].is_failure()
    assert isinstance(outcomes[1].error, ValueError)
    assert [result.status for result in j_runner_context.call_results] == [
        "SUCCEEDED",
        "FAILED",
    ]
    assert j_runner_context.current_call_index == 2


def test_flink_runner_context_gather_timeout_keeps_completed_results() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    config = AgentConfiguration(
        {"async.batch.timeout": "100 ms", "async.batch.parallelism": 2}
    )
    ctx = _create_runner_context(j_runner_context, config=config)

    # The slow worker blocks on an event instead of racing a sleep against the
    # deadline, and announces itself so the driver can wait for it. Once its worker
    # thread starts, _mark_started_on_run has already flipped the started flag, so
    # the timeout must record it as FAILED (started but unfinished) rather than
    # PENDING. The event guarantees it never finishes before the deadline, and the
    # finally block releases it so the pool can shut down.
    release = threading.Event()
    slow_started = threading.Event()

    def slow_call() -> str:
        slow_started.set()
        release.wait(5)
        return "slow"

    try:
        outcomes = _run_async_after_workers_started(
            ctx.gather(
                ctx.durable_execute_async(lambda: "fast"),
                ctx.durable_execute_async(slow_call),
            ),
            [slow_started],
        )
    finally:
        release.set()
        _close_runner_context(ctx)

    assert outcomes[0].value == "fast"
    assert outcomes[1].is_failure()
    assert isinstance(outcomes[1].error, TimeoutError)
    assert str(outcomes[1].error) == "Async batch execution timed out after 100 ms"
    assert j_runner_context.call_results[0].status == "SUCCEEDED"
    assert j_runner_context.call_results[1].status == "FAILED"
    assert j_runner_context.current_call_index == 2


def test_flink_runner_context_gather_timeout_leaves_unsubmitted_slots_pending() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    config = AgentConfiguration(
        {"async.batch.timeout": "100 ms", "async.batch.parallelism": 2}
    )
    ctx = _create_runner_context(j_runner_context, config=config, executor_workers=2)

    # The two blocking calls saturate the parallelism budget and hold their
    # worker threads (started flag flipped) until the deadline, so they fail; the
    # remaining two suppliers are never submitted and stay pending. Blocking on an
    # event instead of sleeping, and waiting for both workers to announce
    # themselves, makes "started" deterministic rather than racing thread startup
    # against a short wall-clock timeout.
    release = threading.Event()
    started_events = {"one": threading.Event(), "two": threading.Event()}

    def blocking_call(value: str) -> str:
        started_events[value].set()
        release.wait(5)
        return value

    try:
        outcomes = _run_async_after_workers_started(
            ctx.gather(
                ctx.durable_execute_async(blocking_call, "one"),
                ctx.durable_execute_async(blocking_call, "two"),
                ctx.durable_execute_async(_call_value, "three"),
                ctx.durable_execute_async(_call_value, "four"),
            ),
            [started_events["one"], started_events["two"]],
        )
    finally:
        release.set()
        _close_runner_context(ctx)

    assert outcomes[0].is_failure()
    assert outcomes[1].is_failure()
    assert outcomes[2].is_failure()
    assert outcomes[3].is_failure()
    assert [result.status for result in j_runner_context.call_results] == [
        "FAILED",
        "FAILED",
        "PENDING",
        "PENDING",
    ]
    assert j_runner_context.current_call_index == 4


def test_flink_runner_context_gather_timeout_leaves_queued_slots_pending() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    # Parallelism budget exceeds the worker count, so two suppliers are handed to a
    # saturated pool and wait in its queue without ever starting before the deadline.
    config = AgentConfiguration(
        {"async.batch.timeout": "100 ms", "async.batch.parallelism": 4}
    )
    ctx = _create_runner_context(j_runner_context, config=config, executor_workers=2)

    # Blocking on an event (rather than sleeping) keeps the two running workers
    # deterministically "started but unfinished" until the deadline, while the two
    # queued suppliers never begin. Waiting for both workers to announce themselves
    # removes the race between thread startup and the wall-clock deadline.
    release = threading.Event()
    started_events = {"one": threading.Event(), "two": threading.Event()}
    executions: list[str] = []

    def blocking_call(value: str) -> str:
        executions.append(value)
        started_events[value].set()
        release.wait(5)
        return value

    def queued_call(value: str) -> str:
        executions.append(value)
        return value

    try:
        outcomes = _run_async_after_workers_started(
            ctx.gather(
                ctx.durable_execute_async(blocking_call, "one"),
                ctx.durable_execute_async(blocking_call, "two"),
                ctx.durable_execute_async(queued_call, "three"),
                ctx.durable_execute_async(queued_call, "four"),
            ),
            [started_events["one"], started_events["two"]],
        )
    finally:
        release.set()
        _close_runner_context(ctx)

    assert all(isinstance(outcome.error, TimeoutError) for outcome in outcomes)
    statuses = [result.status for result in j_runner_context.call_results]
    # Only the two workers that actually began executing are persisted as failures; the
    # queued-but-never-started pair stays pending so recovery re-executes them instead of
    # replaying a false failure.
    assert statuses.count("FAILED") == 2
    assert statuses.count("PENDING") == 2
    # The queued suppliers were cancelled before running, so the tool bodies
    # must never execute and get thrown away before recovery re-runs them.
    assert sorted(executions) == ["one", "two"]
    assert j_runner_context.current_call_index == 4


def test_flink_runner_context_gather_returns_deserialize_failure_as_outcome() -> None:
    j_runner_context = _FakeJavaRunnerContext()

    def should_not_run() -> str:
        return "should-not-run"

    func = should_not_run
    function_id = durable_identity_for_call(func, (), None)
    j_runner_context.call_results.append(
        _StoredCallResult(
            function_id=function_id,
            status="SUCCEEDED",
            result_payload=b"not-valid-pickle",
        )
    )
    ctx = _create_runner_context(j_runner_context)
    try:
        outcomes = _run_async(ctx.gather(ctx.durable_execute_async(func)))
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].is_failure()
    assert j_runner_context.current_call_index == 1


def test_flink_runner_context_gather_reconciles_pending_slot() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    call_count = 0
    reconcile_count = 0

    def tracked_call() -> str:
        nonlocal call_count
        call_count += 1
        msg = "call should not run"
        raise RuntimeError(msg)

    def reconciler() -> str:
        nonlocal reconcile_count
        reconcile_count += 1
        return "recovered"

    function_id = durable_identity_for_call(tracked_call, (), None)
    j_runner_context.call_results.append(
        _StoredCallResult(
            function_id=function_id,
            status="PENDING",
        )
    )
    ctx = _create_runner_context(j_runner_context)
    try:
        outcomes = _run_async(
            ctx.gather(ctx.durable_execute_async(tracked_call, reconciler=reconciler))
        )
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].value == "recovered"
    assert call_count == 0
    assert reconcile_count == 1
    assert j_runner_context.call_results[0].status == "SUCCEEDED"
    assert j_runner_context.current_call_index == 1


def test_flink_runner_context_gather_recovers_three_slot_partial_batch() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    call_count = 0

    def tracked_call(value: str) -> str:
        nonlocal call_count
        call_count += 1
        return _call_value(value)

    first_id = durable_identity_for_call(tracked_call, ("one",), None)
    second_id = durable_identity_for_call(tracked_call, ("two",), None)
    third_id = durable_identity_for_call(tracked_call, ("three",), None)
    j_runner_context.call_results.extend(
        [
            _StoredCallResult(
                function_id=first_id,
                status="SUCCEEDED",
                result_payload=cloudpickle.dumps("cached-one"),
            ),
            _StoredCallResult(
                function_id=second_id,
                status="SUCCEEDED",
                result_payload=cloudpickle.dumps("cached-two"),
            ),
            _StoredCallResult(
                function_id=third_id,
                status="PENDING",
            ),
        ]
    )

    ctx = _create_runner_context(j_runner_context)
    try:
        outcomes = _run_async(
            ctx.gather(
                ctx.durable_execute_async(tracked_call, "one"),
                ctx.durable_execute_async(tracked_call, "two"),
                ctx.durable_execute_async(tracked_call, "three"),
            )
        )
    finally:
        _close_runner_context(ctx)

    assert [outcome.value for outcome in outcomes] == [
        "cached-one",
        "cached-two",
        "call:three",
    ]
    assert call_count == 1
    assert j_runner_context.current_call_index == 3


@pytest.mark.parametrize("batched", [False, True])
def test_ordinary_async_is_deferred_and_never_serializes_or_uses_durable_state(
    batched: bool,
) -> None:
    j_ctx = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_ctx)
    value = threading.Lock()  # A valid local result that cannot be pickled.
    calls = []

    def query(*, value: Any) -> Any:
        calls.append("query")
        return value

    try:
        future = ctx.execute_async(query, value=value)
        assert isinstance(future, AsyncFuture)
        assert not isinstance(future, DurableFuture)
        assert calls == []
        assert j_ctx.operations == []
        if batched:
            batch = ctx.gather(future)
            assert calls == []
            assert _run_async(batch)[0].value is value
            assert _run_async(batch)[0].value is value
        assert _run_async(future) is value
        assert _run_async(future) is value
        assert calls == ["query"]
        assert j_ctx.operations == []
        assert j_ctx.call_results == []
        assert j_ctx.current_call_index == 0
    finally:
        _close_runner_context(ctx)


@pytest.mark.parametrize("batched", [False, True])
def test_execute_async_accepts_falsy_callable(batched: bool) -> None:
    class Callback:
        def __len__(self) -> int:
            return 0

        def __call__(self) -> int:
            return 42

    ctx = _create_runner_context(_FakeJavaRunnerContext())
    try:
        future = ctx.execute_async(Callback())
        if batched:
            outcome = _run_async(ctx.gather(future))[0]
            assert outcome.error is None
            assert outcome.value == 42
        else:
            assert _run_async(future) == 42
    finally:
        _close_runner_context(ctx)


def test_ordinary_async_wait_yields_to_runtime_until_worker_completes() -> None:
    j_ctx = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_ctx)
    started = threading.Event()
    release = threading.Event()

    def query() -> str:
        started.set()
        assert release.wait(5)
        return "done"

    try:
        future = ctx.execute_async(query)
        iterator = future.__await__()
        assert next(iterator) is None
        assert started.wait(5)
        assert next(iterator) is None
        release.set()
        while True:
            try:
                next(iterator)
            except StopIteration as result:  # noqa: PERF203
                completed_value = result.value
                break
        assert completed_value == "done"
        assert _run_async(future) == "done"
        assert j_ctx.operations == []
    finally:
        release.set()
        _close_runner_context(ctx)


@pytest.mark.parametrize("mixed", [False, True])
def test_async_gather_runs_ordinary_and_durable_calls_concurrently(mixed: bool) -> None:
    j_ctx = _FakeJavaRunnerContext()
    ctx = _create_runner_context(
        j_ctx, AgentConfiguration({"async.batch.parallelism": 2})
    )
    barrier = threading.Barrier(2)

    def query(value: str) -> str:
        if mixed:
            # All durable reservations must precede even ordinary callbacks.
            assert len(j_ctx.call_results) == 1
            assert j_ctx.call_results[0].status == "PENDING"
        barrier.wait(timeout=5)
        return value

    try:
        first = ctx.execute_async(query, "first")
        second = (
            ctx.durable_execute_async(query, "second", durable_id="second")
            if mixed
            else ctx.execute_async(query, "second")
        )
        outcomes = _run_async(ctx.gather(first, second))
        assert [outcome.value for outcome in outcomes] == ["first", "second"]
        assert all(outcome.is_success() for outcome in outcomes)
        assert _run_async(first) == "first"
        assert _run_async(second) == "second"
        assert len(j_ctx.call_results) == int(mixed)
        assert j_ctx.current_call_index == int(mixed)
    finally:
        _close_runner_context(ctx)


def test_mixed_async_recovery_reexecutes_ordinary_calls_and_preserves_slots() -> None:
    j_ctx = _FakeJavaRunnerContext()
    counts = {"before": 0, "ordinary": 0, "durable": 0, "after": 0}

    def query(name: str) -> str:
        counts[name] += 1
        return f"{name}-{counts[name]}"

    for attempt in range(2):
        ctx = _create_runner_context(j_ctx)
        j_ctx.current_call_index = 0  # Re-enter the action with its persisted state.
        try:
            before = ctx.durable_execute(query, "before", durable_id="before")
            assert before == "before-1"
            ordinary = ctx.execute_async(query, "ordinary")
            durable = ctx.durable_execute_async(query, "durable", durable_id="durable")
            outcomes = _run_async(ctx.gather(ordinary, durable))
            assert [outcome.value for outcome in outcomes] == [
                f"ordinary-{attempt + 1}",
                "durable-1",
            ]
            assert ctx.durable_execute(query, "after", durable_id="after") == "after-1"
            assert len(j_ctx.call_results) == 3
            assert j_ctx.current_call_index == 3
        finally:
            _close_runner_context(ctx)
    assert counts == {"before": 1, "ordinary": 2, "durable": 1, "after": 1}
    assert not any(operation.startswith("clear") for operation in j_ctx.operations)


@pytest.mark.parametrize("batched", [False, True])
def test_ordinary_async_caches_failures_locally_only(batched: bool) -> None:
    j_ctx = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_ctx)
    calls = []
    failure = ValueError("query failed")

    def fail() -> None:
        calls.append("fail")
        raise failure

    try:
        future = ctx.execute_async(fail)
        if batched:
            outcomes = _run_async(ctx.gather(future, ctx.execute_async(lambda: "ok")))
            assert outcomes[0].error is failure
            assert outcomes[1].value == "ok"
        for _ in range(2):
            with pytest.raises(ValueError, match="query failed") as error:
                _run_async(future)
            assert error.value is failure
        assert calls == ["fail"]
        assert j_ctx.operations == []
    finally:
        _close_runner_context(ctx)


@pytest.mark.parametrize("batched", [False, True])
def test_ordinary_async_cancellation_is_not_cached_as_failure(batched: bool) -> None:
    j_ctx = _FakeJavaRunnerContext()
    ctx = _create_runner_context(j_ctx)
    calls = []

    def query() -> str:
        calls.append("query")
        if len(calls) == 1:
            raise asyncio.CancelledError
        return "retried"

    try:
        future = ctx.execute_async(query)
        handle = ctx.gather(future) if batched else future
        with pytest.raises(asyncio.CancelledError):
            _run_async(handle)
        assert not future._is_done()
        future = ctx.execute_async(query)
        handle = ctx.gather(future) if batched else future
        result = _run_async(handle)
        assert (result[0].value if batched else result) == "retried"
        assert calls == ["query", "query"]
        assert j_ctx.operations == []
    finally:
        _close_runner_context(ctx)


def test_async_gather_rejects_invalid_handles_before_running_callbacks() -> None:
    ctx = _create_runner_context(_FakeJavaRunnerContext())
    other = _create_runner_context(_FakeJavaRunnerContext())
    calls = []
    try:
        future = ctx.execute_async(lambda: calls.append("called"))
        with pytest.raises(ValueError, match="more than once"):
            ctx.gather(future, future)
        with pytest.raises(ValueError, match="context that created"):
            other.gather(future)
        with pytest.raises(TypeError, match="schedulable"):
            ctx.gather(ctx.gather(future))
        assert _run_async(ctx.gather()) == []
        assert calls == []
    finally:
        _close_runner_context(ctx)
        _close_runner_context(other)


def test_mixed_batch_timeout_preserves_unstarted_durable_slot_for_recovery() -> None:
    j_ctx = _FakeJavaRunnerContext()
    ctx = _create_runner_context(
        j_ctx,
        AgentConfiguration(
            {"async.batch.parallelism": 2, "async.batch.timeout": "50 ms"}
        ),
        executor_workers=1,
    )
    release = threading.Event()
    started = threading.Event()
    durable_calls = []

    def ordinary() -> str:
        started.set()
        assert release.wait(5)
        return "ordinary"

    def durable() -> str:
        durable_calls.append("durable")
        return "durable"

    try:
        # The cached durable child takes no worker; the ordinary child occupies the
        # only worker, leaving the new durable child queued until the timeout. The
        # driver waits for that worker to announce itself, so "the only worker is
        # occupied when the deadline trips" does not race thread startup.
        assert ctx.durable_execute(lambda: "cached", durable_id="cached") == "cached"
        j_ctx.current_call_index = 0
        outcomes = _run_async_after_workers_started(
            ctx.gather(
                ctx.durable_execute_async(lambda: "cached", durable_id="cached"),
                ctx.execute_async(ordinary),
                ctx.durable_execute_async(durable, durable_id="pending"),
            ),
            [started],
        )
        assert outcomes[0].value == "cached"
        assert isinstance(outcomes[1].error, TimeoutError)
        assert isinstance(outcomes[2].error, TimeoutError)
        assert [result.status for result in j_ctx.call_results] == [
            "SUCCEEDED",
            "PENDING",
        ]
        assert j_ctx.current_call_index == 2
        assert durable_calls == []
    finally:
        release.set()
        _close_runner_context(ctx)

    recovered = _create_runner_context(j_ctx)
    j_ctx.current_call_index = 0
    try:
        outcomes = _run_async(
            recovered.gather(
                recovered.durable_execute_async(lambda: "cached", durable_id="cached"),
                recovered.execute_async(lambda: "ordinary-new"),
                recovered.durable_execute_async(durable, durable_id="pending"),
            )
        )
        assert [outcome.value for outcome in outcomes] == [
            "cached",
            "ordinary-new",
            "durable",
        ]
        assert [result.status for result in j_ctx.call_results] == [
            "SUCCEEDED",
            "SUCCEEDED",
        ]
        assert durable_calls == ["durable"]
        assert j_ctx.current_call_index == 2
    finally:
        _close_runner_context(recovered)


def test_flink_runner_context_gather_respects_max_parallelism() -> None:
    j_runner_context = _FakeJavaRunnerContext()
    config = AgentConfiguration(
        {"async.batch.timeout": "-1 ms", "async.batch.parallelism": 2}
    )
    ctx = _create_runner_context(j_runner_context, config=config, executor_workers=4)
    active_count = 0
    peak_active = 0
    counter_lock = threading.Lock()
    pair_started = threading.Barrier(2, timeout=5)

    def concurrent_call(value: str) -> str:
        nonlocal active_count, peak_active
        with counter_lock:
            active_count += 1
            peak_active = max(peak_active, active_count)
        try:
            # Each pair must overlap; the timeout only guards against a stalled test.
            pair_started.wait()
            return value
        finally:
            with counter_lock:
                active_count -= 1

    try:
        outcomes = _run_async(
            ctx.gather(
                ctx.durable_execute_async(concurrent_call, "one"),
                ctx.durable_execute_async(concurrent_call, "two"),
                ctx.durable_execute_async(concurrent_call, "three"),
                ctx.durable_execute_async(concurrent_call, "four"),
            )
        )
    finally:
        _close_runner_context(ctx)

    assert [outcome.value for outcome in outcomes] == ["one", "two", "three", "four"]
    assert peak_active == 2
    assert [result.status for result in j_runner_context.call_results] == [
        "SUCCEEDED",
        "SUCCEEDED",
        "SUCCEEDED",
        "SUCCEEDED",
    ]
    assert j_runner_context.current_call_index == 4


class _FailingPersistJavaRunnerContext(_FakeJavaRunnerContext):
    """Fails every call-result write the way ``DurableExecutionManager`` does."""

    def recordCallCompletion(
        self,
        function_id: str,
        result_payload: bytes | None,
        exception_payload: bytes | None,
    ) -> None:
        self.operations.append("record")
        msg = "java.lang.RuntimeException: Failed to persist ActionState"
        raise RuntimeError(msg)

    def finalizeCallAt(
        self, index, function_id, result_payload, exception_payload
    ) -> None:
        self.operations.append("record")
        message = "java.lang.RuntimeException: Failed to persist ActionState"
        raise RuntimeError(message)


def _durable_call(ctx: FlinkRunnerContext, asynchronous: bool, func: Any) -> Any:
    if asynchronous:
        return _run_async(ctx.durable_execute_async(func))
    return ctx.durable_execute(func)


@pytest.mark.parametrize("asynchronous", [False, True])
def test_failed_journal_truncation_stops_execution(asynchronous: bool) -> None:
    """A replacement call can start only after the stale records are discarded."""
    store = _FakeJavaRunnerContext()
    store.call_results.append(_StoredCallResult("stale", "PENDING"))
    store.clearCallResultsFromCurrentIndexAndPersist = MagicMock(
        side_effect=RuntimeError("journal unavailable")
    )
    ctx = _create_runner_context(store)
    call = MagicMock()
    try:
        with pytest.raises(RuntimeError, match="journal unavailable"):
            _durable_call(ctx, asynchronous, call)
    finally:
        _close_runner_context(ctx)
    call.assert_not_called()
    assert store.current_call_index == 0


@pytest.mark.parametrize("asynchronous", [False, True])
def test_call_result_persistence_failure_reaches_the_caller(
    asynchronous: bool,
) -> None:
    calls = []

    def call() -> str:
        calls.append(1)
        return "receipt-1"

    store = _FailingPersistJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        with pytest.raises(RuntimeError, match="Failed to persist ActionState"):
            _durable_call(ctx, asynchronous, call)
    finally:
        _close_runner_context(ctx)

    assert len(calls) == 1
    assert store.operations.count("record") == 1
    assert [call.status for call in store.call_results] == (
        ["PENDING"] if asynchronous else []
    )


@pytest.mark.parametrize("mode", ["sync", "reconciler", "async"])
def test_unserializable_result_fails_the_call(mode: str) -> None:
    def call() -> Any:
        return {"session": threading.Lock()}

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)

    def execute() -> None:
        if mode == "reconciler":
            ctx.durable_execute(call, reconciler=call)
        else:
            _durable_call(ctx, mode == "async", call)

    try:
        with pytest.raises(
            UncapturableException, match="result of type dict cannot be pickled"
        ) as caught:
            execute()
    finally:
        _close_runner_context(ctx)

    assert isinstance(caught.value.__cause__, TypeError)
    assert "record" not in store.operations
    assert [call.status for call in store.call_results] == (
        [] if mode == "sync" else ["PENDING"]
    )


def test_result_pickling_preserves_cancellation() -> None:
    class InterruptedResult:
        def __reduce__(self) -> Any:
            raise InterruptedError

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        with pytest.raises(InterruptedError):
            ctx.durable_execute(InterruptedResult)
    finally:
        _close_runner_context(ctx)

    assert not store.call_results


def echo_tool_input(func: str = "", reconciler: str = "", durable_id: str = "") -> str:
    return func or reconciler or durable_id


@pytest.mark.parametrize(
    ("asynchronous", "parallelism"), [(False, 1), (True, 1), (True, 3)]
)
def test_tool_arguments_do_not_bind_durable_options_on_execution_or_replay(
    asynchronous: bool, parallelism: int
) -> None:
    from flink_agentic_streams.api.chat_message import ToolCallBlock
    from flink_agentic_streams.api.events.tool_event import ToolRequestEvent
    from flink_agentic_streams.plan.actions.tool_call_action import process_tool_request
    from flink_agentic_streams.plan.function import PythonFunction
    from flink_agentic_streams.plan.tests.actions.test_tool_call_action import (
        trace_context,
    )
    from flink_agentic_streams.plan.tools.function_tool import FunctionTool

    arguments = {"durable_id": "external-id", "reconciler": "alice", "func": "sum"}
    request = ToolRequestEvent(
        [
            ToolCallBlock(call_id=key, name="echo_tool_input", input={key: value})
            for key, value in arguments.items()
        ]
    )
    tool = MagicMock(
        spec=Tool,
        wraps=FunctionTool(func=PythonFunction.from_callable(echo_tool_input)),
    )
    config = AgentConfiguration({})
    config.set(AgentExecutionOptions.TOOL_CALL_ASYNC, asynchronous)
    config.set(AgentExecutionOptions.ASYNC_BATCH_PARALLELISM, parallelism)
    store = _FakeJavaRunnerContext()
    for _ in range(2):
        store.current_call_index = 0
        runner = _create_runner_context(store, config)
        try:
            ctx, events = trace_context(tool)
            ctx.config = config
            ctx.durable_execute = runner.durable_execute
            ctx.durable_execute_async = runner.durable_execute_async
            ctx.gather = runner.gather
            _run_async(process_tool_request(request, ctx))
        finally:
            _close_runner_context(runner)
        responses = events[0].responses
        assert all(r.is_success() for r in responses), responses
        assert {r.call_id: r.get_text() for r in responses} == arguments
        assert [entry.function_id for entry in store.call_results] == [
            f"tool-call:{key}" for key in arguments
        ]
    assert tool.call.call_count == len(arguments)


def test_unserializable_tool_result_stops_later_calls_until_recovery() -> None:
    from flink_agentic_streams.api.tools.tool import ToolType
    from flink_agentic_streams.plan.actions.tool_call_action import process_tool_request
    from flink_agentic_streams.plan.tests.actions.test_tool_call_action import (
        parallel_trace_request,
        trace_context,
    )

    store = _FakeJavaRunnerContext()
    request = parallel_trace_request()
    calls = []

    def search(query: str) -> Any:
        calls.append(query)
        if query == "call-2" and calls.count(query) == 1:
            return threading.Lock()
        return "ok"

    tool = MagicMock()
    tool.tool_type.return_value = ToolType.FUNCTION
    tool.call.side_effect = search

    def attempt() -> None:
        store.current_call_index = 0
        runner = _create_runner_context(store)
        try:
            ctx, _ = trace_context(tool)
            ctx.durable_execute = runner.durable_execute
            asyncio.run(process_tool_request(request, ctx))
        finally:
            _close_runner_context(runner)

    with pytest.raises(UncapturableException):
        attempt()
    assert calls == ["call-1", "call-2"]

    attempt()
    assert calls == ["call-1", "call-2", "call-2", "call-3"]


@pytest.mark.parametrize("asynchronous", [False, True])
def test_persistence_failure_replaces_the_call_exception(asynchronous: bool) -> None:
    calls = []

    def call() -> str:
        calls.append(1)
        msg = "call failed"
        raise ValueError(msg)

    store = _FailingPersistJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        with pytest.raises(RuntimeError, match="Failed to persist ActionState") as info:
            _durable_call(ctx, asynchronous, call)
    finally:
        _close_runner_context(ctx)

    assert info.value.__cause__ is None
    assert len(calls) == 1
    assert store.operations.count("record") == 1
    assert [call.status for call in store.call_results] == (
        ["PENDING"] if asynchronous else []
    )
