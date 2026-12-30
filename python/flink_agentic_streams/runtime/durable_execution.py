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
import hashlib
import inspect
import marshal
from itertools import chain
from typing import Any, Callable

# Marshal format 2 encodes each scalar by type and value, with no object
# references. Equal strings have the same encoding even when interned.
_MARSHAL_VERSION = 2


def durable_identity_for_call(
    func: Callable,
    args: tuple,
    kwargs: dict | None,
    *,
    durable_id: str | None = None,
) -> str:
    """Identify the call at its position in the Action's durable journal.

    An explicit ID identifies the operation independently of its arguments.
    The default combines the callable's qualified name with a digest of the
    argument values at submission. Lookup and completion use this same ID,
    even if the function mutates a container it receives.

    Raises:
        TypeError: Automatic IDs require supported argument types and
            acyclic containers within the interpreter's recursion limit.
    """
    if durable_id is not None:
        return durable_id
    return f"{_compute_function_id(func)}::{_compute_args_digest(args, kwargs or {})}"


def _compute_function_id(func: Callable) -> str:
    """Return the module and qualified name shared by calls to this function.

    Bound methods on different instances share a name. Callers supply an
    explicit ID when the receiver or closure distinguishes two operations.
    """
    module = getattr(func, "__module__", "<unknown>")
    qualname = getattr(func, "__qualname__", getattr(func, "__name__", "<unknown>"))
    return f"{module}.{qualname}"


def _compute_args_digest(args: tuple, kwargs: dict) -> str:
    """Hash positional and keyword arguments as two ordered groups.

    The memo belongs to one submission. Each occurrence of a shared container
    contributes the same digest as an independent copy at that position.
    """
    try:
        return _container_digest((args, kwargs), {}).hex()[:16]
    except RecursionError as error:
        msg = "Pass an explicit durable_id for deeply nested arguments."
        raise TypeError(msg) from error


def _container_digest(container: Any, memo: dict[int, bytes | None]) -> bytes:
    """Hash each container once. Only set and frozenset members are sorted.

    A memo entry is None while the container is on the current traversal
    path. Revisiting it signals a cycle. Completed entries can be reused
    across branches. Object IDs are local lookup keys only.
    """
    container_id = id(container)
    if container_id in memo:
        cached = memo[container_id]
        if cached is None:
            msg = "Pass an explicit durable_id for cyclic arguments."
            raise TypeError(msg)
        return cached

    memo[container_id] = None
    kind = type(container)
    # Alternating keys and values retain dict order and non-string key types.
    items = chain.from_iterable(container.items()) if kind is dict else container
    members = []
    # Only exact built-ins have a defined encoding. A metaclass can make
    # different types compare equal.
    for item in items:
        item_type = type(item)
        if (
            item_type is int
            or item_type is str
            or item_type is float
            or item_type is bool
            or item_type is bytes
            or item is None
        ):
            members.append(item)
        elif (
            item_type is list
            or item_type is tuple
            or item_type is dict
            or item_type is set
            or item_type is frozenset
        ):
            # The pair distinguishes a nested container from a bytes argument
            # with the same contents as its digest.
            members.append((item_type.__name__, _container_digest(item, memo)))
        else:
            # Use type's own representation without calling user-defined
            # name or repr hooks on the metaclass.
            name = type.__repr__(item_type)
            msg = f"Arguments of type {name} require an explicit durable_id."
            raise TypeError(msg)

    if kind is set or kind is frozenset:
        # Encoded bytes give mixed types a common sort order.
        members.sort(key=lambda item: marshal.dumps(item, _MARSHAL_VERSION))

    result = hashlib.sha256(marshal.dumps(members, _MARSHAL_VERSION)).digest()
    memo[container_id] = result
    return result


def _can_bind_call(
    func: Callable,
    *args: Any,
    **kwargs: Any,
) -> bool:
    """Return whether the callable signature can bind the provided arguments."""
    try:
        inspect.signature(func).bind(*args, **kwargs)
    except (TypeError, ValueError):
        return False
    else:
        return True


def _validate_reconciler_callable(
    reconciler: Callable[[], Any] | None,
) -> Callable[[], Any] | None:
    """Validate that the reconciler callable is either absent or zero-argument."""
    if reconciler is None:
        return None

    if not callable(reconciler):
        err_msg = "reconciler must be callable"
        raise TypeError(err_msg)

    if not _can_bind_call(reconciler):
        err_msg = "reconciler must be a callable that takes no arguments"
        raise TypeError(err_msg)

    return reconciler
