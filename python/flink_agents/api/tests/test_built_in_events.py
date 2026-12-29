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
"""Tests for :mod:`flink_agents.api.events.built_in_events`.

Mirrors the Java ``BuiltInEvents`` / ``BuiltInEventsTest`` coverage: the
registry restores known built-in event types to their concrete subclass at the
JSON boundary, leaves user-defined types generic, and is idempotent.
"""

import importlib
import json
import pkgutil
from uuid import UUID, uuid4

import pytest

from flink_agents.api import events
from flink_agents.api.chat_message import ChatMessage, MessageRole, ToolCallBlock
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.decision_models import (
    DecisionRequest,
    DecisionResult,
    PredicateAnswer,
    PredicateQuestion,
)
from flink_agents.api.events.built_in_events import REGISTRY, restore
from flink_agents.api.events.chat_event import ChatRequestEvent, ChatResponseEvent
from flink_agents.api.events.context_retrieval_event import (
    ContextRetrievalRequestEvent,
    ContextRetrievalResponseEvent,
)
from flink_agents.api.events.decision_event import (
    DecisionRequestEvent,
    DecisionResponseEvent,
)
from flink_agents.api.events.event import Event, InputEvent, OutputEvent
from flink_agents.api.events.event_type import EventType
from flink_agents.api.events.memory_event import (
    LongTermGetEvent,
    LongTermSearchEvent,
    LongTermUpdateEvent,
    MemoryEvent,
    SensoryReadEvent,
    SensoryWriteEvent,
    ShortTermReadEvent,
    ShortTermWriteEvent,
)
from flink_agents.api.events.model_routing_event import ModelRoutingEvent
from flink_agents.api.events.run_event import AgentRunBeginEvent
from flink_agents.api.events.tool_event import ToolRequestEvent, ToolResponseEvent


def _round_trip_to_base(typed: Event) -> Event:
    """Serialize a typed event and read it back as a generic base ``Event``.

    Reproduces the cross-language shape where nested typed values (such as
    ``ChatMessage``) arrive as plain dicts.
    """
    return Event.model_validate(json.loads(typed.model_dump_json()))


def _chat_request() -> ChatRequestEvent:
    """Build the issue's headline example: a chat request with a typed message."""
    return ChatRequestEvent(
        model="test-model",
        messages=[ChatMessage.user("hello world")],
    )


def _category_fixtures() -> list[Event]:
    """One typed fixture per built-in category restored by the registry."""
    tool_call = {
        "type": "tool_call",
        "call_id": "call_aaaa",
        "name": "echo",
        "input": {"value": "ping"},
    }
    return [
        InputEvent(input="hello"),
        OutputEvent(output="world"),
        _chat_request(),
        DecisionRequestEvent(
            "decision",
            DecisionRequest(
                input="evidence",
                questions={"eligible": PredicateQuestion(instructions="Eligible?")},
            ),
        ),
        DecisionResponseEvent.success(
            uuid4(),
            DecisionResult(answers={"eligible": PredicateAnswer(probability_true=0.9)}),
        ),
        ChatResponseEvent.success(
            request_id=uuid4(),
            response=ChatResult(message=ChatMessage.assistant("hi there")),
        ),
        ToolRequestEvent(model="test-model", tool_calls=[tool_call]),
        ContextRetrievalRequestEvent(
            query="what is flink",
            vector_store="test-store",
            max_results=5,
        ),
        AgentRunBeginEvent(key="user-42", value={"user.tier": "gold"}),
        ShortTermWriteEvent(key="user-42", value={"user.tier": "gold"}),
    ]


# ── Registry completeness ────────────────────────────────────────────────


def test_registry_covers_every_builtin_event_type_constant() -> None:
    """Every Python built-in type constant is registered (drift guard)."""
    constants = {
        value
        for name, value in vars(EventType).items()
        if isinstance(value, str) and not name.startswith("_")
    }

    assert set(REGISTRY) == constants


