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
"""Actions and tools for the Python YAML integration tests."""

from pydantic import BaseModel
from pyflink.datastream import KeySelector

from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole
from flink_agentic_streams.api.events.chat_event import (
    ChatRequestEvent,
    ChatResponseEvent,
)
from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.runner_context import RunnerContext


class YamlChatInput(BaseModel):
    """Input record: a question routed to a chat model."""

    id: int
    text: str


class YamlChatOutput(BaseModel):
    """Output record: the chat model's textual answer."""

    id: int
    answer: str


class YamlChatKeySelector(KeySelector):
    """Partition both input and output records by id."""

    def get_key(self, value: "YamlChatInput | YamlChatOutput") -> int:
        """Use the record id as the partition key."""
        return value.id


def query_order(order_id: str, tenant_id: str) -> str:
    """Query an order in the injected tenant.

    Parameters
    ----------
    order_id : str
        The order id requested by the model.
    tenant_id : str
        The tenant id injected by runtime.

    Returns:
    -------
    str:
        The tenant-scoped order identifier.
    """
    return f"yaml-checked:{tenant_id}:{order_id}"


def process_input(event: Event, ctx: RunnerContext) -> None:
    """Only inventory requests have access to the stock tool."""
    data = YamlChatInput.model_validate(InputEvent.from_event(event).input)
    model = "inventory_chat_model" if "SKU" in data.text else "plain_chat_model"
    _request(ctx, data.id, model, data.text)


def chat_request(event: Event, ctx: RunnerContext) -> None:
    """Send the customer request to the first agent's model."""
    data = YamlChatInput.model_validate(InputEvent.from_event(event).input)
    _request(ctx, data.id, "chat_model", data.text)


def format_request(event: Event, ctx: RunnerContext) -> None:
    """Format the order number extracted by the first agent."""
    data = YamlChatOutput.model_validate(InputEvent.from_event(event).input)
    prompt = (
        f"Prefix the order number {data.answer} with ORD-. "
        "Reply with the prefixed number only."
    )
    _request(ctx, data.id, "chat_model", prompt)


def _request(ctx: RunnerContext, input_id: int, model: str, text: str) -> None:
    ctx.short_term_memory.set("input_id", input_id)
    ctx.send_event(
        ChatRequestEvent(
            model=model,
            messages=[ChatMessage.of(MessageRole.USER, text)],
        )
    )


def process_chat_response(event: Event, ctx: RunnerContext) -> None:
    """Emit the model's text response, tagged with the original input id."""
    chat_response = ChatResponseEvent.from_event(event)
    response = chat_response.response
    if not response or not response.text:
        return
    input_id = ctx.short_term_memory.get("input_id")
    ctx.send_event(
        OutputEvent(output=YamlChatOutput(id=input_id, answer=response.text))
    )
