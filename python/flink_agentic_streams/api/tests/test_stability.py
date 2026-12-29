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
import inspect
import warnings
from abc import ABC, abstractmethod
from dataclasses import FrozenInstanceError
from typing import TYPE_CHECKING, Annotated, get_args, get_type_hints

import pytest

if TYPE_CHECKING:
    from collections.abc import AsyncIterator, Iterator

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.stability import (
    Deprecated,
    Experimental,
    Internal,
    Stable,
    deprecated,
    experimental,
    internal,
    stable,
)


@pytest.mark.parametrize(
    ("decorate", "metadata"),
    [
        (stable(since=V1_0_0), Stable(since="1.0.0")),
        (experimental(since="1.1.0"), Experimental(since="1.1.0")),
        (experimental(in_progress=True), Experimental(in_progress=True)),
        (internal, Internal()),
    ],
)
def test_decorators_preserve_function_identity_and_behavior(decorate, metadata):
    error = RuntimeError("original exception")

    def target(value: object, *, fail: bool = False) -> object:
        """Original documentation."""
        if fail:
            raise error
        return value

    signature = inspect.signature(target)
    marked = decorate(target)
    assert marked is target
    assert inspect.signature(marked) == signature
    assert marked.__doc__ == "Original documentation."
    assert vars(marked)["__flink_agents_stability__"] == metadata
    value = object()
    assert marked(value) is value
    with pytest.raises(RuntimeError) as raised:
        marked(value, fail=True)
    assert raised.value is error


def test_class_marker_preserves_construction_and_dataclass_metadata_is_immutable():
    class Example:
        def __init__(self, value) -> None:
            self.value = value

    marked = stable(since=V1_0_0)(Example)
    assert marked is Example
    assert type(marked(7)) is Example
    assert marked(7).value == 7
    metadata = vars(marked)["__flink_agents_stability__"]
    with pytest.raises(FrozenInstanceError):
        metadata.since = "2.0.0"


@pytest.mark.parametrize("deprecation_outermost", [True, False])
def test_deprecation_preserves_stability_in_either_order(deprecation_outermost):
    def target() -> str:
        """Use the replacement API."""
        return "still supported"

    signature = inspect.signature(target)
    decorators = [stable(since=V1_0_0), deprecated(since="1.2.0")]
    if not deprecation_outermost:
        decorators.reverse()
    for decorate in decorators:
        assert decorate(target) is target
    assert vars(target)["__flink_agents_stability__"] == Stable(since="1.0.0")
    assert vars(target)["__flink_agents_deprecated__"] == Deprecated(since="1.2.0")
    assert target.__deprecated__ == "Deprecated since 1.2.0."
    assert target.__doc__ == "Use the replacement API."
    assert inspect.signature(target) == signature
    with warnings.catch_warnings(record=True) as emitted:
        warnings.simplefilter("always")
        assert target() == "still supported"
    assert not emitted


def test_deprecation_on_classes():
    @deprecated(since="1.2.0")
    @stable(since=V1_0_0)
    class Example:
        pass

    assert type(Example()) is Example
    assert vars(Example)["__flink_agents_deprecated__"] == Deprecated(since="1.2.0")
    assert Example.__deprecated__ == "Deprecated since 1.2.0."


def test_async_and_generator_functions_are_not_wrapped():
    async def async_function(value) -> object:
        return value

    def generator() -> "Iterator[int]":
        yield 7

    async def async_generator() -> "AsyncIterator[int]":
        yield 9

    for function in (async_function, generator, async_generator):
        assert stable(since=V1_0_0)(function) is function
    assert inspect.iscoroutinefunction(async_function)
    assert inspect.isgeneratorfunction(generator)
    assert inspect.isasyncgenfunction(async_generator)
    assert asyncio.run(async_function(3)) == 3
    assert list(generator()) == [7]


@pytest.mark.parametrize("descriptor_type", [staticmethod, classmethod, property])
@pytest.mark.parametrize("marker_outermost", [True, False])
@pytest.mark.parametrize(
    ("decorate", "attribute", "metadata"),
    [
        (
            experimental(since="1.1.0"),
            "__flink_agents_stability__",
            Experimental(since="1.1.0"),
        ),
        (
            deprecated(since="1.2.0"),
            "__flink_agents_deprecated__",
            Deprecated(since="1.2.0"),
        ),
    ],
)
def test_descriptor_binding_and_metadata(
    descriptor_type, marker_outermost, decorate, attribute, metadata
):
    def function(*args: object) -> tuple[object, ...]:
        return args

    if marker_outermost:
        descriptor = descriptor_type(function)
        assert decorate(descriptor) is descriptor
    else:
        descriptor = descriptor_type(decorate(function))

    class Example:
        member = descriptor

    instance = Example()
    if descriptor_type is staticmethod:
        assert Example.member() == ()
        assert instance.member() == ()
    elif descriptor_type is classmethod:
        assert Example.member() == (Example,)
        assert instance.member() == (Example,)
    else:
        assert instance.member == (instance,)
    assert vars(Example)["member"] is descriptor
    assert vars(function)[attribute] == metadata
    if isinstance(metadata, Deprecated):
        assert function.__deprecated__ == "Deprecated since 1.2.0."
    else:
        assert "__deprecated__" not in vars(function)


