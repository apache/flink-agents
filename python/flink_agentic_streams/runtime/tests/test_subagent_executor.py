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
"""Tests for framework-owned sub-agent execution state.

The Python parity of Java's ``SubagentExecutorTest``: lifecycle-driven
id assignment, replay determinism, continuity across the steps of a
suspended task, dropped-handle enforcement, and resource-name isolation.
"""

from typing import Any

import pytest

from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.subagent import (
    BaseDeferredSubagentSetup,
    SubagentCall,
    SubagentFuture,
    SubagentResult,
    SubagentSetup,
)
from flink_agentic_streams.runtime.resource_cache import ResourceCache
from flink_agentic_streams.runtime.subagent_executor import SubagentExecutor
from flink_agentic_streams.runtime.subagent_handles import CompletedSubagentFuture


class _FakeAction:
    """Duck-typed ``Action`` exposing the name getter the base reads."""

    def __init__(self, name: str) -> None:
        self._name = name

    def getName(self) -> str:
        return self._name


class _FakeEvent:
    """Duck-typed ``Event`` exposing the getters the base reads."""

    def __init__(
        self,
        event_type: str = "TestEvent",
        attributes: dict[str, Any] | None = None,
        event_id: str = "event-1",
    ) -> None:
        self._type = event_type
        self._attributes = attributes or {}
        self._id = event_id

    def getType(self) -> str:
        return self._type

    def getAttributes(self) -> dict[str, Any]:
        return self._attributes

    def getId(self) -> str:
        return self._id


class _FakeTask:
    """Duck-typed ``ActionTask`` carrying the caller-side facts."""

    def __init__(
        self,
        key: str = "k",
        sequence_number: int = 1,
        action_name: str = "act",
        event: _FakeEvent | None = None,
    ) -> None:
        self._key = key
        self._sequence_number = sequence_number
        self._action = _FakeAction(action_name)
        self._event = event or _FakeEvent()

    def getKey(self) -> str:
        return self._key

    def getSequenceNumber(self) -> int:
        return self._sequence_number

    def getAction(self) -> _FakeAction:
        return self._action

    def getEvent(self) -> _FakeEvent:
        return self._event


class _RecordingExecutor(SubagentExecutor):
    """Base subclass completing handles without any transport."""

    def __init__(self, name: str = "") -> None:
        super().__init__(SubagentSetup(), name)

    async def execute(
        self,
        ctx: Any,
        prompt: Any,
        session_id: str,
        call_id: str,
    ) -> SubagentFuture:
        """Complete the invocation immediately under the assigned identity."""
        return CompletedSubagentFuture(session_id, call_id, SubagentResult.ok([prompt]))


def _run(awaitable: Any) -> Any:
    """Drive an awaitable the way the runtime drives an action coroutine."""
    iterator = awaitable.__await__()
    try:
        while True:
            next(iterator)
    except StopIteration as stop:
        return stop.value


def test_short_forms_assign_through_the_prepared_task() -> None:
    """The short forms allocate deterministically from the executing task."""
    setup = _RecordingExecutor()
    setup.on_action_prepared(_FakeTask())

    first = _run(setup.submit(None, "p"))
    second = _run(setup.submit(None, "p"))
    under_session = _run(setup.submit(None, "p", "given-session"))
    third_call = _run(setup.submit(None, "p", first.session_id))

    assert first.session_id.endswith("-0")
    assert first.call_id == f"{first.session_id}-1"
    assert second.session_id.endswith("-1")
    assert second.call_id == f"{second.session_id}-1"
    assert third_call.call_id == f"{first.session_id}-2"
    assert under_session.session_id == "given-session"
    assert under_session.call_id == "given-session-1"


def test_replay_assigns_the_same_ids() -> None:
    """A failover replay of the same task facts hands out the same ids."""
    first = _RecordingExecutor()
    first.on_action_prepared(_FakeTask(key="k", sequence_number=7, action_name="act"))
    original = _run(first.submit(None, "p"))

    replay = _RecordingExecutor()
    replay.on_action_prepared(_FakeTask(key="k", sequence_number=7, action_name="act"))
    replayed = _run(replay.submit(None, "p"))

    assert replayed.session_id == original.session_id
    assert replayed.call_id == original.call_id


