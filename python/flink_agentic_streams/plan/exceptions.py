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
"""Framework fault and cancellation handling shared by plan and runtime."""

import asyncio
import traceback
from collections.abc import Callable, Mapping
from concurrent.futures import CancelledError
from typing import Any

_MAX_CAUSE_DEPTH = 64
_JAVA_FRAMEWORK_FAULT = (
    "org.apache.flink.agenticstreams.plan.exceptions.UncapturableException"
)

# InterruptedIOException also represents ordinary network timeouts, so it must
# not classify an attempt as cancelled.
_JAVA_INTERRUPTION_CLASSES = frozenset(
    {"java.lang.InterruptedException", "java.nio.channels.ClosedByInterruptException"}
)
_JAVA_CANCELLATION_CLASSES = _JAVA_INTERRUPTION_CLASSES | {
    "java.util.concurrent.CancellationException"
}


class UncapturableException(RuntimeError):
    """A framework fault that must not become a response or a durable outcome."""


class InvalidToolArgumentsError(ValueError):
    """Tool arguments that do not match the tool's schema.

    The message is the application diagnostic. ``model_feedback`` tells the model how
    to correct the arguments it supplied. It never contains argument values or mentions
    injected arguments, and is None when no visible argument is at fault.
    """

    def __init__(self, message: str, model_feedback: str | None = None) -> None:
        """Pair the diagnostic with the text that may be shown to the model."""
        super().__init__(message)
        self.model_feedback = model_feedback


def _is_pemja_object(value: Any) -> bool:
    cls = type(value)
    return cls.__name__ == "PyJObject" and cls.__module__.split(".")[0] == "pemja"


def _java_class_matches(java_class: Any, names: frozenset[str]) -> bool:
    for _ in range(_MAX_CAUSE_DEPTH):
        if java_class is None:
            return False
        if str(java_class.getName()) in names:
            return True
        java_class = java_class.getSuperclass()
    return False


def _java_throwable_matches(value: Any, names: frozenset[str]) -> bool:
    try:
        for _ in range(_MAX_CAUSE_DEPTH):
            if value is None or not _is_pemja_object(value):
                return False
            if _java_class_matches(value.getClass(), names):
                return True
            value = value.getCause()
    except BaseException:
        return False
    return False


def find_java_exception(
    exception: BaseException | None, class_names: frozenset[str]
) -> Any | None:
    """Find a Java throwable carried by Pemja, preserving its outer cause chain.

    Inspect actual classes and explicit causes. Messages and implicit Python
    contexts do not classify a failure. Inspection must not replace the failure.
    """
    try:
        current = exception
        for _ in range(_MAX_CAUSE_DEPTH):
            if current is None:
                break
            for arg in current.args:
                if _java_throwable_matches(arg, class_names):
                    return arg
            current = current.__cause__
    except BaseException:
        return None
    return None


def is_uncapturable(exception: BaseException | None) -> bool:
    """Recognize a native Python marker or a Java marker through explicit causes."""
    try:
        current = exception
        for _ in range(_MAX_CAUSE_DEPTH):
            if current is None:
                break
            if isinstance(current, UncapturableException):
                return True
            current = current.__cause__
    except BaseException:
        return False
    return (
        find_java_exception(exception, frozenset({_JAVA_FRAMEWORK_FAULT})) is not None
    )


def raise_if_uncapturable(exception: BaseException | None) -> None:
    """Keep a marked fault out of an application failure conversion or recording."""
    if is_uncapturable(exception):
        raise exception


def is_cancellation(exception: BaseException | None) -> bool:
    """Recognize Python or Java cancellation through explicit causes.

    Ignore messages and implicit contexts: an unrelated failure raised while
    handling a cancellation is not itself a cancellation.
    """
    return _cancellation_kind(exception) is not None


def _cancellation_kind(exception: BaseException | None) -> str | None:
    """Distinguish interruption so the Java runner can restore its interrupt flag."""
    current = exception
    for _ in range(_MAX_CAUSE_DEPTH):
        if current is None:
            break
        if isinstance(current, InterruptedError):
            return "INTERRUPTED"
        if isinstance(current, CancelledError | asyncio.CancelledError):
            return "CANCELLED"
        current = current.__cause__
    java_error = find_java_exception(exception, _JAVA_CANCELLATION_CLASSES)
    if java_error is None:
        return None
    if _java_throwable_matches(java_error, _JAVA_INTERRUPTION_CLASSES):
        return "INTERRUPTED"
    return "CANCELLED"


def raise_if_framework_fault_or_cancellation(exception: BaseException | None) -> None:
    """Propagate the original failure before converting or recording an outcome."""
    raise_if_uncapturable(exception)
    if is_cancellation(exception):
        raise exception


def _message(exception: BaseException) -> str:
    try:
        return str(exception)
    except Exception:
        return "<message unavailable>"


def _trace(exception: BaseException) -> str:
    try:
        return "".join(traceback.format_exception(exception))
    except Exception:
        return "<traceback unavailable>"


def capture_framework_fault(function: Callable, args: tuple) -> tuple:
    """Encode marked faults and cancellation before Pemja loses their types.

    Successful values have an outer (True, value) tuple, so user data cannot be
    mistaken for a fault. Ordinary application exceptions keep Pemja's existing
    exception handling. Java faults travel as their original throwable objects.
    """
    try:
        value = function(*args)
    except (Exception, asyncio.CancelledError) as error:
        if not is_uncapturable(error):
            kind = _cancellation_kind(error)
            if kind is not None:
                return False, kind, _message(error)
            raise
        java_error = find_java_exception(error, frozenset({_JAVA_FRAMEWORK_FAULT}))
        direct_java = (
            java_error is not None
            and len(error.args) == 1
            and error.args[0] is java_error
            and error.__cause__ is None
        )
        cls = type(error)
        return (
            False,
            java_error,
            f"{cls.__module__}.{cls.__qualname__}",
            _message(error),
            None if direct_java else _trace(error),
        )
    return True, value


def invoke_with_framework_faults(
    namespace: Mapping[str, Any], name: str, *args: Any
) -> tuple:
    """Invoke an entry point in its owning interpreter's namespace."""
    parts = name.split(".")
    function = namespace[parts[0]]
    for part in parts[1:]:
        function = getattr(function, part)
    return capture_framework_fault(function, args)