def test_property_setter_behavior_is_preserved():
    class Example:
        def __init__(self) -> None:
            self._value = 1

        @stable(since=V1_0_0)
        @property
        def value(self) -> int:
            return self._value

        @value.setter
        def value(self, value) -> None:
            self._value = value

    instance = Example()
    instance.value = 3
    assert instance.value == 3
    assert vars(Example.value.fget)["__flink_agents_stability__"] == Stable(
        since="1.0.0"
    )


@pytest.mark.parametrize("marker_outermost", [True, False])
def test_abstract_method_remains_abstract(marker_outermost):
    def method(self) -> int:
        return 1

    if marker_outermost:
        method = stable(since=V1_0_0)(abstractmethod(method))
    else:
        method = abstractmethod(stable(since=V1_0_0)(method))

    class Base(ABC):  # noqa: B024 -- abstract method is assigned below
        required = method

    with pytest.raises(TypeError, match="abstract"):
        Base()

    class Implementation(Base):
        def required(self) -> int:
            return 2

    assert Implementation().required() == 2


def test_abstract_classmethod_and_property_remain_abstract():
    class Base(ABC):
        @classmethod
        @experimental(since=V1_0_0)
        @abstractmethod
        def create(cls) -> None:
            pass

        @property
        @stable(since=V1_0_0)
        @abstractmethod
        def value(self) -> None:
            pass

    assert Base.__abstractmethods__ == {"create", "value"}
    with pytest.raises(TypeError, match="abstract"):
        Base()


def test_enclosing_type_metadata_and_explicit_member_override_are_distinct():
    @stable(since=V1_0_0)
    class Example:
        def existing(self) -> None:
            pass

        @experimental(in_progress=True)
        def added(self) -> None:
            pass

        @internal
        def helper(self) -> None:
            pass

    # Readers fall back to the declaring type only for an unmarked member.
    owner = vars(Example)["__flink_agents_stability__"]
    assert vars(Example.existing).get("__flink_agents_stability__", owner) == Stable(
        since="1.0.0"
    )
    assert vars(Example.added).get("__flink_agents_stability__", owner) == Experimental(
        in_progress=True
    )
    assert vars(Example.helper)["__flink_agents_stability__"] == Internal()
    assert "__flink_agents_stability__" not in vars(Example.existing)


def test_subclass_does_not_implicitly_acquire_or_mutate_base_metadata():
    @stable(since=V1_0_0)
    class Base:
        @stable(since=V1_0_0)
        def method(self) -> None:
            pass

    class Child(Base):
        def method(self) -> None:
            pass

    assert "__flink_agents_stability__" not in vars(Child)
    assert "__flink_agents_stability__" not in vars(Child.method)
    assert experimental(since="1.1.0")(Child) is Child
    assert vars(Child)["__flink_agents_stability__"] == Experimental(since="1.1.0")
    assert vars(Base)["__flink_agents_stability__"] == Stable(since="1.0.0")
    assert vars(Base.method)["__flink_agents_stability__"] == Stable(since="1.0.0")


def test_unmarked_declarations_remain_unmarked():
    class Example:
        def method(self) -> None:
            pass

    assert "__flink_agents_stability__" not in vars(Example)
    assert "__flink_agents_stability__" not in vars(Example.method)


def test_annotated_fields_preserve_values_and_expose_independent_lifecycles():
    @stable(since=V1_0_0)
    class Names:
        EXISTING: str = "existing"
        NEW: Annotated[str, Experimental(since="1.1.0")] = "new"
        PARTIAL: Annotated[str, Experimental(in_progress=True)] = "partial"
        HELPER: Annotated[str, Internal()] = "helper"
        OLD: Annotated[str, Stable(since="1.0.0"), Deprecated(since="1.2.0")] = "old"

    hints = get_type_hints(Names, include_extras=True)
    assert hints["EXISTING"] is str
    assert get_args(hints["NEW"]) == (str, Experimental(since="1.1.0"))
    assert get_args(hints["PARTIAL"]) == (str, Experimental(in_progress=True))
    assert get_args(hints["HELPER"]) == (str, Internal())
    assert get_args(hints["OLD"])[1:] == (
        Stable(since="1.0.0"),
        Deprecated(since="1.2.0"),
    )
    assert type(Names.NEW) is str
    assert Names.NEW == "new"
    assert Names.OLD == "old"
    assert vars(Names)["__flink_agents_stability__"] == Stable(since="1.0.0")


@pytest.mark.parametrize(
    ("first", "second"),
    [
        (stable(since=V1_0_0), experimental(since="1.1.0")),
        (internal, stable(since=V1_0_0)),
        (deprecated(since="1.1.0"), deprecated(since="1.2.0")),
    ],
)
def test_conflicting_markers_are_rejected(first, second):
    def target() -> None:
        pass

    first(target)
    original_metadata = vars(target).copy()
    with pytest.raises(ValueError, match="conflicting lifecycle markers"):
        second(target)
    assert vars(target) == original_metadata


@pytest.mark.parametrize("value", ["field", 42, object(), property()])
def test_decorators_reject_unsupported_targets(value):
    with pytest.raises(TypeError, match="use Annotated for fields"):
        stable(since=V1_0_0)(value)
