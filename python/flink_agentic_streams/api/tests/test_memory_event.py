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
import pytest

from flink_agentic_streams.api.configuration import ConfigOption
from flink_agentic_streams.api.core_options import MemoryEventOptions
from flink_agentic_streams.api.events.event import Event
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.events.memory_event import (
    LongTermGetEvent,
    LongTermSearchEvent,
    LongTermUpdateEvent,
    MemoryEvent,
    SensoryReadEvent,
    SensoryWriteEvent,
    ShortTermReadEvent,
    ShortTermWriteEvent,
)
from flink_agentic_streams.api.memory.short_term_memory import ShortTermMemoryOptions


def test_subclasses_pin_types_match_java() -> None:
    assert ShortTermWriteEvent.EVENT_TYPE == "_short_term_write_event"
    assert ShortTermReadEvent.EVENT_TYPE == "_short_term_read_event"
    assert SensoryWriteEvent.EVENT_TYPE == "_sensory_write_event"
    assert SensoryReadEvent.EVENT_TYPE == "_sensory_read_event"
    assert LongTermUpdateEvent.EVENT_TYPE == "_long_term_update_event"
    assert LongTermGetEvent.EVENT_TYPE == "_long_term_get_event"
    assert LongTermSearchEvent.EVENT_TYPE == "_long_term_search_event"

    assert ShortTermWriteEvent(key="k", value={}).type == "_short_term_write_event"
    assert LongTermSearchEvent(key="k", value={}).type == "_long_term_search_event"


def test_is_memory_type() -> None:
    assert MemoryEvent.is_memory_type("_short_term_write_event")
    assert not MemoryEvent.is_memory_type("_input_event")
    assert not MemoryEvent.is_memory_type(None)


def test_event_type_aggregate() -> None:
    assert EventType.ShortTermWriteEvent == ShortTermWriteEvent.EVENT_TYPE
    assert EventType.LongTermSearchEvent == LongTermSearchEvent.EVENT_TYPE


def test_key_value_in_attributes() -> None:
    e = ShortTermWriteEvent(key="user-42", value={"user.tier": "gold"})
    assert e.attributes["key"] == "user-42"
    assert e.attributes["value"] == {"user.tier": "gold"}
    assert e.key == "user-42"
    assert e.value["user.tier"] == "gold"


def test_values_are_normalized_and_deep_copied() -> None:
    original = {"nested": {"value": 1}, "bytes": b"\x01\x02\x03"}
    event = ShortTermWriteEvent(key="k", value=original)

    original["nested"]["value"] = 2
    assert event.value == {"nested": {"value": 1}, "bytes": "AQID"}


@pytest.mark.parametrize("value", [float("nan"), float("inf"), float("-inf")])
def test_non_finite_values_are_rejected(value: float) -> None:
    with pytest.raises(ValueError, match="JSON serializable"):
        ShortTermWriteEvent(key="k", value={"bad": value})


def test_base_class_is_abstract() -> None:
    with pytest.raises(TypeError, match="abstract"):
        MemoryEvent(key="k", value={})


def test_from_event_rejects_non_memory_type() -> None:
    generic = Event(type="_input_event", attributes={"key": "k", "value": {}})
    with pytest.raises(ValueError, match="Not a memory event type"):
        MemoryEvent.from_event(generic)


def test_from_event_dispatches_to_subclass() -> None:
    generic = Event(
        type=LongTermGetEvent.EVENT_TYPE,
        attributes={"key": "k", "value": {"s.m1": "v"}},
    )
    typed = MemoryEvent.from_event(generic)
    assert isinstance(typed, LongTermGetEvent)
    assert typed.id == generic.id
    assert typed.value == {"s.m1": "v"}


def test_constructors_reject_incomplete_attributes() -> None:
    # The constructor enforces the native Python type contract (TypeError).
    with pytest.raises(TypeError, match="key"):
        ShortTermWriteEvent(key=None, value={})  # type: ignore[arg-type]
    with pytest.raises(TypeError, match="value"):
        ShortTermWriteEvent(key="k", value=None)  # type: ignore[arg-type]

    # from_event enforces the cross-language schema contract at the JSON
    # boundary: a missing required attribute raises ValueError, matching Java's
    # IllegalArgumentException from MemoryEvent.fromEvent.
    generic = Event(type=ShortTermWriteEvent.EVENT_TYPE, attributes={"key": "k"})
    with pytest.raises(ValueError, match="value"):
        MemoryEvent.from_event(generic)


