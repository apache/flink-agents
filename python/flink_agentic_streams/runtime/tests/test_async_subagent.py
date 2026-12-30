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
"""Tests for the async sub-agent base in pub/sub mode."""

from concurrent.futures import CancelledError
from datetime import timedelta
from threading import Event, Thread
from typing import Any
from unittest.mock import patch

import pytest
from pydantic import PrivateAttr

from flink_agentic_streams.api.subagent import (
    BaseAsyncSubagentSetup,
    RunStatus,
    SubagentResult,
)
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.runtime.flink_runner_context import close_async_thread_pool
from flink_agentic_streams.runtime.subagent_executor import SubagentExecutor
from flink_agentic_streams.runtime.tests.future_test_utils import (  # noqa: F401
    RuntimeContext,
    close_runtime_contexts,
)
from flink_agentic_streams.runtime.tests.test_flink_runner_context_reconcilable import (
    _create_runner_context,
    _drain,
    _FakeJavaRunnerContext,
)
from flink_agentic_streams.runtime.tests.test_subagent_executor import _FakeTask, _run


class _RecordingContext(RuntimeContext):
    pass


class _MockAsyncSetup(BaseAsyncSubagentSetup):
    """Example integration: an in-memory asynchronous agent service.

    Demonstrates that an integration only supplies the transport primitives
    plus the optional cancel hook; counters let tests assert how many times
    each endpoint was hit.
    """

    _runs: dict = PrivateAttr(default_factory=dict)
    _queries_until_complete: int = PrivateAttr(default=2)
    _fail_on_post: bool = PrivateAttr(default=False)
    _post_count: int = PrivateAttr(default=0)
    _status_query_count: int = PrivateAttr(default=0)
    _fetch_count: int = PrivateAttr(default=0)
    _cancel_count: int = PrivateAttr(default=0)

    def __init__(
        self, queries_until_complete: int = 2, fail_on_post: bool = False
    ) -> None:
        super().__init__()
        self._queries_until_complete = queries_until_complete
        self._fail_on_post = fail_on_post
        # Runs turn terminal after a fixed number of probes rather than after
        # elapsed time, so probing without a delay keeps the counts identical
        # and the tests fast.
        self.status_poll_interval = timedelta(0)

    def call_submit_request(self, session_id: str, call_id: str, prompt: Any) -> None:
        self._post_count += 1
        if self._fail_on_post:
            msg = "post failed"
            raise RuntimeError(msg)
        self._runs[f"{session_id}#{call_id}"] = {
            "result": f"done:{prompt}",
            "error": None,
            "queries_remaining": self._queries_until_complete,
        }

    def call_query_status(self, session_id: str, call_id: str) -> RunStatus:
        self._status_query_count += 1
        run = self._runs.get(f"{session_id}#{call_id}")
        if run is None:
            return RunStatus.not_started()
        if run["queries_remaining"] > 0:
            run["queries_remaining"] -= 1
            return RunStatus.running()
        if run["error"] is None:
            return RunStatus.completed()
        return RunStatus.failed(run["error"])

    def call_fetch_result(self, session_id: str, call_id: str) -> SubagentResult:
        self._fetch_count += 1
        run = self._runs.get(f"{session_id}#{call_id}")
        if run is None:
            return SubagentResult.error("no run on record")
        if run["error"] is None:
            return SubagentResult.ok(run["result"])
        return SubagentResult.error(run["error"])

    def call_cancel_request(self, session_id: str, call_id: str) -> None:
        self._cancel_count += 1

    def seed_run(
        self,
        session_id: str,
        call_id: str,
        result: Any,
        error: str | None,
        queries_until_complete: int,
    ) -> None:
        """Inject a run that already exists remotely, exercising reconciler reuse."""
        self._runs[f"{session_id}#{call_id}"] = {
            "result": result,
            "error": error,
            "queries_remaining": queries_until_complete,
        }

    def post_count(self) -> int:
        """Number of times the POST endpoint has been hit."""
        return self._post_count

    def status_query_count(self) -> int:
        """Number of times the status endpoint has been probed."""
        return self._status_query_count

    def fetch_count(self) -> int:
        """Number of times the result endpoint has been fetched."""
        return self._fetch_count

    def cancel_count(self) -> int:
        """Number of times the cancel hook has been invoked."""
        return self._cancel_count


# ------------------------------------------------------------------------------------------
# Construction: the status_poll_interval YAML argument
# ------------------------------------------------------------------------------------------