def test_allocation_continues_across_task_steps() -> None:
    """Same-task handoffs preserve allocator ordinals and pending handles."""
    setup = _RecordingExecutor()
    task = _FakeTask()
    setup.on_action_prepared(task)
    first = _run(setup.submit(None, "p"))
    allocator = setup._current_allocator()
    registry = setup.pending_call_registry()
    registry.track_pending_subagent_call(first.identity)

    setup.on_action_transferred(task, task)
    assert setup.pending_call_registry() is None
    with pytest.raises(RuntimeError, match="No prepared action task"):
        _run(setup.submit(None, "outside execution"))

    setup.on_action_prepared(task)
    assert setup._current_allocator() is allocator
    assert setup.pending_call_registry() is registry
    second = _run(setup.submit(None, "p"))
    next_call = _run(setup.submit(None, "p", first.session_id))

    assert first.session_id.endswith("-0")
    assert second.session_id.endswith("-1")
    assert next_call.call_id == f"{first.session_id}-2"
    with pytest.raises(RuntimeError, match=first.identity):
        registry.check_empty()
    registry.untrack_pending_subagent_call(first.identity)
    setup.on_action_finishing(task)
    assert setup.pending_call_registry() is None


def test_transfer_moves_bookkeeping_onto_a_different_continuation() -> None:
    """The generated task may carry a different identity than the yielding
    task, so the allocator and the pending-call registry are re-keyed onto
    it instead of assumed equal.
    """
    setup = _RecordingExecutor()
    from_task = _FakeTask(event=_FakeEvent(event_id="event-from"))
    to_task = _FakeTask(action_name="act-next", event=_FakeEvent(event_id="event-to"))

    setup.on_action_prepared(from_task)
    first = _run(setup.submit(None, "p"))
    allocator = setup._current_allocator()
    registry = setup.pending_call_registry()
    registry.track_pending_subagent_call("sid#call-1")
    setup.on_action_transferred(from_task, to_task)
    assert setup.pending_call_registry() is None
    with pytest.raises(RuntimeError, match="No prepared action task"):
        _run(setup.submit(None, "outside execution"))

    setup.on_action_prepared(to_task)
    assert setup._current_allocator() is allocator
    assert setup.pending_call_registry() is registry
    second = _run(setup.submit(None, "p"))

    # The allocator moved with the execution: the session ordinal continues
    # instead of restarting under the continuation's own facts.
    assert first.session_id.endswith("-0")
    assert second.session_id.endswith("-1")

    # The pending-call registry moved as well, and adopted the continuation's
    # action: finishing the continuation still reports the handle tracked
    # under the yielding task.
    with pytest.raises(RuntimeError, match=r"act-next.*sid#call-1"):
        setup.on_action_finishing(to_task)
    assert setup.pending_call_registry() is None
    assert not setup._per_task_allocators
    assert not setup._per_task_registries


@pytest.mark.parametrize("terminal", ["on_action_finishing", "on_action_reused"])
def test_finished_task_drops_its_bookkeeping(terminal: str) -> None:
    """After either normal terminal, no current binding or bookkeeping remains."""
    setup = _RecordingExecutor()
    setup.on_action_prepared(_FakeTask())
    _run(setup.submit(None, "p"))
    setup.pending_call_registry()

    getattr(setup, terminal)(_FakeTask())

    assert setup.pending_call_registry() is None
    assert not setup._per_task_allocators
    assert not setup._per_task_registries
    with pytest.raises(RuntimeError, match="No prepared action task"):
        _run(setup.submit(None, "p"))


