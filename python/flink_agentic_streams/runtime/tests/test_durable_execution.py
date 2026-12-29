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
"""Tests for durable execution helper functions."""

import sys

import pytest

from flink_agentic_streams.runtime.durable_execution import (
    _compute_args_digest,
    _compute_function_id,
    _validate_reconciler_callable,
)


def sample_function(x: int, y: int) -> int:
    """A sample function for testing."""
    return x + y


class SampleClass:
    """A sample class for testing method function IDs."""

    def instance_method(self, x: int) -> int:
        """An instance method."""
        return x * 2

    @staticmethod
    def static_method(x: int) -> int:
        """A static method."""
        return x * 3

    @classmethod
    def class_method(cls, x: int) -> int:
        """A class method."""
        return x * 4


class ReconcilerCallables:
    """Helpers for reconciler callable validation tests."""

    def __init__(self, prefix: str) -> None:
        """Store a prefix used by the helper callables."""
        self.prefix = prefix

    def bound_no_arg(self) -> str:
        """Return a bound zero-argument reconciler result."""
        return f"bound:{self.prefix}"

    def requires_arg(self, value: int) -> str:
        """Require an argument so validation can reject the callable."""
        return f"{self.prefix}:{value}"


def test_compute_function_id_for_function() -> None:
    """Test function ID computation for regular functions."""
    func_id = _compute_function_id(sample_function)
    assert "sample_function" in func_id
    assert "test_durable_execution" in func_id


def test_compute_function_id_for_lambda() -> None:
    """Test function ID computation for lambda functions."""
    lambda_func = lambda x: x + 1  # noqa: E731
    func_id = _compute_function_id(lambda_func)
    assert "<lambda>" in func_id


def test_compute_function_id_for_method() -> None:
    """Test function ID computation for instance methods."""
    obj = SampleClass()
    func_id = _compute_function_id(obj.instance_method)
    assert "instance_method" in func_id
    assert "SampleClass" in func_id


def test_compute_function_id_for_static_method() -> None:
    """Test function ID computation for static methods."""
    func_id = _compute_function_id(SampleClass.static_method)
    assert "static_method" in func_id


def test_compute_function_id_for_class_method() -> None:
    """Test function ID computation for class methods."""
    func_id = _compute_function_id(SampleClass.class_method)
    assert "class_method" in func_id


def test_compute_args_digest_basic() -> None:
    """Test args digest computation for basic types."""
    digest1 = _compute_args_digest((1, 2), {"key": "value"})
    digest2 = _compute_args_digest((1, 2), {"key": "value"})
    # Same arguments should produce same digest
    assert digest1 == digest2

    # Different arguments should produce different digest
    digest3 = _compute_args_digest((1, 3), {"key": "value"})
    assert digest1 != digest3


def test_compute_args_digest_empty() -> None:
    """Test args digest computation for empty arguments."""
    digest = _compute_args_digest((), {})
    assert len(digest) == 16  # SHA256 truncated to 16 chars


def test_nested_container_types_are_distinct():
    values = {None, True, 2, 1.5, b"x", "x", (0,), frozenset({"red", "blue"})}
    assert _compute_args_digest(({"items": [values]},), {}) != _compute_args_digest(
        ({"items": [frozenset(values)]},), {}
    )


def test_compute_args_digest_order_matters() -> None:
    """Test that argument order affects the digest."""
    digest1 = _compute_args_digest((1, 2), {})
    digest2 = _compute_args_digest((2, 1), {})
    assert digest1 != digest2


def test_compute_args_digest_kwargs_vs_args() -> None:
    """Test that kwargs and args produce different digests."""
    digest1 = _compute_args_digest((1,), {"y": 2})
    digest2 = _compute_args_digest((1, 2), {})
    assert digest1 != digest2