def test_long_term_search_typed_results() -> None:
    e = LongTermSearchEvent(
        key="user-42",
        value={
            "policies": {
                "refund policy": [
                    {"id": "p_01", "value": "7-day refund", "score": 0.92},
                    {
                        "id": "p_02",
                        "value": "no custom refunds",
                        "score": 0.81,
                    },
                ]
            }
        },
    )
    assert len(e.results["policies"]["refund policy"]) == 2
    assert e.results["policies"]["refund policy"][0]["id"] == "p_01"


def test_long_term_update_carries_explicit_cleared_sets() -> None:
    event = LongTermUpdateEvent(
        key="k", value={"prefs": {"m2": "new"}}, cleared_sets=["prefs"]
    )
    restored = MemoryEvent.from_event(event)
    assert isinstance(restored, LongTermUpdateEvent)
    assert restored.cleared_sets == ["prefs"]


@pytest.mark.parametrize(
    "invalid_cleared_sets",
    ["prefs", ("prefs",), {"prefs"}, {"prefs": True}, 1],
)
def test_long_term_update_requires_cleared_sets_list(
    invalid_cleared_sets: object,
) -> None:
    with pytest.raises(TypeError, match="must be a list"):
        LongTermUpdateEvent(
            key="k",
            value={},
            cleared_sets=invalid_cleared_sets,  # type: ignore[arg-type]
        )


def test_long_term_update_allows_none_but_rejects_non_string_list_items() -> None:
    assert LongTermUpdateEvent(key="k", value={}, cleared_sets=None).cleared_sets == []
    with pytest.raises(TypeError, match="only strings"):
        LongTermUpdateEvent(
            key="k",
            value={},
            cleared_sets=["prefs", 1],  # type: ignore[list-item]
        )


def test_from_event_rejects_string_cleared_sets() -> None:
    generic = Event(
        type=LongTermUpdateEvent.EVENT_TYPE,
        attributes={"key": "k", "value": {}, "cleared_sets": "prefs"},
    )

    with pytest.raises(TypeError, match="must be a list"):
        MemoryEvent.from_event(generic)


def test_config_option_keys_match_java() -> None:
    # (option, expected key, expected default) for all memory options. These keys
    # and defaults are the cross-language contract shared with Java
    # MemoryEventOptions; every one must be asserted so a Python-side typo or
    # drift on any sub-key is caught, not just the master switch.
    expected = [
        (MemoryEventOptions.MEMORY_GENERATE_EVENT, "memory.generate-event", None),
        (
            MemoryEventOptions.SHORT_TERM_WRITE,
            "memory.generate-event.short-term-write",
            None,
        ),
        (
            MemoryEventOptions.SHORT_TERM_READ,
            "memory.generate-event.short-term-read",
            None,
        ),
        (
            MemoryEventOptions.SENSORY_WRITE,
            "memory.generate-event.sensory-write",
            None,
        ),
        (
            MemoryEventOptions.SENSORY_READ,
            "memory.generate-event.sensory-read",
            None,
        ),
        (
            MemoryEventOptions.LONG_TERM_UPDATE,
            "memory.generate-event.long-term-update",
            None,
        ),
        (
            MemoryEventOptions.LONG_TERM_GET,
            "memory.generate-event.long-term-get",
            None,
        ),
        (
            MemoryEventOptions.LONG_TERM_SEARCH,
            "memory.generate-event.long-term-search",
            None,
        ),
    ]
    for option, key, default in expected:
        assert isinstance(option, ConfigOption)
        assert option.get_key() == key
        assert option.get_default_value() is default

    assert ShortTermMemoryOptions.SNAPSHOT_ON_RUN_START.get_key() == (
        "short-term-memory.snapshot-on-run-start"
    )
    assert ShortTermMemoryOptions.SNAPSHOT_ON_RUN_START.get_default_value() is False