class _PlainAsyncSetup(BaseAsyncSubagentSetup):
    """Concrete base without transport overrides or a custom constructor, so
    construction kwargs flow through the pydantic validation of the fields.
    """

    def call_submit_request(self, session_id: str, call_id: str, prompt: Any) -> None:
        raise NotImplementedError

    def call_query_status(self, session_id: str, call_id: str) -> RunStatus:
        raise NotImplementedError

    def call_fetch_result(self, session_id: str, call_id: str) -> SubagentResult:
        raise NotImplementedError


def test_status_poll_interval_is_set_from_the_yaml_argument() -> None:
    setup = _PlainAsyncSetup(status_poll_interval=123)

    assert setup.status_poll_interval == timedelta(milliseconds=123)


def test_status_poll_interval_defaults_to_500() -> None:
    assert _PlainAsyncSetup().status_poll_interval == timedelta(milliseconds=500)


# ------------------------------------------------------------------------------------------
# The pub: one durable POST, issued immediately
# ------------------------------------------------------------------------------------------


def test_submit_posts_immediately_under_the_call_identity() -> None:
    setup = _MockAsyncSetup()
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))

    assert setup.post_count() == 1
    assert setup.status_query_count() == 0
    assert setup.fetch_count() == 0
    assert len(ctx._j_runner_context.call_results) == 1
    assert ctx._j_runner_context.call_results[0].function_id == "sid-1#call-1"
    assert future.session_id == "sid-1"
    assert future.call_id == "call-1"


def test_post_failure_fails_the_submit() -> None:
    setup = _MockAsyncSetup(fail_on_post=True)
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    with pytest.raises(RuntimeError, match="post failed"):
        _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
    assert setup.status_query_count() == 0
    assert setup.fetch_count() == 0


def test_short_forms_fail_without_a_prepared_task() -> None:
    setup = _MockAsyncSetup()
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    with pytest.raises(RuntimeError, match="No prepared action task"):
        _run(executor.submit(ctx, "ping"))
    with pytest.raises(RuntimeError, match="No prepared action task"):
        _run(executor.submit(ctx, "ping", "sid-1"))
    assert setup.post_count() == 0


def test_short_forms_assign_through_the_prepared_task() -> None:
    """Short forms assign ids from the executing task and POST under them."""
    setup = _MockAsyncSetup()
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()
    executor.on_action_prepared(_FakeTask())

    handle = _run(executor.submit(ctx, "ping"))

    assert setup.post_count() == 1
    assert handle.call_id == f"{handle.session_id}-1"
    posted = ctx._j_runner_context.call_results[0]
    assert posted.function_id == f"{handle.session_id}#{handle.call_id}"


# ------------------------------------------------------------------------------------------
# The crash-window reconciler of the POST
# ------------------------------------------------------------------------------------------


@pytest.mark.parametrize(
    "remote_state", ["not_started", "running", "completed", "failed"]
)
def test_recovery_reconciles_pending_submission(remote_state: str) -> None:
    setup = _MockAsyncSetup(queries_until_complete=0)
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()
    # A checkpoint captured the pending POST. The remote request may or may not
    # have landed before the attempt stopped; recovery must query before reposting.
    journal = ctx._j_runner_context
    journal.appendPendingCall("sid-1#call-1")
    if remote_state != "not_started":
        setup.seed_run(
            "sid-1",
            "call-1",
            "done:ping",
            "run exploded" if remote_state == "failed" else None,
            1 if remote_state == "running" else 0,
        )

    _run(executor.submit(ctx, "ping", "sid-1", "call-1"))

    assert setup.status_query_count() == 1
    assert setup.post_count() == (1 if remote_state == "not_started" else 0)
    assert setup.fetch_count() == 0
    assert [(call.function_id, call.status) for call in journal.call_results] == [
        ("sid-1#call-1", "SUCCEEDED")
    ]


# ------------------------------------------------------------------------------------------
# The sub: status probes and the await composition
# ------------------------------------------------------------------------------------------


def test_done_probes_the_status_directly_without_durable_calls() -> None:
    setup = _MockAsyncSetup(queries_until_complete=1)
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))

    assert future.done() is False  # first probe: RUNNING
    assert future.done() is True  # second probe: COMPLETED
    assert setup.status_query_count() == 2
    assert len(ctx._j_runner_context.call_results) == 1  # only the pub POST


