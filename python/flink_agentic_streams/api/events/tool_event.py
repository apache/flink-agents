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
from typing import Annotated, Any, ClassVar, Dict, List, Tuple

try:
    from typing import override
except ImportError:
    from typing_extensions import override
from uuid import UUID

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.chat_message import ToolCallBlock
from flink_agentic_streams.api.events.event import (
    BuiltInAttribute,
    Event,
    copy_user_context,
)
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.stability import (
    Experimental,
    Internal,
    experimental,
    stable,
)
from flink_agentic_streams.api.tools.tool_response import ToolResponse


@stable(since=V1_0_0)
class ToolRequestEvent(Event):
    """Event representing a tool call request.

    Attributes:
    ----------
    tool_calls : List[ToolCallBlock]
        Tool calls to execute in a batch.
    model: str | None
        Restrict calls to this model's tools. Omit for direct tool invocation.
    user_context : dict[str, Any] | None
        Application-defined data propagated to the matching response. Not added
        to tool-call arguments. Omitted when unset.
    chat_request_id : UUID | None
        ID of the ChatRequestEvent whose tool loop issued this request. Set by the
        framework. Omitted when an application sent the request directly.
    """

    EVENT_TYPE: ClassVar[str] = EventType.ToolRequestEvent

    _ATTRIBUTE_SCHEMA: ClassVar[Tuple[BuiltInAttribute, ...]] = (
        BuiltInAttribute.optional("model", str),
        BuiltInAttribute.required_list(
            "tool_calls", "a tool call", (dict, ToolCallBlock)
        ),
        BuiltInAttribute.optional("user_context", dict),
        BuiltInAttribute.optional_uuid("chat_request_id"),
    )

    def __init__(
        self,
        tool_calls: List[ToolCallBlock],
        model: str | None = None,
        user_context: Annotated[
            dict[str, Any] | None, Experimental(since=V1_0_0)
        ] = None,
        chat_request_id: Annotated[UUID | None, Internal()] = None,
    ) -> None:
        """Create a ToolRequestEvent."""
        tool_calls = [ToolCallBlock.model_validate(c) for c in tool_calls]
        if len({c.call_id for c in tool_calls}) != len(tool_calls):
            msg = "Duplicate tool call ID in one request"
            raise ValueError(msg)
        attributes: Dict[str, Any] = {}
        if model is not None:
            attributes["model"] = model
        attributes["tool_calls"] = tool_calls
        if user_context is not None:
            attributes["user_context"] = copy_user_context(user_context)
        if chat_request_id is not None:
            attributes["chat_request_id"] = chat_request_id
        super().__init__(
            type=ToolRequestEvent.EVENT_TYPE,
            attributes=attributes,
        )

    @classmethod
    @override
    def from_event(cls, event: Event) -> "ToolRequestEvent":
        cls._validate_attribute_schema(
            cls.EVENT_TYPE, event.attributes, cls._ATTRIBUTE_SCHEMA
        )
        result = ToolRequestEvent(
            tool_calls=event.attributes["tool_calls"],
            model=event.attributes.get("model"),
            user_context=event.attributes.get("user_context"),
            chat_request_id=event.attributes.get("chat_request_id"),
        )
        return result.reconstruct_from(event)

    @property
    def model(self) -> str | None:
        """Return the model name."""
        return self.get_attr("model")

    @property
    def tool_calls(self) -> List[ToolCallBlock]:
        """Return the list of tool calls."""
        return self.get_attr("tool_calls")

    @property
    @experimental(since=V1_0_0)
    def user_context(self) -> dict[str, Any] | None:
        """Return application-defined data to propagate to the response, if set."""
        return self.get_attr("user_context")

    @property
    @experimental(since=V1_0_0)
    def chat_request_id(self) -> UUID | None:
        """Return the ID of the chat request whose tool loop issued this request.

        None when an application sent the request directly.
        """
        val = self.get_attr("chat_request_id")
        return UUID(val) if isinstance(val, str) else val


@stable(since=V1_0_0)
class ToolResponseEvent(Event):
    """Event representing a result from tool call.

    Attributes:
    ----------
    request_id : UUID
        The id of the request event.
    responses : List[ToolResponse]
        One response per requested call, in request order, including calls that
        failed before the tool ran. Each carries a non-empty tool name and a
        non-empty call ID that is unique within the event.
    user_context : dict[str, Any] | None
        Application-defined data from the originating request. Omitted when unset.
    chat_request_id : UUID | None
        ID of the ChatRequestEvent whose tool loop issued the originating request.
        Set by the framework. Omitted when an application sent the request directly.
    """

    EVENT_TYPE: ClassVar[str] = EventType.ToolResponseEvent

    _ATTRIBUTE_SCHEMA: ClassVar[Tuple[BuiltInAttribute, ...]] = (
        BuiltInAttribute.required_uuid("request_id"),
        BuiltInAttribute.required_list(
            "responses", "a tool response", (dict, ToolResponse)
        ),
        BuiltInAttribute.optional("user_context", dict),
        BuiltInAttribute.optional_uuid("chat_request_id"),
    )

    def __init__(
        self,
        request_id: UUID,
        responses: List[ToolResponse],
        user_context: Annotated[
            dict[str, Any] | None, Experimental(since=V1_0_0)
        ] = None,
        chat_request_id: Annotated[UUID | None, Internal()] = None,
    ) -> None:
        """Create a ToolResponseEvent."""
        responses = [ToolResponse.model_validate(r) for r in responses]
        if not all(r.call_id for r in responses):
            msg = "Tool response call_id must not be empty"
            raise ValueError(msg)
        if not all(r.tool_name for r in responses):
            msg = "Tool response tool_name must not be empty"
            raise ValueError(msg)
        if len({r.call_id for r in responses}) != len(responses):
            msg = "Duplicate tool call ID in one response event"
            raise ValueError(msg)
        attributes: Dict[str, Any] = {
            "request_id": request_id,
            "responses": responses,
        }
        if user_context is not None:
            attributes["user_context"] = copy_user_context(user_context)
        if chat_request_id is not None:
            attributes["chat_request_id"] = chat_request_id
        super().__init__(
            type=ToolResponseEvent.EVENT_TYPE,
            attributes=attributes,
        )

    @classmethod
    @override
    def from_event(cls, event: Event) -> "ToolResponseEvent":
        cls._validate_attribute_schema(
            cls.EVENT_TYPE, event.attributes, cls._ATTRIBUTE_SCHEMA
        )
        result = ToolResponseEvent(
            request_id=event.attributes["request_id"],
            responses=event.attributes["responses"],
            user_context=event.attributes.get("user_context"),
            chat_request_id=event.attributes.get("chat_request_id"),
        )
        return result.reconstruct_from(event)

    @property
    def request_id(self) -> UUID:
        """Return the request event ID."""
        val = self.get_attr("request_id")
        return UUID(val) if isinstance(val, str) else val

    @property
    def responses(self) -> List[ToolResponse]:
        """Return one response per requested call, in request order."""
        return self.get_attr("responses")

    @property
    @experimental(since=V1_0_0)
    def user_context(self) -> dict[str, Any] | None:
        """Return the originating request's application-defined data, if set."""
        return self.get_attr("user_context")

    @property
    @experimental(since=V1_0_0)
    def chat_request_id(self) -> UUID | None:
        """Return the ID of the chat request whose tool loop issued the request.

        None when an application sent the originating request directly.
        """
        val = self.get_attr("chat_request_id")
        return UUID(val) if isinstance(val, str) else val
