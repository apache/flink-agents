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
from concurrent.futures import CancelledError
from typing import Any

import cloudpickle
import pytest

from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.exceptions import UncapturableException, is_cancellation
from flink_agentic_streams.runtime.durable_exception import (
    deserialize_durable_exception,
    serialize_durable_exception,
)
from flink_agentic_streams.runtime.tests.test_flink_runner_context_reconcilable import (
    _close_runner_context,
    _create_runner_context,
    _FakeJavaRunnerContext,
    _preload_pending,
    _run_async,
)


class _KeywordOnlyError(Exception):
    """Pickles, but cannot be rebuilt: unpickling calls ``cls(*args)``."""

    def __init__(self, message: str, *, status: int) -> None:
        super().__init__(message)
        self.status = status


class _UnpicklableError(Exception):
    def __init__(self, message: str) -> None:
        super().__init__(message)
        self.lock = threading.Lock()


_KEYWORD_ONLY_NAME = f"{__name__}._KeywordOnlyError"
_UNPICKLABLE_NAME = f"{__name__}._UnpicklableError"


def _refuse_pickling(self: Any) -> None:
    msg = "cannot pickle 'pemja.PyJObject' object"
    raise TypeError(msg)


def _fake_java_throwable(class_name: str, cause: Any = None) -> Any:
    """Build an object shaped like the ``pemja.PyJObject`` of a Java throwable: it
    prints as the Java throwable does and cannot be pickled.
    """

    def j_class(name: str | None) -> Any:
        if name is None:
            return None
        parent = "java.lang.Exception" if name != "java.lang.Exception" else None
        return type(
            "PyJObject",
            (),
            {
                "__module__": "pemja",
                "getName": lambda self: name,
                "getSuperclass": lambda self: j_class(parent),
            },
        )()

    return type(
        "PyJObject",
        (),
        {
            "__module__": "pemja",
            "__reduce_ex__": lambda self, protocol: _refuse_pickling(self),
            "__str__": lambda self: f"{class_name}: call failed",
            "getClass": lambda self: j_class(class_name),
            "getCause": lambda self: cause,
        },
    )()


_INTERRUPTED = "java.lang.InterruptedException"
_CLOSED_BY_INTERRUPT = "java.nio.channels.ClosedByInterruptException"
_INTERRUPTED_IO = "java.io.InterruptedIOException"
_ILLEGAL_STATE = "java.lang.IllegalStateException"


def _java_error(class_name: str, cause: Any = None) -> RuntimeError:
    return RuntimeError(_fake_java_throwable(class_name, cause))


def _execute(ctx: Any, asynchronous: bool, func: Any, **kwargs: Any) -> Any:
    if asynchronous:
        return _run_async(ctx.durable_execute_async(func, **kwargs))
    return ctx.durable_execute(func, **kwargs)


def _run_twice(
    store: _FakeJavaRunnerContext, asynchronous: bool, func: Any, **kwargs: Any
) -> list[BaseException]:
    """Execute the call, then replay it in a new context over the same store."""
    raised = []
    for _ in range(2):
        store.current_call_index = 0
        ctx = _create_runner_context(store)
        try:
            with pytest.raises(BaseException) as error:
                _execute(ctx, asynchronous, func, **kwargs)
            raised.append(error.value)
        finally:
            _close_runner_context(ctx)
    return raised


def test_picklable_exception_round_trips_with_its_type() -> None:
    restored = deserialize_durable_exception(
        serialize_durable_exception(ValueError("boom"))
    )

    assert type(restored) is ValueError
    assert restored.args == ("boom",)


def test_exception_that_cannot_be_rebuilt_falls_back_to_class_and_message() -> None:
    restored = deserialize_durable_exception(
        serialize_durable_exception(_KeywordOnlyError("rate limited", status=429))
    )

    assert type(restored) is RuntimeError
    assert str(restored) == f"{_KEYWORD_ONLY_NAME}: rate limited"


def test_exception_that_cannot_be_pickled_falls_back_to_class_and_message() -> None:
    restored = deserialize_durable_exception(
        serialize_durable_exception(_UnpicklableError("payment declined"))
    )

    assert type(restored) is RuntimeError
    assert str(restored) == f"{_UNPICKLABLE_NAME}: payment declined"


def test_payload_written_before_the_envelope_still_loads() -> None:
    restored = deserialize_durable_exception(cloudpickle.dumps(ValueError("old")))

    assert type(restored) is ValueError
    assert restored.args == ("old",)


