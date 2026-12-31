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
import json
from decimal import Decimal
from typing import Any, ClassVar, Type
from uuid import uuid4

import pytest
from pydantic import Field, ValidationError
from pydantic_core import PydanticSerializationError
from pyflink.common import Row
from pyflink.common.time import Instant

from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.memory_object import MemoryType
from flink_agentic_streams.api.memory_reference import MemoryRef


class _CustomEvent(Event):
    EVENT_TYPE: ClassVar[str] = "custom_event"

    def __init__(self, value: str) -> None:
        super().__init__(type=self.EVENT_TYPE, attributes={"value": value})

    @classmethod
    def from_event(cls, event: Event) -> "_CustomEvent":
        result = cls(value=event.attributes["value"])
        return result.reconstruct_from(event)


class _CustomAliasedEvent(Event):
    custom_value: str = Field(serialization_alias="customValue")


def test_event_init_serializable() -> None:
    Event(type="test", a=1, b=InputEvent(input=1), c=OutputEvent(output="111"))


def test_event_init_non_serializable() -> None:
    with pytest.raises(ValidationError):
        Event(type="test", a=1, b=Type[InputEvent])


def test_event_setattr_serializable() -> None:
    event = Event(type="test", a=1)
    event.c = Event(type="nested")


def test_same_content_creates_distinct_event_occurrences() -> None:
    first = Event(type="test", a=1)
    second = Event(type="test", a=1)

    assert first.id != second.id


def test_mutating_event_payload_preserves_occurrence_id() -> None:
    event = Event(type="test", a=1)
    event_id = event.id

    event.a = 2

    assert event.id == event_id


def test_event_setattr_non_serializable() -> None:
    event = Event(type="test", a=1)
    with pytest.raises(PydanticSerializationError):
        event.c = Type[InputEvent]


def test_input_event_ignore_row_unserializable() -> None:
    InputEvent(input=Row({"a": 1}))


def test_event_row_with_non_serializable_fails() -> None:
    with pytest.raises(ValidationError):
        Event(
            type="test",
            row_field=Row({"a": 1}),
            non_serializable_field=Type[InputEvent],
        )


def test_event_multiple_rows_serializable() -> None:
    Event(type="test", row1=Row({"a": 1}), row2=Row({"b": 2}), normal_field="test")


def test_event_setattr_row_serializable() -> None:
    event = Event(type="test", a=1)
    event.row_field = Row({"key": "value"})


def test_events_with_same_content_have_distinct_random_ids() -> None:
    first = OutputEvent(output="same")
    second = OutputEvent(output="same")

    assert first.id != second.id
    assert first.id.version == 4
    assert second.id.version == 4


def test_event_id_cannot_be_reassigned() -> None:
    event = Event(type="test")

    with pytest.raises(ValidationError, match="Field is frozen") as raised:
        event.id = uuid4()

    assert "reconstruct_from" in str(raised.value)


def test_explicit_none_id_generates_uuid() -> None:
    event = Event(id=None, type="x")

    assert event.id is not None
    assert event.id.version == 4
    assert event.type == "x"


def test_from_json_explicit_null_id_generates_uuid() -> None:
    event = Event.from_json('{"id":null,"type":"x"}')

    assert event.id is not None
    assert event.id.version == 4
    assert event.type == "x"


def test_explicit_none_ids_are_distinct() -> None:
    first = Event(id=None, type="x")
    second = Event(id=None, type="x")

    assert first.id != second.id


def test_event_json_serialization_with_row() -> None:
    event = InputEvent(input=Row({"test": "data"}))
    json_str = event.model_dump_json()
    assert "test" in json_str
    assert "Row" in json_str


def test_row_json_only_tags_values_that_need_type_information() -> None:
    plain = Row("1.20", [0, 42])
    payload = json.loads(OutputEvent(output=plain).model_dump_json())
    assert payload["attributes"]["output"] == {"type": "Row", "values": list(plain)}
    assert Event.from_json(json.dumps(payload)).output == plain

    mixed = Row("1.20", Decimal("1.20"), [0, 42], Instant(0, 42))
    encoded = OutputEvent(output=mixed).model_dump_json()
    assert json.loads(encoded)["attributes"]["output"] == {
        "type": "Row",
        "values": ["1.20", "1.20", [0, 42], [0, 42]],
        "value_types": {"1": "BigDecimal", "3": "Instant"},
    }
    assert Event.from_json(encoded).output == mixed
    assert mixed[3] == Instant(0, 42)


def test_efficient_row_serialization_with_fallback() -> None:
    """Test that the new fallback-based serialization works efficiently."""
    row_data = {"a": 1, "b": "test", "c": [1, 2, 3]}
    event = InputEvent(input=Row(row_data))

    json_str = event.model_dump_json()
    parsed = json.loads(json_str)

    assert parsed["attributes"]["input"]["type"] == "Row"
    assert parsed["attributes"]["input"]["values"] == [row_data]
    assert "id" in parsed  # UUID should be present

    def custom_fallback(obj: Any) -> dict[str, Any]:
        if isinstance(obj, Row):
            return {"custom_type": "CustomRow", "data": obj._values}
        msg = "Unknown type"
        raise ValueError(msg)

    custom_json = event.model_dump_json(fallback=custom_fallback)
    custom_parsed = json.loads(custom_json)

    assert custom_parsed["attributes"]["input"]["custom_type"] == "CustomRow"
    assert custom_parsed["attributes"]["input"]["data"] == [row_data]