def test_registry_covers_every_concrete_builtin_event_subclass() -> None:
    """The registry lists every concrete built-in ``Event`` subclass.

    Enumerates the real class hierarchy rather than another hand-maintained
    list, so a new built-in event added under ``flink_agents.api.events`` but
    forgotten in ``REGISTRY`` fails here instead of silently degrading to a
    generic ``Event``. It also fails if two concrete subclasses declare the same
    serialized type. ``MemoryEvent`` is excluded because its ``EVENT_TYPE`` is
    ``None``; only concrete subclasses pin a type.
    """
    # Import every module in the events package so a newly added event class is
    # defined even if built_in_events.py never referenced it.
    for module in pkgutil.iter_modules(events.__path__):
        importlib.import_module(f"{events.__name__}.{module.name}")

    def _subclasses(cls: type) -> list[type]:
        found: list[type] = []
        for subclass in cls.__subclasses__():
            found.append(subclass)
            found.extend(_subclasses(subclass))
        return found

    # Track which class claimed each type so two events serializing to the same
    # type fail here with a precise diagnostic instead of collapsing in a set.
    type_to_class: dict[str, type] = {}
    for subclass in _subclasses(Event):
        if not subclass.__module__.startswith("flink_agents.api.events"):
            continue
        event_type = getattr(subclass, "EVENT_TYPE", None)
        if event_type is None:
            continue
        previous = type_to_class.setdefault(event_type, subclass)
        assert previous is subclass, (
            f"serialized type '{event_type}' is claimed by both "
            f"{previous.__name__} and {subclass.__name__}"
        )

    assert set(type_to_class) == set(REGISTRY)


def test_registry_maps_memory_types_to_shared_base() -> None:
    """The memory observation types dispatch through ``MemoryEvent``."""
    memory_types = (
        ShortTermWriteEvent.EVENT_TYPE,
        ShortTermReadEvent.EVENT_TYPE,
        SensoryWriteEvent.EVENT_TYPE,
        SensoryReadEvent.EVENT_TYPE,
        LongTermUpdateEvent.EVENT_TYPE,
        LongTermGetEvent.EVENT_TYPE,
        LongTermSearchEvent.EVENT_TYPE,
    )

    for memory_type in memory_types:
        assert REGISTRY[memory_type] is MemoryEvent


# ── Core restoration (the issue's headline example) ──────────────────────


def test_restore_reconstructs_chat_request_with_typed_messages() -> None:
    """A degraded chat request regains its concrete type and typed messages."""
    typed = _chat_request()
    base = _round_trip_to_base(typed)

    # Pre-restore: a generic Event whose messages degraded to dicts.
    assert type(base) is Event
    assert isinstance(base.attributes["messages"][0], dict)

    restored = restore(base)

    assert type(restored) is ChatRequestEvent
    assert restored.id == typed.id
    assert restored.model == "test-model"
    assert len(restored.messages) == 1
    assert isinstance(restored.messages[0], ChatMessage)
    assert restored.messages[0].role == MessageRole.USER
    assert restored.messages[0].text == "hello world"


def test_restore_reconstructs_every_builtin_category() -> None:
    """Each built-in category is restored to its concrete subclass."""
    for original in _category_fixtures():
        base = _round_trip_to_base(original)
        assert type(base) is Event

        restored = restore(base)

        assert type(restored) is type(original)
        assert restored.type == original.type
        assert restored.id == original.id


def test_restore_dispatches_memory_subtype_to_concrete_class() -> None:
    """A generic memory-typed Event is dispatched to its concrete subclass."""
    base = Event(
        type=ShortTermWriteEvent.EVENT_TYPE,
        attributes={"key": "user-42", "value": {"user.tier": "gold"}},
    )

    restored = restore(base)

    assert type(restored) is ShortTermWriteEvent
    assert restored.key == "user-42"


# ── Fallback, idempotency, lineage ───────────────────────────────────────


def test_restore_returns_unknown_type_unchanged() -> None:
    """An unknown or user-defined type is returned as the same generic Event."""
    base = Event(type="_my_custom_event", attributes={"value": "ping"})

    restored = restore(base)

    assert restored is base
    assert type(restored) is Event
    assert restored.get_attr("value") == "ping"