@pytest.mark.parametrize("asynchronous", [False, True])
def test_replay_of_exception_that_cannot_be_rebuilt(asynchronous: bool) -> None:
    calls = []

    def call() -> None:
        calls.append(1)
        msg = "rate limited"
        raise _KeywordOnlyError(msg, status=429)

    store = _FakeJavaRunnerContext()
    first, replayed = _run_twice(store, asynchronous, call)

    assert type(first) is _KeywordOnlyError
    assert type(replayed) is RuntimeError
    assert str(replayed) == f"{_KEYWORD_ONLY_NAME}: rate limited"
    assert len(calls) == 1
    assert [slot.status for slot in store.call_results] == ["FAILED"]


def test_gather_replays_exception_that_cannot_be_rebuilt() -> None:
    calls = []

    def call() -> None:
        calls.append(1)
        msg = "rate limited"
        raise _KeywordOnlyError(msg, status=429)

    store = _FakeJavaRunnerContext()
    errors = []
    for _ in range(2):
        store.current_call_index = 0
        ctx = _create_runner_context(store)
        try:
            outcomes = _run_async(ctx.gather(ctx.durable_execute_async(call)))
            errors.append(outcomes[0].error)
        finally:
            _close_runner_context(ctx)

    assert type(errors[0]) is _KeywordOnlyError
    assert type(errors[1]) is RuntimeError
    assert str(errors[1]) == f"{_KEYWORD_ONLY_NAME}: rate limited"
    assert len(calls) == 1


@pytest.mark.parametrize("asynchronous", [False, True])
def test_exception_that_cannot_be_pickled_is_recorded(asynchronous: bool) -> None:
    calls = []

    def call() -> None:
        calls.append(1)
        msg = "payment declined"
        raise _UnpicklableError(msg)

    store = _FakeJavaRunnerContext()
    first, replayed = _run_twice(store, asynchronous, call)

    assert type(first) is _UnpicklableError
    assert type(replayed) is RuntimeError
    assert str(replayed) == f"{_UNPICKLABLE_NAME}: payment declined"
    assert len(calls) == 1
    assert [slot.status for slot in store.call_results] == ["FAILED"]


@pytest.mark.parametrize("asynchronous", [False, True])
@pytest.mark.parametrize("use_reconciler", [False, True])
def test_pending_slot_keeps_exception_that_cannot_be_pickled(
    use_reconciler: bool, asynchronous: bool
) -> None:
    def call() -> None:
        msg = "payment declined"
        raise _UnpicklableError(msg)

    def reconciler() -> None:
        msg = "payment declined"
        raise _UnpicklableError(msg)

    store = _FakeJavaRunnerContext()
    _preload_pending(store, call)
    ctx = _create_runner_context(store)
    kwargs = {"reconciler": reconciler} if use_reconciler else {}
    try:
        with pytest.raises(_UnpicklableError, match="payment declined"):
            _execute(ctx, asynchronous, call, **kwargs)
    finally:
        _close_runner_context(ctx)

    assert [slot.status for slot in store.call_results] == ["FAILED"]
    restored = deserialize_durable_exception(store.call_results[0].exception_payload)
    assert str(restored) == f"{_UNPICKLABLE_NAME}: payment declined"


@pytest.mark.parametrize(
    "error",
    [
        _java_error(_INTERRUPTED),
        _java_error(_CLOSED_BY_INTERRUPT),
        _java_error("java.util.concurrent.CancellationException"),
        _java_error("java.lang.RuntimeException", _fake_java_throwable(_INTERRUPTED)),
    ],
    ids=["direct", "closed-by-interrupt", "cancelled", "wrapped"],
)
def test_java_cancellation_is_recognized(error: RuntimeError) -> None:
    wrapped = ConnectionError("call failed")
    wrapped.__cause__ = error

    assert is_cancellation(error)
    assert is_cancellation(wrapped)


@pytest.mark.parametrize(
    "error",
    [
        _java_error(_ILLEGAL_STATE),
        # An ordinary network timeout is an InterruptedIOException too.
        _java_error(_INTERRUPTED_IO),
        RuntimeError("java.lang.InterruptedException: sleep interrupted"),
        ValueError("boom"),
        None,
    ],
    ids=["other-java", "interrupted-io", "message-only", "python", "none"],
)
def test_other_failures_are_not_cancellations(error: Any) -> None:
    assert not is_cancellation(error)


