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
################################################################################
"""Await failures must not leave handles pending at action finalization."""

import asyncio
from concurrent.futures import CancelledError
from threading import Event
from typing import Any
from unittest.mock import call, patch

import pytest
from pydantic import PrivateAttr

from flink_agentic_streams.api.subagent import (
    BaseAsyncSubagentSetup,
    BaseDeferredSubagentSetup,
    RunStatus,
    SubagentCall,
    SubagentResult,
)
from flink_agentic_streams.plan.actions.tool_call_action import process_tool_request
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.exceptions import UncapturableException
from flink_agentic_streams.plan.subagent_constants import TOOL_NAME_PREFIX
from flink_agentic_streams.plan.tests.actions.test_tool_call_action_subagent import (
    _Context,
    _request,
)
from flink_agentic_streams.runtime.internal_subagent import InternalSubagentSetup
from flink_agentic_streams.runtime.subagent_executor import SubagentExecutor
from flink_agentic_streams.runtime.tests.future_test_utils import (
    close_runtime_contexts,  # noqa: F401
)
from flink_agentic_streams.runtime.tests.test_subagent_executor import _FakeTask, _run


class _AwaitContext(_Context):
    pass


class _DeferredSetup(BaseDeferredSubagentSetup):
    input_schema: str | None = '{"type":"object"}'
    _failure: BaseException | None = PrivateAttr(default=None)
    _stage: str = PrivateAttr(default="call")

    def prepare(self, ctx, prompt, session_id, call_id) -> SubagentCall:
        if self._stage == "prepare":
            raise self._failure

        def call() -> SubagentResult:
            if self._failure is not None:
                raise self._failure
            return SubagentResult.error("remote declined")

        return SubagentCall(call)


class _AsyncSetup(BaseAsyncSubagentSetup):
    input_schema: str | None = '{"type":"object"}'
    _failure: BaseException | None = PrivateAttr(default=None)
    _stage: str = PrivateAttr(default="status")

    def call_submit_request(self, session_id, call_id, prompt) -> None:
        pass

    def call_query_status(self, session_id, call_id) -> RunStatus:
        if self._failure is not None and self._stage == "status":
            raise self._failure
        return RunStatus.completed()

    def call_fetch_result(self, session_id, call_id) -> SubagentResult:
        if self._failure is not None:
            raise self._failure
        return SubagentResult.error("remote declined")


def _setup(mode, stage, failure) -> _DeferredSetup | _AsyncSetup:
    setup = _DeferredSetup() if mode == "deferred" else _AsyncSetup()
    setup._stage = stage
    setup._failure = failure
    return setup


@pytest.mark.parametrize("parallel", [False, True])
@pytest.mark.parametrize(
    ("mode", "stage", "raises"),
    [
        ("deferred", "prepare", True),
        ("deferred", "call", True),
        ("async", "status", True),
        ("async", "fetch", True),
        ("deferred", "call", False),
        ("async", "fetch", False),
    ],
)
def test_model_handled_failure_allows_action_finalization(
    mode, stage, parallel, raises
):
    failure = RuntimeError("remote unavailable") if raises else None
    setup = _setup(mode, stage, failure)
    task = _FakeTask(action_name="tool_call_action")
    ctx = _AwaitContext().with_agent("reviewer", setup)
    executor = ctx._FlinkRunnerContext__resource_cache.get_subagent_executor(setup)
    executor.on_action_prepared(task)
    if parallel:
        ctx.with_parallel_tool_calls()
    request = _request(
        "model",
        [
            {
                "id": f"call-{i}",
                "function": {
                    "name": TOOL_NAME_PREFIX + "reviewer",
                    "arguments": {"code": "hello"},
                },
            }
            for i in range(2)
        ],
    )

    asyncio.run(process_tool_request(request, ctx))

    response = ctx.sent_events[0]
    for i in range(2):
        assert response.responses[i].is_error()
        assert (
            "remote unavailable" if raises else "remote declined"
        ) in response.responses[i].error_message
    # This is the lifecycle check that used to fail after dispatch returned.
    executor.on_action_finishing(task)


@pytest.mark.parametrize(
    ("mode", "stage"),
    [
        ("deferred", "prepare"),
        ("deferred", "call"),
        ("async", "status"),
        ("async", "fetch"),
    ],
)
@pytest.mark.parametrize(
    "failure_type",
    [RuntimeError, CancelledError, asyncio.CancelledError, InterruptedError],
)
def test_direct_await_preserves_exception_and_releases_handle(
    mode, stage, failure_type
):
    failure = failure_type("await failed")
    setup = _setup(mode, stage, failure)
    task = _FakeTask()
    ctx = _AwaitContext().with_agent("reviewer", setup)
    executor = ctx._FlinkRunnerContext__resource_cache.get_subagent_executor(setup)
    executor.on_action_prepared(task)
    future = _run(setup.submit(ctx, "hello"))
    with pytest.raises(failure_type) as caught:
        _run(future)
    assert caught.value is failure
    executor.on_action_finishing(task)


