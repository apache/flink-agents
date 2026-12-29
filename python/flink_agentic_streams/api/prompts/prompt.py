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
from abc import ABC, abstractmethod
from typing import Annotated, List, Mapping, Sequence

from pydantic import Field
from typing_extensions import override

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    ContentBlock,
    DataContentBlock,
    MessageRole,
    TextBlock,
    ToolResultBlock,
)
from flink_agentic_streams.api.prompts.utils import format_string
from flink_agentic_streams.api.resource import ResourceType, SerializableResource
from flink_agentic_streams.api.stability import stable


@stable(since=V1_0_0)
class Prompt(SerializableResource, ABC):
    """Base prompt abstract."""

    @staticmethod
    def from_messages(messages: Sequence[ChatMessage]) -> "Prompt":
        """Create a prompt from a non-empty sequence of chat messages."""
        return LocalPrompt(template=messages)

    @staticmethod
    def from_text(text: str) -> "Prompt":
        """Create prompt from text string."""
        return LocalPrompt(template=text)

    @abstractmethod
    def format_string(self, **kwargs: str) -> str:
        """Generate text string from template with additional arguments."""

    @abstractmethod
    def format_messages(
        self,
        role: MessageRole = MessageRole.SYSTEM,
        variables: Mapping[str, str] | None = None,
    ) -> List[ChatMessage]:
        """Generate list of ChatMessage from template with template variables.

        Parameters
        ----------
        role : MessageRole
            The role of the message built from a text template. A message-list
            template keeps the role of each message.
        variables : Mapping[str, str] | None
            The template variables, keyed by name.
        """

    @classmethod
    @override
    def resource_type(cls) -> ResourceType:
        """Get the resource type."""
        return ResourceType.PROMPT


@stable(since=V1_0_0)
class LocalPrompt(Prompt):
    """Prompt for a language model.

    Attributes:
    ----------
    template : Union[Sequence[ChatMessage], str]
        A text template or a non-empty sequence of chat messages.
    """

    template: Annotated[Sequence[ChatMessage], Field(min_length=1)] | str

    def format_string(self, **kwargs: str) -> str:
        """Generate text string from template with input arguments."""
        if isinstance(self.template, str):
            return format_string(self.template, **kwargs)
        else:
            msgs = []
            for m in self.template:
                text = m.blocks[0].text if m.role == MessageRole.TOOL else m.text
                msg = f"{m.role.value}: {format_string(text, **kwargs)}"
                msgs.append(msg)
            return "\n".join(msgs)

    def format_messages(
        self,
        role: MessageRole = MessageRole.SYSTEM,
        variables: Mapping[str, str] | None = None,
    ) -> List[ChatMessage]:
        """Generate list of ChatMessage from template with template variables."""
        kwargs = dict(variables) if variables else {}
        if isinstance(self.template, str):
            return [ChatMessage.of(role, format_string(self.template, **kwargs))]
        else:
            msgs = []
            for m in self.template:
                msg = m.with_blocks([self._format_block(b, **kwargs) for b in m.blocks])
                msgs.append(msg)
            return msgs

    @staticmethod
    def _format_data_block(
        block: DataContentBlock, /, **kwargs: str
    ) -> DataContentBlock:
        """Substitute template text and preserve media as-is."""
        if isinstance(block, TextBlock):
            return TextBlock(
                text=format_string(block.text, **kwargs), metadata=block.metadata
            )
        return block

    @classmethod
    def _format_block(cls, block: ContentBlock, /, **kwargs: str) -> ContentBlock:
        """Format text, including tool result text, without changing other fields."""
        if isinstance(block, TextBlock):
            return cls._format_data_block(block, **kwargs)
        if isinstance(block, ToolResultBlock):
            return ToolResultBlock(
                call_id=block.call_id,
                blocks=[cls._format_data_block(b, **kwargs) for b in block.blocks],
                is_error=block.is_error,
                metadata=block.metadata,
            )
        return block