def test_java_interruption_is_not_recorded() -> None:
    calls = []

    def call() -> str:
        calls.append(1)
        if len(calls) == 1:
            raise _java_error(_INTERRUPTED)
        return "done"

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        with pytest.raises(RuntimeError):
            ctx.durable_execute(call)
    finally:
        _close_runner_context(ctx)
    assert store.call_results == []

    store.current_call_index = 0
    ctx = _create_runner_context(store)
    try:
        assert ctx.durable_execute(call) == "done"
    finally:
        _close_runner_context(ctx)
    assert len(calls) == 2
    assert [slot.status for slot in store.call_results] == ["SUCCEEDED"]


@pytest.mark.parametrize("use_reconciler", [False, True])
def test_java_interruption_leaves_pending_slot(use_reconciler: bool) -> None:
    def call() -> None:
        raise _java_error(_INTERRUPTED)

    store = _FakeJavaRunnerContext()
    _preload_pending(store, call)
    ctx = _create_runner_context(store)
    kwargs = {"reconciler": call} if use_reconciler else {}
    try:
        with pytest.raises(RuntimeError):
            ctx.durable_execute(call, **kwargs)
    finally:
        _close_runner_context(ctx)

    assert [slot.status for slot in store.call_results] == ["PENDING"]
    assert store.current_call_index == 0


@pytest.mark.parametrize("signal", [KeyboardInterrupt, SystemExit, GeneratorExit])
@pytest.mark.parametrize("phase", ["completion_only", "reserved", "reconciling"])
def test_process_exit_does_not_complete_a_sync_durable_call(
    signal: type[BaseException], phase: str
) -> None:
    interruption = signal()
    attempts = []

    def run(step: str) -> str:
        attempts.append(step)
        if len(attempts) == 1:
            raise interruption
        return "recovered"

    def call() -> str:
        return run("call")

    def reconcile() -> str:
        return run("reconcile")

    store = _FakeJavaRunnerContext()
    if phase == "reconciling":
        _preload_pending(store, call)
    reconciler = None if phase == "completion_only" else reconcile
    ctx = _create_runner_context(store)
    try:
        with pytest.raises(signal) as raised:
            ctx.durable_execute(call, reconciler=reconciler)
        assert raised.value is interruption
    finally:
        _close_runner_context(ctx)
    assert store.current_call_index == 0
    assert [slot.status for slot in store.call_results] == (
        [] if reconciler is None else ["PENDING"]
    )

    ctx = _create_runner_context(store)
    try:
        assert ctx.durable_execute(call, reconciler=reconciler) == "recovered"
    finally:
        _close_runner_context(ctx)
    assert attempts == [
        "reconcile" if phase == "reconciling" else "call",
        "call" if reconciler is None else "reconcile",
    ]
    assert [slot.status for slot in store.call_results] == ["SUCCEEDED"]


def test_other_java_failure_is_recorded() -> None:
    calls = []

    def call() -> None:
        calls.append(1)
        raise _java_error(_ILLEGAL_STATE)

    store = _FakeJavaRunnerContext()
    first, replayed = _run_twice(store, False, call)

    assert type(first) is RuntimeError
    assert type(replayed) is RuntimeError
    assert str(replayed) == f"builtins.RuntimeError: {_ILLEGAL_STATE}: call failed"
    assert len(calls) == 1
    assert [slot.status for slot in store.call_results] == ["FAILED"]


class _UnprintableError(Exception):
    def __str__(self) -> str:
        msg = "formatter failed"
        raise ValueError(msg)


def test_exception_whose_message_cannot_be_formatted_round_trips() -> None:
    restored = deserialize_durable_exception(
        serialize_durable_exception(_UnprintableError())
    )

    assert type(restored) is _UnprintableError


@pytest.mark.parametrize("pending", [False, True])
def test_exception_whose_message_cannot_be_formatted_is_recorded(
    pending: bool,
) -> None:
    def call() -> None:
        raise _UnprintableError

    store = _FakeJavaRunnerContext()
    if pending:
        _preload_pending(store, call)
    ctx = _create_runner_context(store)
    try:
        with pytest.raises(_UnprintableError):
            ctx.durable_execute(call)
    finally:
        _close_runner_context(ctx)

    assert [slot.status for slot in store.call_results] == ["FAILED"]


def test_non_ascii_message_survives_the_fallback() -> None:
    restored = deserialize_durable_exception(
        serialize_durable_exception(_UnpicklableError("결제 거절: café"))
    )

    assert str(restored) == f"{_UNPICKLABLE_NAME}: 결제 거절: café"