class _InternalFaultContext(_AwaitContext):
    def __init__(self, stage) -> None:
        super().__init__()
        self.fault = RuntimeError("framework operation failed")
        from flink_agentic_streams.runtime.tests.future_test_utils import SubgraphBridge

        bridge = SubgraphBridge()
        self._j_runner_context = bridge

        def fail(*args: Any) -> None:
            raise self.fault

        if stage == "bootstrap":
            bridge.prepareInternalSubagentCall = fail
        else:
            bridge.isSubgraphCallReady = lambda identity: True
            bridge.finishSubgraphCall = fail


@pytest.mark.parametrize("parallel", [False, True])
@pytest.mark.parametrize("stage", ["bootstrap", "completion"])
def test_internal_framework_fault_reaches_caller_without_tool_response(parallel, stage):
    setup = InternalSubagentSetup(
        plan=AgentPlan(actions={}), scope="reviewer", input_schema='{"type":"object"}'
    )
    task = _FakeTask(action_name="tool_call_action")
    ctx = _InternalFaultContext(stage).with_agent("reviewer", setup)
    executor = ctx._FlinkRunnerContext__resource_cache.get_subagent_executor(setup)
    executor.on_action_prepared(task)
    if parallel:
        ctx.with_parallel_tool_calls()
    request = _request(
        "model",
        [
            {
                "id": f"call-{i}",
                "function": {
                    "name": TOOL_NAME_PREFIX + "reviewer",
                    "arguments": {"input": "hello"},
                },
            }
            for i in range(2)
        ],
    )
    with pytest.raises(UncapturableException) as caught:
        asyncio.run(process_tool_request(request, ctx))
    assert caught.value.__cause__ is ctx.fault
    assert ctx.sent_events == []


def test_group_await_preserves_preparation_failure_during_cleanup():
    fault = UncapturableException("provider unavailable")
    ctx = _AwaitContext()
    task = _FakeTask()
    remote = _AsyncSetup()
    deferred = _setup("deferred", "prepare", fault)
    ctx.register_subagent(remote, "remote")
    ctx.register_subagent(deferred, "deferred")
    ctx.notify_action_prepared(task)
    a = _run(remote.submit(ctx, "", "s", "a"))
    b = _run(deferred.submit(ctx, "", "s", "b"))
    c = _run(remote.submit(ctx, "", "s", "c"))

    with patch.object(
        _AsyncSetup, "call_cancel_request", side_effect=[fault, None]
    ) as cancel:
        with pytest.raises(UncapturableException) as caught:
            _run(a.combine(b, c))
        assert caught.value is fault
        assert cancel.call_args_list == [call("s", "a"), call("s", "c")]
    ctx.notify_action_finishing(task)


def test_group_cancel_attempts_every_member_after_failure(caplog):
    ctx = _AwaitContext()
    task = _FakeTask()
    remote = _AsyncSetup()
    ctx.register_subagent(remote, "remote")
    ctx.notify_action_prepared(task)
    a, b, c = (_run(remote.submit(ctx, "", "s", name)) for name in ("a", "b", "c"))
    first = RuntimeError("cancel a")
    second = RuntimeError("cancel b")

    with patch.object(
        _AsyncSetup, "call_cancel_request", side_effect=[first, second, None]
    ) as cancel:
        with pytest.raises(RuntimeError) as caught:
            a.combine(b, c).cancel()
        assert caught.value is first
        assert cancel.call_args_list == [call("s", "a"), call("s", "b"), call("s", "c")]
    assert any(
        record.exc_info and record.exc_info[1] is second for record in caplog.records
    )
    ctx.notify_action_finishing(task)


class _FailingSubmitSetup(_AsyncSetup):
    _prepares: int = PrivateAttr(default=0)
    _reconciles: int = PrivateAttr(default=0)

    def call_submit_request(self, session_id, call_id, prompt) -> None:
        self._prepares += 1
        raise self._failure

    def reconcile_submit_request(self, session_id, call_id, prompt) -> None:
        self._reconciles += 1
        raise self._failure


