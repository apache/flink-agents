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
from unittest.mock import Mock

import pytest

from flink_agentic_streams.api.memory_object import MemoryType
from flink_agentic_streams.api.memory_reference import MemoryRef
from flink_agentic_streams.runtime.flink_memory_object import (
    FlinkMemoryObject,
    MemoryObjectError,
)
from flink_agentic_streams.runtime.tests.local_memory_object import LocalMemoryObject


class MockRunnerContext:
    def __init__(self, memory: LocalMemoryObject) -> None:
        """Mock RunnerContext for testing resolve() method."""
        self._memory = memory

    @property
    def short_term_memory(self) -> LocalMemoryObject:
        return self._memory


def create_memory() -> LocalMemoryObject:
    """Return a MemoryObject for every test case."""
    return LocalMemoryObject(MemoryType.SHORT_TERM, {})


def test_set_get_involved_ref() -> None:
    mem = create_memory()

    # Test cases: (path, value, type_name)
    test_cases = [
        ("my_int", 1, "int"),
        ("my_float", 3.14, "float"),
        ("my_str", "hello", "str"),
        ("my_list", ["a", "b"], "list"),
        ("my_dict", {"x": 10}, "dict"),
    ]

    for path, value, _expected_type_name in test_cases:
        ref = mem.set(path, value)
        assert isinstance(ref, MemoryRef)
        assert ref.path == path

        retrieved_value = mem.get(ref)
        assert retrieved_value == value


def test_memory_ref_create() -> None:
    path = "a.b.c"
    ref = MemoryRef.create(MemoryType.SHORT_TERM, path)

    assert isinstance(ref, MemoryRef)
    assert ref.path == path


def test_memory_ref_resolve() -> None:
    mem = create_memory()
    ctx = MockRunnerContext(mem)

    test_data = {
        "my_int": 1,
        "my_float": 3.14,
        "my_str": "hello",
        "my_list": ["a", "b"],
        "my_dict": {"x": 10},
    }

    for path, value in test_data.items():
        ref = mem.set(path, value)
        resolved_value = ref.resolve(ctx)
        assert resolved_value == value


def test_get_with_ref_to_nested_object() -> None:
    mem = create_memory()
    obj = mem.new_object("a.b")
    obj.set("c", 10)

    ref = MemoryRef.create(MemoryType.SHORT_TERM, "a")

    resolved_obj = mem.get(ref)
    assert isinstance(resolved_obj, LocalMemoryObject)
    assert resolved_obj.get("b.c") == 10


def test_flink_get_ref_from_nested_object() -> None:
    java_order = Mock()
    java_order.set.return_value.getPath.return_value = "order.id"
    java_order.get.return_value = None
    java_value = java_order.getByAbsolutePath.return_value
    java_value.isNestedObject.return_value = False
    java_value.getValue.return_value = 17
    order = FlinkMemoryObject(MemoryType.SHORT_TERM, java_order)

    ref = order.set("id", 17)

    assert order.get(ref) == 17
    java_order.getByAbsolutePath.assert_called_once_with("SHORT_TERM", "order.id")
    java_order.get.assert_not_called()

    java_order.get.return_value = java_value
    assert order.get("id") == 17
    java_order.get.assert_called_once_with("id")


@pytest.mark.parametrize("serialized", [False, True])
def test_flink_get_rejects_reference_from_different_memory_type(
    serialized: bool,
) -> None:
    java_order = Mock()
    mismatch = "Cannot read a SENSORY MemoryRef from SHORT_TERM memory."
    java_order.getByAbsolutePath.side_effect = ValueError(mismatch)
    order = FlinkMemoryObject(MemoryType.SHORT_TERM, java_order)
    ref = MemoryRef.create(MemoryType.SENSORY, "order.id")

    with pytest.raises(MemoryObjectError, match=mismatch):
        order.get(ref.model_dump() if serialized else ref)

    java_order.getByAbsolutePath.assert_called_once_with("SENSORY", "order.id")
    java_order.get.assert_not_called()


def test_get_with_non_existent_ref() -> None:
    mem = create_memory()

    non_existent_ref = MemoryRef.create(
        MemoryType.SHORT_TERM, "this.path.does.not.exist"
    )

    assert mem.get(non_existent_ref) is None


def test_ref_equality_and_hashing() -> None:
    ref1 = MemoryRef(path="a.b")
    ref2 = MemoryRef(path="a.b")
    ref3 = MemoryRef(path="a.c")

    assert ref1 == ref2
    assert ref1 != ref3

    assert hash(ref1) == hash(ref2)
    assert hash(ref1) != hash(ref3)

    ref_set = {ref1, ref2, ref3}
    assert len(ref_set) == 2
    assert ref1 in ref_set
    assert ref3 in ref_set