@pytest.mark.parametrize("protocol", range(cloudpickle.pickle.HIGHEST_PROTOCOL + 1))
def test_payload_written_with_any_pickle_protocol_is_read_as_legacy(
    protocol: int,
) -> None:
    payload = cloudpickle.dumps(ValueError("old"), protocol=protocol)

    restored = deserialize_durable_exception(payload)

    assert type(restored) is ValueError


@pytest.mark.parametrize("wrapper", [bytes, bytearray, memoryview])
def test_payload_is_read_from_any_bytes_like_object(wrapper: Any) -> None:
    payload = wrapper(serialize_durable_exception(ValueError("boom")))

    assert type(deserialize_durable_exception(payload)) is ValueError


def test_truncated_record_is_reported() -> None:
    payload = serialize_durable_exception(ValueError("boom"))
    with pytest.raises(RuntimeError, match="durable call exception"):
        deserialize_durable_exception(payload[:-5])


def test_failure_raised_while_handling_an_interruption_is_not_one() -> None:
    try:
        try:
            raise _java_error(_INTERRUPTED)
        except RuntimeError:
            msg = "declined"
            raise ValueError(msg)  # noqa: B904
    except ValueError as error:
        failure = error

    assert failure.__context__ is not None
    assert not is_cancellation(failure)


def test_interruption_is_found_past_an_argument_that_cannot_be_inspected() -> None:
    not_a_throwable = type("PyJObject", (), {"__module__": "pemja"})()
    error = ConnectionError(not_a_throwable)
    error.__cause__ = _java_error(_INTERRUPTED)

    assert is_cancellation(error)


@pytest.mark.parametrize("use_reconciler", [False, True])
def test_java_interruption_is_not_recorded_by_async_call(
    use_reconciler: bool,
) -> None:
    def call() -> None:
        raise _java_error(_INTERRUPTED)

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    kwargs = {"reconciler": call} if use_reconciler else {}
    try:
        with pytest.raises(RuntimeError):
            _run_async(ctx.durable_execute_async(call, **kwargs))
    finally:
        _close_runner_context(ctx)

    expected = ["PENDING"]
    assert [slot.status for slot in store.call_results] == expected
    assert store.current_call_index == 1


@pytest.mark.parametrize("asynchronous", [False, True])
@pytest.mark.parametrize("use_reconciler", [False, True])
def test_java_interruption_leaves_preloaded_pending_slot(
    use_reconciler: bool, asynchronous: bool
) -> None:
    interruption = _java_error(_INTERRUPTED)

    def call() -> None:
        raise interruption

    store = _FakeJavaRunnerContext()
    _preload_pending(store, call)
    ctx = _create_runner_context(store)
    kwargs = {"reconciler": call} if use_reconciler else {}
    try:
        with pytest.raises(RuntimeError) as raised:
            _execute(ctx, asynchronous, call, **kwargs)
    finally:
        _close_runner_context(ctx)

    assert raised.value is interruption
    assert [slot.status for slot in store.call_results] == ["PENDING"]
    assert store.current_call_index == (1 if asynchronous else 0)


def test_recovery_reexecutes_an_interrupted_future() -> None:
    calls = []

    def call() -> str:
        calls.append(1)
        if len(calls) == 1:
            raise _java_error(_INTERRUPTED)
        return "done"

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        future = ctx.durable_execute_async(call)
        with pytest.raises(RuntimeError):
            _run_async(future)
        assert not future._is_done()
        store.current_call_index = 0
        outcomes = _run_async(ctx.gather(ctx.durable_execute_async(call)))
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].value == "done"
    assert len(calls) == 2
    assert [slot.status for slot in store.call_results] == ["SUCCEEDED"]


def test_exception_whose_message_cannot_be_formatted_is_recorded_by_async_call() -> (
    None
):
    def call() -> None:
        raise _UnprintableError

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        with pytest.raises(_UnprintableError):
            _run_async(ctx.durable_execute_async(call))
    finally:
        _close_runner_context(ctx)

    assert [slot.status for slot in store.call_results] == ["FAILED"]