class _PreparingDeferredSetup(_DeferredSetup):
    _prepares: int = PrivateAttr(default=0)

    def prepare(self, ctx, prompt, session_id, call_id) -> Any:
        self._prepares += 1
        raise self._failure


@pytest.mark.parametrize("mode", ["deferred", "async"])
@pytest.mark.parametrize("framework_fault", [False, True])
def test_service_failure_is_recorded_and_terminal_replay_skips_service_call(
    mode, framework_fault
):
    from flink_agentic_streams.runtime.tests.future_test_utils import RuntimeContext
    from flink_agentic_streams.runtime.tests.test_flink_runner_context_reconcilable import (
        _FakeJavaRunnerContext,
    )

    setup = _PreparingDeferredSetup() if mode == "deferred" else _FailingSubmitSetup()
    setup._failure = (
        UncapturableException("framework unavailable")
        if framework_fault
        else ValueError("request preparation failed")
    )
    store = _FakeJavaRunnerContext()
    for _ in range(2):
        store.current_call_index = 0
        ctx = RuntimeContext(store)
        ctx.register_subagent(setup)

        async def invoke(context=ctx) -> None:
            future = await setup.submit(context, "hello", "session", "call")
            await future

        with pytest.raises(type(setup._failure), match=str(setup._failure)):
            _run(invoke())
        assert [call.function_id for call in store.call_results] == ["session#call"]
        assert store.call_results[0].status == (
            "PENDING" if framework_fault else "FAILED"
        )
    assert setup._prepares == (2 if framework_fault and mode == "deferred" else 1)
    if mode == "async":
        assert setup._reconciles == (1 if framework_fault else 0)


@pytest.mark.parametrize("gather", [False, True])
def test_cancelling_queued_subagent_ends_in_progress_await(gather):
    from flink_agentic_streams.runtime.tests.test_flink_runner_context_reconcilable import (
        _close_runner_context,
        _create_runner_context,
        _FakeJavaRunnerContext,
    )

    calls = []

    class QueuedSetup(_DeferredSetup):
        def prepare(self, ctx, prompt, session_id, call_id) -> SubagentCall:
            def call() -> SubagentResult:
                calls.append(prompt)
                return SubagentResult.ok("done")

            return SubagentCall(call)

    setup = QueuedSetup()
    task = _FakeTask()
    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store, executor_workers=1)
    executor = SubagentExecutor.create(setup, "reviewer")
    executor.on_action_prepared(task)
    release_worker = Event()
    blocker = ctx.executor.submit(release_worker.wait)
    future = _run(executor.submit(ctx, "hello"))
    waiter = (ctx.gather(future) if gather else future).__await__()
    try:
        # The only worker is occupied, so this await submits the call but yields
        # before it can execute. Resume this same await after cancellation.
        next(waiter)
        future.cancel()
        with pytest.raises(CancelledError):
            next(waiter)
        executor.on_action_finishing(task)
        assert [slot.status for slot in store.call_results] == ["PENDING"]
    finally:
        waiter.close()
        release_worker.set()
        blocker.result(timeout=5)
        _close_runner_context(ctx)
    assert calls == []


def test_cancel_deferred_subagent_waiting_for_a_gather_slot() -> None:
    from flink_agentic_streams.plan.configuration import AgentConfiguration
    from flink_agentic_streams.runtime.tests.future_test_utils import RuntimeContext
    from flink_agentic_streams.runtime.tests.test_flink_runner_context_reconcilable import (
        _drain,
    )

    calls = []
    release = Event()

    class Setup(_DeferredSetup):
        def prepare(self, ctx, prompt, session_id, call_id) -> SubagentCall:
            def call() -> SubagentResult:
                calls.append(prompt)
                if prompt == "first":
                    assert release.wait(timeout=5)
                return SubagentResult.ok(prompt)

            return SubagentCall(call)

    ctx = RuntimeContext(config=AgentConfiguration({"async.batch.parallelism": 1}))
    executor = SubagentExecutor.create(Setup(), "reviewer")
    task = _FakeTask()
    executor.on_action_prepared(task)
    first = _run(executor.submit(ctx, "first", "s", "1"))
    second = _run(executor.submit(ctx, "cancelled", "s", "2"))
    waiter = ctx.gather(first, second).__await__()
    try:
        # Gather prepares both calls but only submits the first one.
        next(waiter)
        second.cancel()
    finally:
        release.set()
    with pytest.raises(CancelledError):
        _drain(waiter)
    executor.on_action_finishing(task)
    assert calls == ["first"]
    assert [slot.status for slot in ctx._j_runner_context.call_results] == [
        "SUCCEEDED",
        "PENDING",
    ]