def test_await_waits_durably_then_fetches() -> None:
    setup = _MockAsyncSetup(queries_until_complete=2)
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
    result = _run(future)

    assert result.success is True
    assert result.result == "done:ping"
    assert ctx._j_runner_context.call_results[1].function_id == "sid-1#call-1#await"
    # Two RUNNING probes, the terminal one, then the separate fetch.
    assert setup.status_query_count() == 3
    assert setup.fetch_count() == 1


def test_await_surfaces_a_failed_run_without_fetching() -> None:
    setup = _MockAsyncSetup(queries_until_complete=0)
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
    # The remote run fails before the handle resolves.
    setup.seed_run("sid-1", "call-1", None, "run exploded", 0)
    result = _run(future)

    assert result.success is False
    assert "run exploded" in result.error_message
    assert setup.fetch_count() == 0


def test_resolve_twice_runs_one_durable_await() -> None:
    setup = _MockAsyncSetup(queries_until_complete=0)
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
    first = _run(future)
    second = _run(future)

    assert first is second
    # Only the pub POST and one await composition.
    assert len(ctx._j_runner_context.call_results) == 2


# ------------------------------------------------------------------------------------------
# Failover replay: fresh probes may take a different path to the same result
# ------------------------------------------------------------------------------------------


def test_replay_after_the_run_completed_takes_fewer_probes() -> None:
    # Original execution: the run completes only after two RUNNING probes.
    original = _MockAsyncSetup(queries_until_complete=2)
    original.seed_run("sid-1", "call-1", "done:ping", None, 2)
    before = SubagentExecutor.create(original, "reviewer")._await_until_terminal(
        "sid-1", "call-1", Event(), Event()
    )
    assert original.status_query_count() == 3

    # Replay: the run has already reached a terminal state, so the same await
    # takes a shorter path — fewer probes — to the same result.
    replay = _MockAsyncSetup(queries_until_complete=2)
    replay.seed_run("sid-1", "call-1", "done:ping", None, 0)
    after = SubagentExecutor.create(replay, "reviewer")._await_until_terminal(
        "sid-1", "call-1", Event(), Event()
    )

    assert after.success is True
    assert after.result == before.result
    assert replay.status_query_count() == 1


# ------------------------------------------------------------------------------------------
# Cancellation: the hook's return governs the cancelled resolve
# ------------------------------------------------------------------------------------------


def test_cancel_then_resolve_raises_cancelled_error_by_default() -> None:
    setup = _MockAsyncSetup()
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
    future.cancel()

    assert setup.cancel_count() == 1
    assert future.done() is True
    with pytest.raises(CancelledError):
        _run(future)
    # The pub landed, but the cancelled resolve never awaited nor fetched.
    assert setup.post_count() == 1
    assert setup.status_query_count() == 0
    assert setup.fetch_count() == 0
    assert len(ctx._j_runner_context.call_results) == 1


def test_repeated_cancel_is_a_local_no_op() -> None:
    setup = _MockAsyncSetup()
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
    future.cancel()
    future.cancel()

    # A repeated cancel on the same handle does not propagate again; a
    # failover replay creates a fresh handle, which may.
    assert setup.cancel_count() == 1


def test_cancel_after_the_resolve_is_ignored() -> None:
    setup = _MockAsyncSetup(queries_until_complete=0)
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
    assert _run(future).result == "done:ping"

    future.cancel()

    assert setup.cancel_count() == 0
    assert _run(future).result == "done:ping"


def test_cancel_propagates_through_the_group() -> None:
    setup = _MockAsyncSetup()
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    first = _run(executor.submit(ctx, "a", "sid-1", "call-1"))
    second = _run(executor.submit(ctx, "b", "sid-1", "call-2"))
    first.combine(second).cancel()

    assert setup.cancel_count() == 2
    with pytest.raises(CancelledError):
        _run(first)
    with pytest.raises(CancelledError):
        _run(second)


def test_combine_resolves_every_handle_of_the_batch() -> None:
    setup = _MockAsyncSetup(queries_until_complete=0)
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()

    first = _run(executor.submit(ctx, "a", "sid-1", "call-1"))
    second = _run(executor.submit(ctx, "b", "sid-1", "call-2"))

    outcomes = _run(first.combine(second))

    assert [outcome.result for outcome in outcomes] == ["done:a", "done:b"]


# ------------------------------------------------------------------------------------------
# Pending-call registry: the task must resolve every handle it submits
# ------------------------------------------------------------------------------------------