def test_java_interruption_in_gather_leaves_the_slot_pending() -> None:
    interruption = _java_error(_INTERRUPTED)

    def interrupted() -> None:
        raise interruption

    def declined() -> None:
        msg = "payment declined"
        raise _UnpicklableError(msg)

    def completed() -> str:
        return "done"

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(
        store, config=AgentConfiguration({"async.batch.parallelism": 1})
    )
    try:
        with pytest.raises(RuntimeError) as raised:
            _run_async(
                ctx.gather(
                    ctx.durable_execute_async(declined),
                    ctx.durable_execute_async(interrupted),
                    ctx.durable_execute_async(completed),
                )
            )
    finally:
        _close_runner_context(ctx)

    assert raised.value is interruption
    assert [slot.status for slot in store.call_results] == [
        "FAILED",
        "PENDING",
        "PENDING",
    ]
    assert store.current_call_index == 3


def test_gather_records_exception_that_cannot_be_pickled() -> None:
    calls = []

    def declined() -> None:
        calls.append(1)
        msg = "payment declined"
        raise _UnpicklableError(msg)

    store = _FakeJavaRunnerContext()
    errors = []
    for _ in range(2):
        store.current_call_index = 0
        ctx = _create_runner_context(store)
        try:
            outcomes = _run_async(ctx.gather(ctx.durable_execute_async(declined)))
            errors.append(outcomes[0].error)
        finally:
            _close_runner_context(ctx)

    assert type(errors[0]) is _UnpicklableError
    assert str(errors[1]) == f"{_UNPICKLABLE_NAME}: payment declined"
    assert len(calls) == 1


def test_recovery_reexecutes_an_interrupted_gather() -> None:
    calls = []

    def call() -> str:
        calls.append(1)
        if len(calls) == 1:
            raise _java_error(_INTERRUPTED)
        return "done"

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        gathered = ctx.gather(ctx.durable_execute_async(call))
        with pytest.raises(RuntimeError):
            _run_async(gathered)
        store.current_call_index = 0
        outcomes = _run_async(ctx.gather(ctx.durable_execute_async(call)))
    finally:
        _close_runner_context(ctx)

    assert outcomes[0].value == "done"
    assert len(calls) == 2
    assert [slot.status for slot in store.call_results] == ["SUCCEEDED"]


def test_inspection_never_replaces_the_failure() -> None:
    class _Hostile(Exception):
        @property
        def args(self) -> tuple:
            raise KeyboardInterrupt

    assert not is_cancellation(_Hostile())


def test_long_message_is_stored_once() -> None:
    message = "x" * 450_000
    error = ValueError(message)

    payload = serialize_durable_exception(error)
    restored = deserialize_durable_exception(payload)

    assert len(payload) < len(cloudpickle.dumps(error)) + 20 * 1024
    assert restored.args == (message,)


def test_long_message_of_unpicklable_exception_is_truncated_in_the_fallback() -> None:
    restored = deserialize_durable_exception(
        serialize_durable_exception(_UnpicklableError("x" * 20_000))
    )

    text = str(restored)
    assert text.startswith(f"{_UNPICKLABLE_NAME}: " + "x" * 16 * 1024)
    assert text.endswith("... [truncated]")
    assert len(text) < 17 * 1024


@pytest.mark.parametrize("mode", ["single", "ordinary_batch", "mixed_batch"])
@pytest.mark.parametrize("wrapped", [False, True])
def test_ordinary_java_interruption_propagates_without_caching(
    mode: str, wrapped: bool
) -> None:
    interruption = _java_error(_INTERRUPTED)
    if wrapped:
        cause = interruption
        interruption = ConnectionError("resource call interrupted")
        interruption.__cause__ = cause
    calls = []

    def call() -> str:
        calls.append(1)
        if len(calls) == 1:
            raise interruption
        return "retried"

    durable_calls = []

    def durable() -> str:
        durable_calls.append(1)
        return "durable"

    later_calls = []

    def later() -> str:
        later_calls.append(1)
        return "later"

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(
        store, config=AgentConfiguration({"async.batch.parallelism": 1})
    )
    try:
        future = ctx.execute_async(call)
        if mode == "single":
            handle = future
        else:
            sibling = (
                ctx.durable_execute_async(durable)
                if mode == "mixed_batch"
                else ctx.execute_async(lambda: "ordinary")
            )
            if mode == "mixed_batch":
                handle = ctx.gather(sibling, future, ctx.durable_execute_async(later))
            else:
                handle = ctx.gather(sibling, future)
        with pytest.raises(type(interruption)) as raised:
            _run_async(handle)
        assert raised.value is interruption
        assert store.current_call_index == (2 if mode == "mixed_batch" else 0)
        # The durable sibling completed before the interruption, so its outcome is
        # kept and recovery rereads it instead of running it again.
        assert [slot.status for slot in store.call_results] == (
            ["SUCCEEDED", "PENDING"] if mode == "mixed_batch" else []
        )
        assert not future._is_done()
        previous_later_calls = len(later_calls)

        store.current_call_index = 0
        future = ctx.execute_async(call)
        if mode == "single":
            handle = future
        elif mode == "mixed_batch":
            handle = ctx.gather(
                ctx.durable_execute_async(durable),
                future,
                ctx.durable_execute_async(later),
            )
        else:
            handle = ctx.gather(ctx.execute_async(lambda: "ordinary"), future)
        result = _run_async(handle)
        assert (result if mode == "single" else result[1].value) == "retried"
        assert _run_async(future) == "retried"
        assert len(calls) == 2
        if mode == "mixed_batch":
            assert result[0].value == "durable"
            assert durable_calls == [1]
            assert result[2].value == "later"
            assert len(later_calls) == previous_later_calls + 1
            assert [slot.status for slot in store.call_results] == [
                "SUCCEEDED",
                "SUCCEEDED",
            ]
            assert store.current_call_index == 2
        else:
            assert store.operations == []
    finally:
        _close_runner_context(ctx)