def test_restore_is_idempotent_for_already_typed_events() -> None:
    """Restoring an already-typed event is a safe no-op for its concrete type."""
    typed = restore(_round_trip_to_base(_chat_request()))

    again = restore(typed)

    assert type(again) is ChatRequestEvent
    assert isinstance(again.messages[0], ChatMessage)
    assert again.id == typed.id


def test_restore_preserves_identity_and_attachments() -> None:
    """Reconstruction keeps the Event identity and attachments."""
    base = Event(type=InputEvent.EVENT_TYPE, attributes={"input": "hello"})
    base.set_attachment("payload", "attachment-value")

    restored = restore(base)

    assert type(restored) is InputEvent
    assert restored.id == base.id
    assert restored.get_attachment("payload") == "attachment-value"
    assert restored.input == "hello"


# ── Malformed built-in events fail clearly ───────────────────────────────


def test_restore_raises_for_malformed_memory_event() -> None:
    """A memory event missing its value fails with a clear message."""
    base = Event(
        type=ShortTermWriteEvent.EVENT_TYPE,
        attributes={"key": "user-42"},
    )

    with pytest.raises(
        ValueError,
        match="Malformed built-in event of type '_short_term_write_event'",
    ):
        restore(base)


def test_restore_rejects_output_event_carrying_attachments() -> None:
    """An OutputEvent with attachments is rejected at the boundary."""
    base = Event(
        type=OutputEvent.EVENT_TYPE,
        attributes={"output": "world"},
        attachments={"payload": "attachment-value"},
    )

    with pytest.raises(
        ValueError,
        match="Malformed built-in event of type '_output_event'",
    ):
        restore(base)


# ── Public boundary: Event.from_json ─────────────────────────────────────


def test_from_json_restores_builtin_type_at_the_boundary() -> None:
    """``Event.from_json`` restores a known built-in type to its subclass."""
    event = Event.from_json(_chat_request().model_dump_json())

    assert type(event) is ChatRequestEvent
    assert isinstance(event.messages[0], ChatMessage)


def test_from_json_keeps_user_defined_type_generic() -> None:
    """``Event.from_json`` leaves a user-defined type as a generic Event."""
    event = Event.from_json('{"type": "_my_custom_event", "attributes": {"k": "v"}}')

    assert type(event) is Event
    assert event.get_attr("k") == "v"


# ── Malformed built-in events are rejected at the JSON boundary ──────────


def test_from_json_rejects_chat_request_missing_required_attributes() -> None:
    """A ChatRequestEvent with empty attributes fails at the boundary."""
    with pytest.raises(
        ValueError,
        match="Malformed built-in event of type '_chat_request_event'",
    ):
        Event.from_json('{"type": "_chat_request_event", "attributes": {}}')


def test_from_json_rejects_chat_request_with_invalid_message_element() -> None:
    """messages:[1] must be rejected, not silently kept or dropped."""
    with pytest.raises(
        ValueError,
        match="Malformed built-in event of type '_chat_request_event'",
    ):
        Event.from_json(
            '{"type": "_chat_request_event", '
            '"attributes": {"model": "m", "messages": [1]}}'
        )


# ── Every registered built-in type enforces its schema at the boundary ──

_FIXED_ID = UUID("00000000-0000-0000-0000-000000000001")
_REQUEST_ID = "00000000-0000-0000-0000-000000000002"


def _memory_attrs() -> dict:
    """The ``{key, value}`` shape shared by every memory observation event."""
    return {"key": "user-42", "value": {"user.tier": "gold"}}