def test_finishing_rejects_pending_calls() -> None:
    """An action must await or cancel every handle it creates."""
    setup = _RecordingExecutor()
    task = _FakeTask()
    setup.on_action_prepared(task)
    _run(setup.submit(None, "p"))
    setup.pending_call_registry().track_pending_subagent_call("sid#pending")

    with pytest.raises(RuntimeError, match="sid#pending"):
        setup.on_action_finishing(task)

    assert setup.pending_call_registry() is None
    assert not setup._per_task_allocators
    assert not setup._per_task_registries


def test_new_action_restarts_call_ordinal_for_a_reused_session_id() -> None:
    """Ids assigned without an explicit id are only valid within one action
    execution: a new task starts the per-session call ordinal at 1 again, so
    reusing a session id across actions reproduces the same call ids.
    """
    setup = _RecordingExecutor()
    setup.on_action_prepared(_FakeTask(sequence_number=1))
    first = _run(setup.submit(None, "p", "shared-session"))
    second = _run(setup.submit(None, "p", "shared-session"))
    assert first.call_id == "shared-session-1"
    assert second.call_id == "shared-session-2"

    # The next action prepares a different task; its fresh allocator hands
    # out the identical ids under the reused session id.
    setup.on_action_finishing(_FakeTask(sequence_number=1))
    setup.on_action_prepared(_FakeTask(sequence_number=2))
    reused = _run(setup.submit(None, "p", "shared-session"))
    assert reused.call_id == "shared-session-1"


def test_subagent_name_isolates_namespaces() -> None:
    """Setups sharing one caller's counting range assign disjoint ids."""
    left = _RecordingExecutor("scope.left")
    left.on_action_prepared(_FakeTask())

    right = _RecordingExecutor("scope.right")
    right.on_action_prepared(_FakeTask())

    left_handle = _run(left.submit(None, "p"))
    right_handle = _run(right.submit(None, "p"))

    assert left_handle.session_id != right_handle.session_id


def test_interleaved_executions_of_one_action_keep_apart() -> None:
    """Tasks of one action triggered by different events within one record
    interleave: the earlier one may still be suspended when the later one
    finishes, and their bookkeeping must not mix.
    """
    setup = _RecordingExecutor()
    first_task = _FakeTask(event=_FakeEvent(event_id="e1"))
    second_task = _FakeTask(event=_FakeEvent(event_id="e2"))

    setup.on_action_prepared(first_task)
    first = _run(setup.submit(None, "p"))
    left = setup.pending_call_registry()
    left.track_pending_subagent_call(first.identity)
    setup.on_action_transferred(first_task, first_task)
    assert setup.pending_call_registry() is None

    setup.on_action_prepared(second_task)
    _run(setup.submit(None, "p"))
    setup.on_action_finishing(second_task)
    assert setup.pending_call_registry() is None

    # The finished execution dropped only its own bookkeeping.
    setup.on_action_prepared(first_task)
    resumed = _run(setup.submit(None, "p"))
    assert resumed.session_id.endswith("-1")
    assert setup.pending_call_registry() is left
    with pytest.raises(RuntimeError, match=first.identity):
        left.check_empty()

    left.untrack_pending_subagent_call(first.identity)
    setup.on_action_finishing(first_task)
    assert setup.pending_call_registry() is None


def test_failure_unbinds_only_matching_task_without_finalizing_calls() -> None:
    """Failure preserves both tasks' bookkeeping without checking pending calls."""
    setup = _RecordingExecutor()
    failed = _FakeTask(action_name="failed")
    other = _FakeTask(action_name="other")
    setup.on_action_prepared(failed)
    first = _run(setup.submit(None, "p"))
    allocator = setup._current_allocator()
    registry = setup.pending_call_registry()
    registry.track_pending_subagent_call(first.identity)
    setup.on_action_transferred(failed, failed)

    setup.on_action_prepared(other)
    other_handle = _run(setup.submit(None, "p"))
    other_allocator = setup._current_allocator()
    other_registry = setup.pending_call_registry()
    other_registry.track_pending_subagent_call(other_handle.identity)
    setup.on_action_failed(failed, RuntimeError("failed"))
    assert setup._current_allocator() is other_allocator
    assert setup.pending_call_registry() is other_registry
    assert setup._current_namespace.action_name == "other"

    # A fresh proxy for the same task must match by task facts, not Python identity.
    setup.on_action_failed(_FakeTask(action_name="other"), RuntimeError("other"))
    assert setup.pending_call_registry() is None
    with pytest.raises(RuntimeError, match="No prepared action task"):
        _run(setup.submit(None, "outside execution"))

    setup.on_action_prepared(failed)
    assert setup._current_allocator() is allocator
    assert setup.pending_call_registry() is registry
    with pytest.raises(RuntimeError, match=first.identity):
        registry.check_empty()
    setup.on_action_transferred(failed, failed)
    setup.on_action_prepared(other)
    assert setup._current_allocator() is other_allocator
    assert setup.pending_call_registry() is other_registry
    with pytest.raises(RuntimeError, match=other_handle.identity):
        other_registry.check_empty()