@pytest.mark.parametrize("asynchronous", [False, True])
@pytest.mark.parametrize("pending", [False, True])
@pytest.mark.parametrize("java_origin", [False, True])
def test_framework_fault_is_not_recorded_and_recovery_can_retry(
    asynchronous, pending, java_origin
):
    attempts = []
    fault = (
        _java_error("org.apache.flink.agenticstreams.plan.exceptions.UncapturableException")
        if java_origin
        else UncapturableException("framework unavailable")
    )

    def call() -> str:
        attempts.append(1)
        if len(attempts) == 1:
            raise fault
        return "recovered"

    store = _FakeJavaRunnerContext()
    if pending:
        _preload_pending(store, call)
    ctx = _create_runner_context(store)
    try:
        with pytest.raises(Exception) as caught:
            _execute(ctx, asynchronous, call)
        assert caught.value is fault
    finally:
        _close_runner_context(ctx)
    assert [slot.status for slot in store.call_results] == (
        ["PENDING"] if pending or asynchronous else []
    )
    store.current_call_index = 0
    recovered = _create_runner_context(store)
    try:
        assert _execute(recovered, asynchronous, call) == "recovered"
    finally:
        _close_runner_context(recovered)
    assert len(attempts) == 2
    assert [slot.status for slot in store.call_results] == ["SUCCEEDED"]


def test_durable_batch_framework_fault_leaves_its_slot_pending():
    def failed() -> None:
        message = "batch state fault"
        raise UncapturableException(message)

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(
        store, config=AgentConfiguration({"async.batch.parallelism": 1})
    )
    try:
        futures = [
            ctx.durable_execute_async(lambda: "before", durable_id="before"),
            ctx.durable_execute_async(failed),
            ctx.durable_execute_async(lambda: "after", durable_id="after"),
        ]
        with pytest.raises(UncapturableException, match="batch state fault"):
            _run_async(ctx.gather(*futures))
    finally:
        _close_runner_context(ctx)
    assert [slot.status for slot in store.call_results] == [
        "SUCCEEDED",
        "PENDING",
        "PENDING",
    ]
    assert store.current_call_index == 3


@pytest.mark.parametrize("asynchronous", [False, True])
@pytest.mark.parametrize(
    "error_type", [InterruptedError, CancelledError, asyncio.CancelledError]
)
def test_wrapped_cancellation_is_reexecuted_on_recovery(
    asynchronous: bool, error_type: type[BaseException]
) -> None:
    failure = RuntimeError("call interrupted")
    failure.__cause__ = error_type("cancelled")
    calls = []

    def call() -> str:
        calls.append(1)
        if len(calls) == 1:
            raise failure
        return "recovered"

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        with pytest.raises(RuntimeError) as raised:
            _execute(ctx, asynchronous, call)
        assert raised.value is failure
        assert all(slot.status == "PENDING" for slot in store.call_results)
    finally:
        _close_runner_context(ctx)

    store.current_call_index = 0
    ctx = _create_runner_context(store)
    try:
        assert _execute(ctx, asynchronous, call) == "recovered"
    finally:
        _close_runner_context(ctx)
    assert len(calls) == 2
    assert [slot.status for slot in store.call_results] == ["SUCCEEDED"]
