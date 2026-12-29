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
from typing import TYPE_CHECKING, Any, cast

from pyflink.datastream import KeySelector

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.decorators import (
    action,
    chat_model_setup,
    prompt,
    tool,
)
from flink_agentic_streams.api.events.chat_event import ChatRequestEvent
from flink_agentic_streams.api.events.event import Event, OutputEvent
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceName
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.examples.quickstart.agents.custom_types_and_resources import (
    ProductReviewAnalysisRes,
    notify_shipping_manager,
    review_analysis_prompt,
)

if TYPE_CHECKING:
    from flink_agentic_streams.api.events.chat_event import ChatResponseEvent
    from flink_agentic_streams.api.events.event import InputEvent


class TableKeySelector(KeySelector):
    """KeySelector for extracting the product id from a Table Row."""

    def get_key(self, value: Any) -> str:
        """Extract the product id from a Table Row or mapping.

        Parameters
        ----------
        value : Any
            The input value, with an 'id' field.

        Returns:
        -------
        str
            The id value as the key.
        """
        if isinstance(value, dict):
            return str(value["id"])
        # Fallback for other types (e.g., Row)
        return str(value["id"]) if hasattr(value, "__getitem__") else str(value.id)


class TableReviewAnalysisAgent(Agent):
    """An agent that analyzes product reviews from Flink Table input.

    This agent is designed to work with Flink Table API. It receives input as
    a pyflink.common.Row (when using from_table()) and produces analysis results
    including satisfaction score and reasons for dissatisfaction.

    The main difference from ReviewAnalysisAgent is that this agent handles
    Row input instead of Pydantic objects.
    """

    @prompt
    @staticmethod
    def review_analysis_prompt() -> Prompt:
        """Prompt for review analysis."""
        return review_analysis_prompt

    @tool
    @staticmethod
    def notify_shipping_manager(id: str, review: str) -> None:
        """Notify the shipping manager when product received a negative review due to
        shipping damage.

        Parameters
        ----------
        id : str
            The id of the product that received a negative review due to shipping damage
        review: str
            The negative review content
        """
        notify_shipping_manager(id=id, review=review)

    @chat_model_setup
    @staticmethod
    def review_analysis_model() -> ResourceDescriptor:
        """ChatModel which focus on review analysis."""
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OLLAMA_SETUP,
            connection="ollama_server",
            model="qwen3:8b",
            prompt="review_analysis_prompt",
            tools=["notify_shipping_manager"],
            extract_reasoning=True,
        )

    @action(EventType.InputEvent)
    @staticmethod
    def process_input(event: Event, ctx: RunnerContext) -> None:
        """Process input event from Table data (Row format).

        When using from_table(), the input is a Row with fields matching
        the table column names. Use row.as_dict() if a dictionary is needed.
        """
        input_row = cast("InputEvent", event).input
        product_id = str(input_row["id"])
        review_text = str(input_row["review"])

        ctx.short_term_memory.set("id", product_id)

        content = f"""
            "id": {product_id},
            "review": {review_text}
        """
        msg = ChatMessage.user("")
        ctx.send_event(
            ChatRequestEvent(
                model="review_analysis_model",
                messages=[msg],
                prompt_args={"input": content},
            )
        )

    @action(EventType.ChatResponseEvent)
    @staticmethod
    def process_chat_response(event: Event, ctx: RunnerContext) -> None:
        """Process chat response event and send output event."""
        chat_response = cast("ChatResponseEvent", event)
        # Fail fast on a malformed LLM response: a parse error here propagates
        # and fails the agent, so a dropped input is surfaced instead of
        # silently lost. In production, choose the handling that fits your
        # pipeline: raise to fail the input (as below), emit an OutputEvent
        # carrying an error sentinel, or send a custom error event so
        # downstream operators can detect the failure.
        json_content = json.loads(chat_response.response.text)
        ctx.send_event(
            OutputEvent(
                output=ProductReviewAnalysisRes(
                    id=ctx.short_term_memory.get("id"),
                    score=json_content["score"],
                    reasons=json_content["reasons"],
                )
            )
        )
