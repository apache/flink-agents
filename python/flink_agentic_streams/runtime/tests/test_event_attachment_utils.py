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
import uuid

import pytest

from flink_agentic_streams.api.events.event import Event, OutputEvent
from flink_agentic_streams.api.memory_object import MemoryType
from flink_agentic_streams.api.memory_reference import MemoryRef
from flink_agentic_streams.runtime.memory.event_attachment_utils import (
    EventAttachmentError,
    build_attachment_path,
    load_event_attachments,
    store_event_attachments,
)
from flink_agentic_streams.runtime.tests.local_memory_object import LocalMemoryObject


class MockRunnerContext:
    def __init__(self, memory: LocalMemoryObject) -> None:
        self._memory = memory

    @property
    def sensory_memory(self) -> LocalMemoryObject:
        return self._memory


@pytest.mark.parametrize(
    "payload", [{"value": "original"}, b"\xff\x00", None], ids=["dict", "bytes", "null"]
)
def test_attachment_round_trip(payload: object) -> None:
    sensory_memory = LocalMemoryObject(MemoryType.SENSORY, {})
    ctx = MockRunnerContext(sensory_memory)
    event = Event(type="AttachmentStep")
    event.set_attachment("payload", payload)

    store_event_attachments(event, ctx)

    reference = event.attachments["payload"]
    assert isinstance(reference, MemoryRef)
    assert reference.path == build_attachment_path(event.id, "payload")
    assert sensory_memory.is_exist(reference.path)
    assert sensory_memory.get(reference) == payload
    event.model_dump_json()

    load_event_attachments(event, ctx)
    assert event.attachments == {"payload": payload}


def test_store_rejects_non_sensory_memory_references() -> None:
    sensory_memory = LocalMemoryObject(MemoryType.SENSORY, {})
    ctx = MockRunnerContext(sensory_memory)
    event = Event(
        type="AttachmentStep",
        attachments={
            "payload": MemoryRef.create(MemoryType.SHORT_TERM, "attachment.path")
        },
    )

    with pytest.raises(EventAttachmentError) as exc_info:
        store_event_attachments(event, ctx)

    assert str(exc_info.value).startswith(
        "Event attachments must use sensory memory references:"
    )


def test_store_rejects_output_event_attachments_before_storing_them() -> None:
    sensory_memory = LocalMemoryObject(MemoryType.SENSORY, {})
    ctx = MockRunnerContext(sensory_memory)
    event = OutputEvent(output="result")
    event.set_attachment("payload", {"value": 1})

    with pytest.raises(EventAttachmentError) as exc_info:
        store_event_attachments(event, ctx)

    message = str(exc_info.value)
    assert message.startswith("Output events cannot carry attachments:")
    assert not sensory_memory.is_exist(build_attachment_path(event.id, "payload"))


def test_load_rejects_missing_event_attachment() -> None:
    sensory_memory = LocalMemoryObject(MemoryType.SENSORY, {})
    ctx = MockRunnerContext(sensory_memory)
    event = Event(
        type="AttachmentStep",
        attachments={
            "payload": MemoryRef.create(MemoryType.SENSORY, "missing.attachment")
        },
    )

    with pytest.raises(EventAttachmentError) as exc_info:
        load_event_attachments(event, ctx)

    assert str(exc_info.value).startswith(
        "Event attachment does not exist in sensory memory:"
    )


def test_build_attachment_path() -> None:
    event_id = uuid.UUID("00000000-0000-0000-0000-000000000001")

    path = build_attachment_path(event_id, "payload")

    assert (
        path
        == "__event_attachments__."
        + str(event_id)
        + ".239f59ed55e737c77147cf55ad0c1b030b6d7ee748a7426952f9b852d5a935e5"
    )