def _valid_attributes_by_type() -> dict:
    """Minimal schema-valid attributes for every registered built-in type.

    Each entry satisfies both its ``from_event`` schema check and the concrete
    constructor, so the positive-control test below proves the fixtures are
    genuinely valid and the unknown-attribute test fails only because of the
    injected key.
    """
    return {
        ModelRoutingEvent.EVENT_TYPE: {
            "request_id": _REQUEST_ID,
            "router": "router",
            "candidates": ["small"],
            "selected_model": "small",
            "decision_source": "strategy",
            "fallback_enabled": False,
            "metadata": {},
        },
        InputEvent.EVENT_TYPE: {"input": "hello"},
        OutputEvent.EVENT_TYPE: {"output": "world"},
        ChatRequestEvent.EVENT_TYPE: {"model": "test-model", "messages": []},
        ChatResponseEvent.EVENT_TYPE: {
            "request_id": _REQUEST_ID,
            "status": ChatResponseEvent.FAILED,
            "error": "boom",
            "retry_count": 0,
            "total_retry_wait_ms": 0,
        },
        DecisionRequestEvent.EVENT_TYPE: {
            "model": "decision",
            "request": {
                "input": "evidence",
                "questions": {
                    "eligible": {"type": "predicate", "instructions": "Eligible?"}
                },
            },
        },
        DecisionResponseEvent.EVENT_TYPE: {
            "request_id": _REQUEST_ID,
            "status": DecisionResponseEvent.FAILED,
            "error": "boom",
            "retry_count": 0,
            "total_retry_wait_ms": 0,
        },
        ToolRequestEvent.EVENT_TYPE: {"model": "test-model", "tool_calls": []},
        ToolResponseEvent.EVENT_TYPE: {"request_id": _REQUEST_ID, "responses": []},
        ContextRetrievalRequestEvent.EVENT_TYPE: {
            "query": "what is flink",
            "vector_store": "test-store",
            "max_results": 5,
        },
        ContextRetrievalResponseEvent.EVENT_TYPE: {
            "request_id": _REQUEST_ID,
            "query": "what is flink",
            "documents": [],
        },
        AgentRunBeginEvent.EVENT_TYPE: _memory_attrs(),
        ShortTermWriteEvent.EVENT_TYPE: _memory_attrs(),
        ShortTermReadEvent.EVENT_TYPE: _memory_attrs(),
        SensoryWriteEvent.EVENT_TYPE: _memory_attrs(),
        SensoryReadEvent.EVENT_TYPE: _memory_attrs(),
        LongTermGetEvent.EVENT_TYPE: _memory_attrs(),
        LongTermSearchEvent.EVENT_TYPE: _memory_attrs(),
        LongTermUpdateEvent.EVENT_TYPE: _memory_attrs(),
    }


def _event_json(type_name: str, attributes: dict) -> str:
    """Serialize a base-event JSON envelope carrying the given attributes."""
    return json.dumps(
        {"id": str(_FIXED_ID), "type": type_name, "attributes": attributes}
    )


@pytest.mark.parametrize(
    ("type_name", "field"),
    [
        (ContextRetrievalRequestEvent.EVENT_TYPE, "max_results"),
        (ChatResponseEvent.EVENT_TYPE, "retry_count"),
        (ChatResponseEvent.EVENT_TYPE, "total_retry_wait_ms"),
        (DecisionResponseEvent.EVENT_TYPE, "retry_count"),
        (DecisionResponseEvent.EVENT_TYPE, "total_retry_wait_ms"),
    ],
)
def test_from_json_requires_constructor_defaults(type_name: str, field: str) -> None:
    """Dropping one constructor-supplied field makes the payload malformed."""
    attributes = _valid_attributes_by_type()[type_name]
    del attributes[field]
    with pytest.raises(ValueError, match=type_name) as exc:
        Event.from_json(_event_json(type_name, attributes))
    assert f"Missing required attribute '{field}'" in str(exc.value.__cause__)


def test_tool_response_rejects_timestamp_on_restore() -> None:
    """Tool responses share one schema across Java and Python."""
    attributes = _valid_attributes_by_type()[ToolResponseEvent.EVENT_TYPE]
    attributes["timestamp"] = 123
    with pytest.raises(ValueError, match="Unknown attribute"):
        ToolResponseEvent.from_event(
            Event(type=ToolResponseEvent.EVENT_TYPE, attributes=attributes)
        )