def test_lifecycle_dropped_handles_fail_the_finished_task() -> None:
    """An async handle left unresolved fails the task on finish, matching Java."""
    setup = _MockAsyncSetup()
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()
    executor.on_action_prepared(_FakeTask())

    _run(executor.submit(ctx, "ping"))

    with pytest.raises(RuntimeError, match="finished without resolving"):
        executor.on_action_finishing(_FakeTask())


def test_lifecycle_resolved_handles_let_the_task_finish() -> None:
    """Awaiting every submitted handle lets the task finish cleanly."""
    setup = _MockAsyncSetup(queries_until_complete=0)
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()
    executor.on_action_prepared(_FakeTask())

    handle = _run(executor.submit(ctx, "ping"))
    _run(handle)

    executor.on_action_finishing(_FakeTask())


def test_lifecycle_cancelled_handles_let_the_task_finish() -> None:
    """Cancelling a submitted handle unregisters it so the task finishes."""
    setup = _MockAsyncSetup()
    executor = SubagentExecutor.create(setup, "reviewer")
    ctx = _RecordingContext()
    executor.on_action_prepared(_FakeTask())

    handle = _run(executor.submit(ctx, "ping"))
    handle.cancel()

    executor.on_action_finishing(_FakeTask())


@pytest.mark.parametrize(
    "value", [timedelta(microseconds=1500), "1500 us", "PT0.0015S"]
)
def test_status_poll_interval_duration_roundtrip(value: Any) -> None:
    setup = _PlainAsyncSetup(status_poll_interval=value)
    restored = _PlainAsyncSetup.model_validate_json(setup.model_dump_json())
    assert restored.status_poll_interval == timedelta(microseconds=1500)


@pytest.mark.parametrize("value", ["-1 ms", "1 ns", "invalid", None])
def test_invalid_status_poll_interval(value: Any) -> None:
    with pytest.raises(ValueError, match="status_poll_interval"):
        _PlainAsyncSetup(status_poll_interval=value)


# ------------------------------------------------------------------------------------------
# Shutdown: closing the async pool ends the wait; recovery resumes it
# ------------------------------------------------------------------------------------------


class _SlowPollingSetup(_MockAsyncSetup):
    """A run that stays RUNNING for one long poll interval."""

    _probed: Event = PrivateAttr(default_factory=Event)

    def __init__(self) -> None:
        super().__init__(queries_until_complete=1)
        self.status_poll_interval = timedelta(seconds=30)

    def call_query_status(self, session_id: str, call_id: str) -> RunStatus:
        status = super().call_query_status(session_id, call_id)
        self._probed.set()
        return status


def test_closing_the_pool_interrupts_the_await_and_recovery_resumes_it() -> None:
    setup = _SlowPollingSetup()
    ctx = _RecordingContext()
    journal = ctx._j_runner_context

    executor = SubagentExecutor.create(setup, "reviewer")
    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
    waiter = future.__await__()
    next(waiter)
    assert setup._probed.wait(timeout=5)

    # The operator closes while the remote run is still RUNNING.
    closer = Thread(target=close_async_thread_pool, args=(ctx.executor,))
    closer.start()
    closer.join(timeout=5)
    assert not closer.is_alive()

    with pytest.raises(InterruptedError):
        next(waiter)
    # Stopping is neither an outcome of the run nor a remote cancellation.
    assert [(call.function_id, call.status) for call in journal.call_results] == [
        ("sid-1#call-1", "SUCCEEDED"),
        ("sid-1#call-1#await", "PENDING"),
    ]
    assert setup.cancel_count() == 0
    assert setup.fetch_count() == 0

    # Recovery replays the recorded submission and waits for the same run.
    journal.current_call_index = 0
    recovered = _RecordingContext(journal)
    executor = SubagentExecutor.create(setup, "reviewer")
    result = _run(_run(executor.submit(recovered, "ping", "sid-1", "call-1")))

    assert result.result == "done:ping"
    assert setup.post_count() == 1