def test_transfer_without_bookkeeping_does_not_materialize_it() -> None:
    """Handoffs do not create allocators or registries before they are needed."""
    setup = _RecordingExecutor()
    task = _FakeTask()
    continuation = _FakeTask(action_name="continuation")
    setup.on_action_prepared(task)
    setup.on_action_transferred(task, task)
    setup.on_action_prepared(task)
    setup.on_action_transferred(task, continuation)
    setup.on_action_prepared(continuation)

    assert not setup._per_task_allocators
    assert not setup._per_task_registries
    assert setup._current_namespace.action_name == "continuation"


def test_explicit_identity_passes_through_untouched() -> None:
    """A fully supplied identity skips the allocator entirely."""
    setup = _RecordingExecutor()

    handle = _run(setup.submit(None, "p", "sid-x", "call-y"))

    assert handle.session_id == "sid-x"
    assert handle.call_id == "call-y"


def test_call_id_requires_session_id() -> None:
    with pytest.raises(ValueError, match="call id requires a session id"):
        _run(_RecordingExecutor().submit(None, "p", call_id="call"))


class _FakeProvider:
    """Resource provider returning a fixed resource instance."""

    def __init__(self, resource: Any) -> None:
        self._resource = resource

    def provide(
        self, resource_context: Any, config: Any, java_resource_adapter: Any = None
    ) -> Any:
        """Return the pre-built resource."""
        return self._resource


class _EchoDeferredSetup(BaseDeferredSubagentSetup):
    """Minimal external implementation for resource and lifecycle tests."""

    def prepare(self, ctx, prompt, session_id, call_id) -> SubagentCall:
        return SubagentCall(lambda: SubagentResult.ok([prompt]))


def test_resource_cache_binds_executor_to_registered_setup() -> None:
    setup = _EchoDeferredSetup()
    cache = ResourceCache({ResourceType.AGENT: {"reviewer": _FakeProvider(setup)}})
    resolved = cache.get_resource("reviewer", ResourceType.AGENT)
    assert resolved is setup
    executor = cache.get_subagent_executor(setup)
    assert executor.setup is setup
    assert executor.subagent_name == "reviewer"


def test_executor_lookup_respects_resource_identity_and_scope() -> None:
    root_setup = _EchoDeferredSetup()
    child_setup = _EchoDeferredSetup()
    root = ResourceCache({ResourceType.AGENT: {"reviewer": _FakeProvider(root_setup)}})
    child = ResourceCache(
        {ResourceType.AGENT: {"reviewer": _FakeProvider(child_setup)}}, parent=root
    )
    sibling = ResourceCache({}, parent=root)
    root.get_resource("reviewer", ResourceType.AGENT)
    child.get_resource("reviewer", ResourceType.AGENT)

    assert child.get_subagent_executor(root_setup) is root.get_subagent_executor(
        root_setup
    )
    assert child.get_subagent_executor(child_setup) is not root.get_subagent_executor(
        root_setup
    )
    for cache, setup in (
        (root, child_setup),
        (sibling, child_setup),
        (child, _EchoDeferredSetup()),
    ):
        with pytest.raises(ValueError, match="must be registered"):
            cache.get_subagent_executor(setup)