def test_tool_response_rejects_the_old_per_call_maps_on_restore() -> None:
    """The three keyed maps are gone; the event holds one ordered list."""
    attributes = {
        "request_id": _REQUEST_ID,
        "responses": {},
        "success": {},
        "error": {},
    }
    with pytest.raises(ValueError, match="Unknown attribute|list"):
        ToolResponseEvent.from_event(
            Event(type=ToolResponseEvent.EVENT_TYPE, attributes=attributes)
        )


def test_valid_attributes_cover_every_registered_type() -> None:
    """Guard: every registered type has a minimal-valid fixture.

    A newly registered type without a fixture fails here rather than silently
    escaping the parameterized schema tests below.
    """
    assert set(_valid_attributes_by_type()) == set(REGISTRY)


@pytest.mark.parametrize("type_name", sorted(REGISTRY))
def test_from_json_restores_every_builtin_from_minimal_valid_attributes(
    type_name: str,
) -> None:
    """Positive control: minimal fixtures restore to a concrete subclass."""
    event = Event.from_json(
        _event_json(type_name, _valid_attributes_by_type()[type_name])
    )

    assert event.type == type_name
    assert type(event) is not Event


@pytest.mark.parametrize("type_name", sorted(REGISTRY))
def test_from_json_rejects_unknown_attribute_for_every_builtin_type(
    type_name: str,
) -> None:
    """A valid event plus one out-of-schema attribute must be rejected."""
    attributes = {
        **_valid_attributes_by_type()[type_name],
        "__unknown_attribute__": "bogus",
    }

    with pytest.raises(
        ValueError,
        match=f"Malformed built-in event of type '{type_name}'",
    ):
        Event.from_json(_event_json(type_name, attributes))


@pytest.mark.parametrize("type_name", sorted(REGISTRY))
def test_from_json_rejects_missing_required_attributes_for_every_builtin_type(
    type_name: str,
) -> None:
    """Every built-in type has a required attribute, so empty attributes fail."""
    with pytest.raises(
        ValueError,
        match=f"Malformed built-in event of type '{type_name}'",
    ):
        Event.from_json(_event_json(type_name, {}))


# ── Representative invalid field types across the distinct type checks ──


def test_from_json_rejects_chat_request_with_non_string_model() -> None:
    """A non-string ``model`` is rejected rather than coerced."""
    with pytest.raises(
        ValueError,
        match="Malformed built-in event of type '_chat_request_event'",
    ):
        Event.from_json(
            '{"type": "_chat_request_event", '
            '"attributes": {"model": 123, "messages": []}}'
        )


def test_from_json_rejects_tool_request_with_non_dict_tool_call_element() -> None:
    """A ``tool_calls`` element that is not a dict is rejected."""
    with pytest.raises(
        ValueError,
        match="Malformed built-in event of type '_tool_request_event'",
    ):
        Event.from_json(
            '{"type": "_tool_request_event", '
            '"attributes": {"model": "m", "tool_calls": [1]}}'
        )


@pytest.mark.parametrize(
    "type_name",
    [
        name
        for name, attrs in _valid_attributes_by_type().items()
        if "request_id" in attrs
    ],
)
def test_from_json_rejects_noncanonical_request_id(type_name: str) -> None:
    attributes = _valid_attributes_by_type()[type_name]
    attributes["request_id"] = "0123456789abcdef0123456789abcdef"
    with pytest.raises(ValueError, match=type_name) as raised:
        Event.from_json(_event_json(type_name, attributes))
    assert "request_id" in str(raised.value.__cause__)
    assert "canonical UUID" in str(raised.value.__cause__)


def test_direct_tool_request_round_trip_without_model() -> None:
    call = ToolCallBlock(call_id="c", name="echo", input={})
    restored = Event.from_json(ToolRequestEvent([call]).model_dump_json())
    assert restored.tool_calls == [call]
    assert restored.model is None
    assert "model" not in restored.attributes