def test_finalizing_a_gather_after_shutdown_does_not_cancel_remote_runs() -> None:
    setup = _SlowPollingSetup()
    ctx = _RecordingContext(config=AgentConfiguration({"async.batch.parallelism": 1}))
    executor = SubagentExecutor.create(setup, "reviewer")
    first = _run(executor.submit(ctx, "a", "sid-1", "call-1"))
    second = _run(executor.submit(ctx, "b", "sid-1", "call-2"))

    waiter = ctx.gather(first, second).__await__()
    next(waiter)
    assert setup._probed.wait(timeout=5)
    assert setup.post_count() == 2
    assert setup.status_query_count() == 1

    # PemJa finalizes the suspended gather after the operator closes the pool.
    close_async_thread_pool(ctx.executor)
    waiter.close()

    assert setup.cancel_count() == 0
    assert [call.status for call in ctx._j_runner_context.call_results] == [
        "SUCCEEDED",
        "SUCCEEDED",
        "PENDING",
        "PENDING",
    ]


@pytest.mark.parametrize(
    "status",
    [RunStatus.completed(), RunStatus.failed("remote failure")],
    ids=["completed", "failed"],
)
def test_shutdown_during_a_terminal_probe_leaves_the_await_pending(
    status: RunStatus,
) -> None:
    ctx = _RecordingContext()
    probing = Event()

    class _InFlightProbe(_MockAsyncSetup):
        def call_query_status(self, session_id: str, call_id: str) -> RunStatus:
            probing.set()
            assert ctx.executor.closing.wait(timeout=5)
            return status

    setup = _InFlightProbe()
    executor = SubagentExecutor.create(setup, "reviewer")
    future = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
    waiter = future.__await__()
    next(waiter)
    assert probing.wait(timeout=5)
    close_async_thread_pool(ctx.executor)

    with pytest.raises(InterruptedError):
        next(waiter)
    assert setup.fetch_count() == 0
    assert ctx._j_runner_context.call_results[-1].status == "PENDING"


@pytest.mark.parametrize("timeout", [False, True], ids=["cancel", "timeout"])
def test_stopping_a_running_wait_releases_the_worker(timeout: bool) -> None:
    journal = _FakeJavaRunnerContext()
    config = AgentConfiguration({"async.batch.timeout": "1 s"})
    ctx = _create_runner_context(journal, config, executor_workers=1)

    class _UnresponsiveRun(_SlowPollingSetup):
        def call_cancel_request(self, session_id: str, call_id: str) -> None:
            super().call_cancel_request(session_id, call_id)
            # The remote run stays RUNNING. Make the poller exit before gather
            # collects outcomes to exercise the cancellation/timeout race.
            ctx.executor.submit(lambda: None).result(timeout=5)

    setup = _UnresponsiveRun()
    executor = SubagentExecutor.create(setup, "reviewer")
    try:
        handle = _run(executor.submit(ctx, "ping", "sid-1", "call-1"))
        waiter = (ctx.gather(handle) if timeout else handle).__await__()
        with patch("flink_agentic_streams.runtime.async_future.time") as clock:
            clock.monotonic.return_value = 0
            next(waiter)
            assert setup._probed.wait(timeout=5)
            if timeout:
                clock.monotonic.return_value = 2
                outcomes = _drain(waiter)
                assert isinstance(outcomes[0].error, TimeoutError)
                assert journal.call_results[-1].status == "FAILED"
            else:
                handle.cancel()
                with pytest.raises(CancelledError):
                    next(waiter)
                assert journal.call_results[-1].status == "PENDING"
        assert setup.status_query_count() == 1
        assert setup.fetch_count() == 0
        assert setup.cancel_count() == 1
    finally:
        close_async_thread_pool(ctx.executor)


def test_cancelling_one_probe_does_not_interrupt_another_run() -> None:
    ctx = _RecordingContext()
    probing = {"a": Event(), "b": Event()}
    release = Event()

    class _InFlightProbe(_MockAsyncSetup):
        def call_query_status(self, session_id: str, call_id: str) -> RunStatus:
            probing[call_id].set()
            assert release.wait(timeout=5)
            return RunStatus.completed()

    setup = _InFlightProbe()
    executor = SubagentExecutor.create(setup, "reviewer")
    first = _run(executor.submit(ctx, "one", "sid", "a"))
    second = _run(executor.submit(ctx, "two", "sid", "b"))
    waiter = first.__await__()
    other = second.__await__()
    try:
        next(waiter)
        next(other)
        assert all(event.wait(timeout=5) for event in probing.values())
        first.cancel()
    finally:
        release.set()
    with pytest.raises(CancelledError):
        _drain(waiter)
    assert _drain(other).result == "done:two"
    assert setup.fetch_count() == 1
    assert setup.cancel_count() == 1