def test_event_with_mixed_serializable_types() -> None:
    """Test event with mix of normal and Row types."""
    event = InputEvent(
        input={
            "normal_data": {"key": "value"},
            "row_data": Row({"test": "data"}),
            "list_data": [1, 2, 3],
            "nested_row": {"inner": Row({"nested": True})},
        }
    )

    json_str = event.model_dump_json()

    parsed = json.loads(json_str)

    # Normal data should be serialized normally
    assert parsed["attributes"]["input"]["normal_data"]["key"] == "value"
    assert parsed["attributes"]["input"]["list_data"] == [1, 2, 3]

    # Row data should use fallback serializer
    assert parsed["attributes"]["input"]["row_data"]["type"] == "Row"
    assert parsed["attributes"]["input"]["nested_row"]["inner"]["type"] == "Row"


def test_input_event_type_string() -> None:
    """Test that InputEvent has the correct type string."""
    event = InputEvent(input="hello")
    assert event.type == "_input_event"
    assert event.get_type() == "_input_event"
    assert event.input == "hello"


def test_output_event_type_string() -> None:
    """Test that OutputEvent has the correct type string."""
    event = OutputEvent(output=42)
    assert event.type == "_output_event"
    assert event.get_type() == "_output_event"
    assert event.output == 42


def test_input_event_from_event() -> None:
    """Test InputEvent.from_event reconstructs correctly."""
    base = Event(type="_input_event", attributes={"input": "data"})
    reconstructed = InputEvent.from_event(base)
    assert reconstructed.input == "data"
    assert reconstructed.type == "_input_event"


def test_output_event_from_event() -> None:
    """Test OutputEvent.from_event reconstructs correctly."""
    base = Event(type="_output_event", attributes={"output": 99})
    reconstructed = OutputEvent.from_event(base)
    assert reconstructed.output == 99
    assert reconstructed.type == "_output_event"


def test_output_event_from_event_rejects_attachments() -> None:
    """Test OutputEvent.from_event rejects an invalid attached source Event."""
    base = Event(
        type="_output_event",
        attributes={"output": 99},
        attachments={"payload": "attachment"},
    )

    with pytest.raises(ValueError, match="OutputEvent cannot carry attachments"):
        OutputEvent.from_event(base)


# ── Unified Event tests ──────────────────────────────────────────────────


def test_unified_event_creation() -> None:
    """Test creating a unified event with type and attributes."""
    event = Event(
        type="MyEvent",
        attributes={"field1": "test", "field2": 42},
        attachments={"field3": "0105", "field4": 2004},
    )
    assert event.type == "MyEvent"
    assert event.attributes == {"field1": "test", "field2": 42}
    assert event.attachments == {"field3": "0105", "field4": 2004}
    assert event.get_type() == "MyEvent"


def test_event_requires_type() -> None:
    """Test that Event construction requires a type string."""
    with pytest.raises(ValidationError):
        Event(a=1)


def test_unified_event_get_attr_set_attr() -> None:
    """Test get_attr and set_attr convenience methods."""
    event = Event(type="TestEvent")
    event.set_attr("key", "value")
    assert event.get_attr("key") == "value"
    assert event.get_attr("missing") is None


def test_unified_event_get_attachment_set_attachment() -> None:
    """Test get_attachment and set_attachment convenience methods."""
    event = Event(type="TestEvent")
    event.set_attachment("key", "value")
    assert event.get_attachment("key") == "value"
    assert event.get_attachment("missing") is None


def test_unified_event_from_json() -> None:
    """Test deserializing a unified event from JSON."""
    data = {"type": "MyEvent", "attributes": {"x": 1}}
    event = Event.from_json(json.dumps(data))
    assert event.type == "MyEvent"
    assert event.attributes == {"x": 1}


def test_unified_event_from_json_missing_type() -> None:
    """Test that from_json raises ValueError when type is missing."""
    with pytest.raises(ValueError, match="type"):
        Event.from_json(json.dumps({"attributes": {}}))


def test_unified_event_serialization_roundtrip() -> None:
    """Test that unified events survive JSON serialization/deserialization."""
    original = Event(type="RoundTrip", attributes={"a": 1, "b": "two"})
    json_str = original.model_dump_json()
    parsed = json.loads(json_str)
    assert parsed["type"] == "RoundTrip"
    assert parsed["attributes"] == {"a": 1, "b": "two"}
    restored = Event.model_validate(parsed)
    assert restored.type == "RoundTrip"
    assert restored.attributes == {"a": 1, "b": "two"}