def test_from_json_rejects_context_retrieval_request_with_non_int_max_results() -> None:
    """A non-int ``max_results`` is rejected rather than coerced."""
    with pytest.raises(
        ValueError,
        match="Malformed built-in event of type '_context_retrieval_request_event'",
    ):
        Event.from_json(
            '{"type": "_context_retrieval_request_event", '
            '"attributes": {"query": "q", "vector_store": "vs", '
            '"max_results": "many"}}'
        )


# ── Optional chat_request_id on the tool events ──────────────────────────


def _tool_event_json(type_name: str, chat_request_id: object) -> str:
    attributes: dict[str, object] = (
        {"model": "m", "tool_calls": []}
        if type_name == EventType.ToolRequestEvent
        else {"request_id": str(uuid4()), "responses": []}
    )
    attributes["chat_request_id"] = chat_request_id
    return json.dumps({"type": type_name, "attributes": attributes})


@pytest.mark.parametrize(
    "type_name", [EventType.ToolRequestEvent, EventType.ToolResponseEvent]
)
@pytest.mark.parametrize(
    "bad", ["bad", "", 5, "1-2-3-4-5", "0123456789abcdef0123456789abcdef"]
)
def test_from_json_rejects_tool_events_with_malformed_chat_request_id(
    type_name: str, bad: object
) -> None:
    """A chat_request_id that is neither a UUID nor a UUID string is rejected."""
    with pytest.raises(
        ValueError, match=f"Malformed built-in event of type '{type_name}'"
    ) as raised:
        Event.from_json(_tool_event_json(type_name, bad))
    assert "chat_request_id" in str(raised.value.__cause__)


@pytest.mark.parametrize(
    "type_name", [EventType.ToolRequestEvent, EventType.ToolResponseEvent]
)
def test_from_json_treats_a_null_chat_request_id_as_absent(type_name: str) -> None:
    event = Event.from_json(_tool_event_json(type_name, None))
    assert event.chat_request_id is None
    assert "chat_request_id" not in event.attributes


@pytest.mark.parametrize(
    ("identities", "reason"),
    [
        ([("b", "lookup"), ("b", "lookup")], "Duplicate tool call ID"),
        ([(None, "lookup")], "call_id must not be empty"),
        ([("", "lookup")], "call_id must not be empty"),
        ([(123, "lookup")], "valid string"),
        ([("b", None)], "tool_name must not be empty"),
        ([("b", "")], "tool_name must not be empty"),
    ],
)
def test_from_json_rejects_a_tool_response_without_a_valid_identity(
    identities: list[tuple[object, object]], reason: str
) -> None:
    attributes = {
        "request_id": str(uuid4()),
        "responses": [
            {"call_id": call_id, "tool_name": name} for call_id, name in identities
        ],
    }
    with pytest.raises(
        ValueError, match="Malformed built-in event of type '_tool_response_event'"
    ) as raised:
        Event.from_json(
            json.dumps({"type": EventType.ToolResponseEvent, "attributes": attributes})
        )
    assert reason in str(raised.value.__cause__)


def test_tool_events_carry_an_optional_chat_request_id_through_json() -> None:
    chat_request_id = uuid4()
    request = ToolRequestEvent(model="m", tool_calls=[])
    response = ToolResponseEvent(request_id=request.id, responses=[])
    for event in (request, response):
        assert event.chat_request_id is None
        assert "chat_request_id" not in event.attributes
        assert (
            "chat_request_id" not in json.loads(event.model_dump_json())["attributes"]
        )

    request = ToolRequestEvent(
        model="m", tool_calls=[], chat_request_id=chat_request_id
    )
    response = ToolResponseEvent(
        request_id=request.id, responses=[], chat_request_id=chat_request_id
    )
    for event in (request, response):
        restored = Event.from_json(event.model_dump_json())
        assert type(restored) is type(event)
        # A string on the wire, a UUID for the reader.
        assert json.loads(event.model_dump_json())["attributes"]["chat_request_id"] == (
            str(chat_request_id)
        )
        assert restored.chat_request_id == chat_request_id
        assert isinstance(restored.chat_request_id, UUID)