def test_argument_types_and_order_are_part_of_identity():
    values = (None, False, 0, 0.0, -0.0, "0", b"0", [0], (0,), {0}, frozenset({0}))
    assert len({_compute_args_digest((v,), {}) for v in values}) == len(values)
    assert _compute_args_digest(([1, 2],), {}) != _compute_args_digest(([2, 1],), {})
    assert _compute_args_digest(({1: 2},), {}) != _compute_args_digest(({"1": 2},), {})
    assert _compute_args_digest(({"a": 1, "b": 2},), {}) != _compute_args_digest(
        ({"b": 2, "a": 1},), {}
    )
    assert _compute_args_digest((), {"a": 1, "b": 2}) != _compute_args_digest(
        (), {"b": 2, "a": 1}
    )


def test_argument_boundaries_are_unambiguous() -> None:
    """Byte strings can contain any delimiter, including a zero byte."""
    assert _compute_args_digest((b"a", b"\0b"), {}) != _compute_args_digest(
        (b"a\0", b"b"), {}
    )


def test_scalar_identity_ignores_object_sharing() -> None:
    """A worker can reconstruct equal strings in separate objects."""
    value = "a string shared by two arguments"
    copy = value.encode().decode()
    assert value is not copy
    assert _compute_args_digest((value, value), {}) == _compute_args_digest(
        (value, copy), {}
    )


def test_argument_identity_ignores_object_sharing():
    """The same values can arrive as shared or independent objects after recovery."""
    shared = ["red"]
    first = _compute_args_digest((shared, shared), {})
    assert first == _compute_args_digest((["red"], ["red"]), {})

    # A new submission reads the current contents of the same object.
    shared.append("blue")
    assert _compute_args_digest((shared, shared), {}) != first


def test_cyclic_argument_requires_explicit_id():
    items = []
    items.append({"loop": items})
    with pytest.raises(TypeError, match="durable_id"):
        _compute_args_digest((items,), {})


def test_deeply_nested_argument_requires_explicit_id() -> None:
    items = []
    for _ in range(sys.getrecursionlimit()):
        items = [items]
    with pytest.raises(TypeError, match="durable_id"):
        _compute_args_digest((items,), {})


def test_subclass_with_builtin_value_requires_explicit_id():
    class Label(str):
        pass

    with pytest.raises(TypeError, match="Label.*durable_id"):
        _compute_args_digest((), {"labels": {Label("a"): 1}})


def test_unsupported_types_do_not_run_metaclass_hooks() -> None:
    """Argument validation and its error message only inspect the actual type."""

    class Alias(type):
        def __eq__(cls, other: object) -> bool:
            return other is cls.__base__

        @property
        def __name__(cls) -> str:
            pytest.fail("read a user-defined type name")

    class Label(bytes, metaclass=Alias):
        pass

    class Labels(list, metaclass=Alias):
        pass

    for value in (Label(b"tag"), Labels(["tag"])):
        with pytest.raises(TypeError, match="Label.*durable_id"):
            _compute_args_digest((value,), {})


def test_validate_reconciler_callable_accepts_none() -> None:
    """Allow omitting the reconciler callable."""
    assert _validate_reconciler_callable(None) is None


def test_validate_reconciler_callable_accepts_zero_arg_function() -> None:
    """Accept a zero-argument reconciler function."""

    def reconciler() -> str:
        return "ok"

    validated = _validate_reconciler_callable(reconciler)

    assert validated is reconciler
    assert validated() == "ok"


def test_validate_reconciler_callable_accepts_bound_zero_arg_method() -> None:
    """Accept a bound reconciler method with no remaining arguments."""
    callables = ReconcilerCallables("client")
    bound_method = callables.bound_no_arg

    validated = _validate_reconciler_callable(bound_method)

    assert validated is bound_method
    assert validated() == "bound:client"


def test_validate_reconciler_callable_requires_callable() -> None:
    """Reject non-callable reconciler values."""
    with pytest.raises(TypeError, match="reconciler must be callable"):
        _validate_reconciler_callable(1)  # type: ignore[arg-type]


def test_validate_reconciler_callable_requires_zero_args() -> None:
    """Reject reconciler callables that require arguments."""
    callables = ReconcilerCallables("client")

    with pytest.raises(
        TypeError, match="reconciler must be a callable that takes no arguments"
    ):
        _validate_reconciler_callable(callables.requires_arg)