def test_unified_event_serialization_roundtrip_with_memory_ref_attachment() -> None:
    """Test that tagged memory-reference attachments retain their concrete type."""
    reference = MemoryRef.create(MemoryType.SENSORY, "memory.path")
    original = Event(type="RoundTrip", attachments={"payload": reference})

    parsed = json.loads(original.model_dump_json())
    restored = Event.model_validate(parsed)

    assert (
        parsed["attachments"]["payload"][MemoryRef.TYPE_FIELD] == MemoryRef.TYPE_VALUE
    )
    assert restored.get_attachment("payload") == reference
    assert isinstance(restored.get_attachment("payload"), MemoryRef)


def test_custom_aliases_are_used_only_when_requested() -> None:
    """Test custom field aliases are used only when explicitly requested."""
    event = _CustomAliasedEvent(
        type="CustomAliasedEvent",
        custom_value="value",
    )

    default_json = json.loads(event.model_dump_json())
    aliased_json = json.loads(event.model_dump_json(by_alias=True))

    assert default_json["custom_value"] == "value"
    assert "customValue" not in default_json
    assert aliased_json["customValue"] == "value"
    assert "custom_value" not in aliased_json


def test_event_omits_lineage_fields_from_json() -> None:
    """Test Event JSON does not contain trace relationship fields."""
    parsed = json.loads(InputEvent(input="root").model_dump_json())

    assert "upstreamEventId" not in parsed
    assert "upstreamActionName" not in parsed


def test_custom_typed_from_event_preserves_identity_and_data() -> None:
    """Test custom typed reconstruction preserves the Event occurrence."""
    event = Event(
        type=_CustomEvent.EVENT_TYPE,
        attributes={"value": "result"},
    )

    reconstructed = _CustomEvent.from_event(event)

    assert reconstructed.id == event.id
    assert reconstructed.get_attr("value") == "result"


def test_same_occurrence_reconstruction_returns_a_copy() -> None:
    """Test occurrence reconstruction does not mutate the typed draft."""
    source = Event(type=InputEvent.EVENT_TYPE, attributes={"input": "result"})
    source.set_attachment("payload", "source-value")
    draft = InputEvent(input="result")
    draft.set_attachment("payload", "draft-value")
    draft_id = draft.id

    reconstructed = draft.reconstruct_from(source)

    assert reconstructed is not draft
    assert reconstructed.id == source.id
    assert reconstructed.attachments == source.attachments
    assert reconstructed.attachments is not source.attachments
    assert draft.id == draft_id
    assert draft.id != source.id
    assert draft.get_attachment("payload") == "draft-value"


def test_unified_event_serialization_roundtrip_with_row() -> None:
    """Test that unified events with Row fields survive JSON roundtrip."""
    original = Event(
        type="RoundTrip",
        attributes={"a": 1, "row": Row({"x": 42})},
    )
    json_str = original.model_dump_json()
    parsed = json.loads(json_str)
    assert parsed["type"] == "RoundTrip"
    assert parsed["attributes"]["a"] == 1
    assert parsed["attributes"]["row"]["type"] == "Row"


def test_event_json_roundtrip_restores_nested_named_and_positional_rows() -> None:
    """Nested Rows keep their Row type, field names, and tagged values across JSON."""
    named = Row(
        id=1,
        total=Decimal("99.95"),
        created=Instant(1700000000, 123),
        address=Row(
            city="Paris",
            tax=Decimal("12.50"),
            updated=Instant(1700000001, 456),
        ),
    )
    restored_named = Event.from_json(InputEvent(input=named).model_dump_json())
    assert isinstance(restored_named, InputEvent)
    assert isinstance(restored_named.input, Row)
    assert isinstance(restored_named.input.address, Row)
    assert restored_named.input.address.city == "Paris"
    assert restored_named.input.address.tax == Decimal("12.50")
    assert restored_named.input.address.updated == Instant(1700000001, 456)
    assert restored_named.input == named
    assert Event.from_json(restored_named.model_dump_json()).input == named

    positional = Row(1, Row("Paris", Decimal("12.50"), Instant(10, 500)))
    restored_pos = Event.from_json(OutputEvent(output=positional).model_dump_json())
    assert isinstance(restored_pos, OutputEvent)
    assert isinstance(restored_pos.output[1], Row)
    assert restored_pos.output == positional


def test_event_json_roundtrip_restores_rows_nested_in_containers_and_multiple_levels() -> (
    None
):
    """Rows inside lists/dicts of a Row and multi-level nested Rows all round-trip."""
    payload = Row(
        items=[
            Row(sku="a", price=Decimal("1.25")),
            Row(sku="b", price=Decimal("2.50")),
        ],
        by_key={"main": Row(ts=Instant(1, 2))},
        deep=Row(level2=Row(level3=Row(value="ok"))),
        empty=Row(),
    )
    event = Event(type="NestedRowEvent", attributes={"payload": payload})
    restored = Event.from_json(event.model_dump_json())
    got = restored.get_attr("payload")
    assert isinstance(got, Row)
    assert all(isinstance(item, Row) for item in got.items)
    assert isinstance(got.by_key["main"], Row)
    assert isinstance(got.deep.level2.level3, Row)
    assert got.deep.level2.level3.value == "ok"
    assert isinstance(got.empty, Row)
    assert got == payload
