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
"""API lifecycle declarations for classes, functions, methods, and fields.

Decorators attach immutable metadata and return the original object. They do not
wrap calls, emit warnings, or change signatures or abstract-method behavior.
The same metadata classes can be used in ``typing.Annotated`` for fields.

Explicit metadata lives in ``__flink_agents_stability__`` and
``__flink_agents_deprecated__`` on a class or function. For static/class methods
it lives on ``__func__``; for properties it lives on ``fget``. Readers must use
the declaration's own ``__dict__`` to avoid accidental superclass inheritance.
Unmarked members may use their enclosing type's stability, but deprecation is
recorded independently. No metadata is copied onto members or subclasses.
Deprecated declarations also expose a version message in ``__deprecated__``.
"""

from collections.abc import Callable
from dataclasses import dataclass
from inspect import isfunction
from typing import TypeVar

__all__ = [
    "Stable",
    "Experimental",
    "Internal",
    "Deprecated",
    "stable",
    "experimental",
    "internal",
    "deprecated",
]

_T = TypeVar("_T")


@dataclass(frozen=True, kw_only=True)
class Stable:
    """Stable API metadata, also usable in ``Annotated[T, Stable(since=...)]``.

    Args:
        since: First official release under the Stable classification.
    """

    since: str


@dataclass(frozen=True, kw_only=True)
class Experimental:
    """Experimental API metadata for decorators and ``Annotated`` fields.

    Args:
        since: First official release of the complete Experimental interface.
            Omit while ``in_progress`` is true.
        in_progress: Whether the feature is incomplete. Once complete and aligned
            across applicable interfaces, clear this flag and set ``since``.
    """

    since: str | None = None
    in_progress: bool = False


@dataclass(frozen=True)
class Internal:
    """Internal implementation metadata, with no compatibility guarantee."""


@dataclass(frozen=True, kw_only=True)
class Deprecated:
    """Deprecation metadata, separate from the API's original classification.

    Describe replacement APIs or withdrawal guidance in the API documentation.

    Args:
        since: First official release announcing deprecation.
    """

    since: str


def _mark(
    target: _T,
    metadata: Stable | Experimental | Internal | Deprecated,
) -> _T:
    subject: object = target
    if isinstance(target, staticmethod | classmethod):
        subject = target.__func__
    elif isinstance(target, property):
        subject = target.fget
    if not isinstance(subject, type) and not isfunction(subject):
        msg = "lifecycle decorators require a class, function, or method; use Annotated for fields"
        raise TypeError(msg)
    attribute = (
        "__flink_agents_deprecated__"
        if isinstance(metadata, Deprecated)
        else "__flink_agents_stability__"
    )
    existing = vars(subject).get(attribute)
    if existing is not None and existing != metadata:
        msg = f"conflicting lifecycle markers: {existing!r} and {metadata!r}"
        raise ValueError(msg)
    setattr(subject, attribute, metadata)
    if isinstance(metadata, Deprecated):
        subject.__deprecated__ = f"Deprecated since {metadata.since}."
    return target


def stable(*, since: str) -> Callable[[_T], _T]:
    """Mark an API Stable without changing the decorated object or its calls."""
    metadata = Stable(since=since)
    return lambda target: _mark(target, metadata)


def experimental(
    *, since: str | None = None, in_progress: bool = False
) -> Callable[[_T], _T]:
    """Mark an API Experimental, optionally indicating an incomplete feature."""
    metadata = Experimental(since=since, in_progress=in_progress)
    return lambda target: _mark(target, metadata)


def internal(target: _T) -> _T:
    """Mark an internal class, function, or method without changing its behavior."""
    return _mark(target, Internal())


def deprecated(*, since: str) -> Callable[[_T], _T]:
    """Record deprecation separately, without wrapping calls or emitting warnings."""
    metadata = Deprecated(since=since)
    return lambda target: _mark(target, metadata)


# Apply the markers after their definitions so internal can mark itself.
internal(Stable)
internal(Experimental)
internal(Internal)
internal(Deprecated)
internal(stable)
internal(experimental)
internal(internal)
internal(deprecated)
