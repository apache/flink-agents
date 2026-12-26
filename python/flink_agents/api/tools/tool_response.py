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
from typing import Annotated, Any

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    model_serializer,
    model_validator,
)
from typing_extensions import Self

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import DataContentBlock, TextBlock, ToolResultBlock
from flink_agents.api.stability import Experimental, internal, stable


@stable(since=V1_0_0)
class ToolResponse(BaseModel):
    """Represents the result and status of one Python tool execution.

    Ordinary tool return values become successful text results. Strings are used
    directly; other values use JSON when possible, falling back to their string
    representation. Return ``ToolResponse.error(...)`` when the tool operation
    itself failed.

    Attributes:
    ----------
    call_id : str | None
        ID of the tool call. Set by the framework on the responses of a
        ``ToolResponseEvent``, and None before that, including inside tools and
        tool hooks.
    tool_name : str | None
        Requested tool name. Set by the framework together with ``call_id``.
    blocks : tuple[DataContentBlock, ...]
        Ordered text and media sent to the model, whether the call succeeded or
        failed. Media requires provider/model support.
    metadata : dict[str, Any]
        Application data, which is not copied into chat messages.
    error_message : str | None
        Diagnostic for the application. The call failed exactly when it is set. It
        is never added to what the model receives, so a failed response requires at
        least one block.
    """

    model_config = ConfigDict(frozen=True, extra="forbid")
    call_id: Annotated[str | None, Experimental(since=V1_0_0)] = None
    tool_name: str | None = None
    blocks: tuple[DataContentBlock, ...] = ()
    metadata: dict[str, Any] = Field(default_factory=dict)
    error_message: str | None = None

    @model_validator(mode="before")
    @classmethod
    @internal
    def from_wire(cls, value: Any) -> Any:
        """Read the wire name of ``error_message``, shared with Java.

        A payload with both names is left unchanged, so that it is rejected.
        """
        if (
            isinstance(value, dict)
            and "error" in value
            and "error_message" not in value
        ):
            value = dict(value)
            value["error_message"] = value.pop("error")
        return value

    @model_validator(mode="after")
    def _require_blocks_for_error(self) -> Self:
        if self.is_error() and not self.blocks:
            msg = (
                "A failed ToolResponse requires at least one content block for the "
                "model. Use ToolResponse.error(...) or supply blocks."
            )
            raise ValueError(msg)
        return self

    @model_serializer
    @internal
    def to_wire(self) -> dict:
        """Serialize using the field names shared with Java."""
        return {
            "call_id": self.call_id,
            "tool_name": self.tool_name,
            "blocks": self.blocks,
            "metadata": self.metadata,
            "error": self.error_message,
        }

    @internal
    def to_result_block(self) -> ToolResultBlock:
        """Project the model-facing content, leaving out metadata and the diagnostic."""
        return ToolResultBlock(
            call_id=self.call_id, blocks=self.blocks, is_error=self.is_error()
        )

    def get_text(self) -> str:
        """Concatenate text blocks in order, excluding media and metadata."""
        return "".join(b.text for b in self.blocks if isinstance(b, TextBlock))

    @classmethod
    def success(
        cls, blocks: tuple[DataContentBlock, ...] | list[DataContentBlock]
    ) -> "ToolResponse":
        """Create a successful response with ordered text and media blocks."""
        return cls(blocks=blocks)

    @classmethod
    def text(cls, text: str) -> "ToolResponse":
        """Create a successful response containing one text block."""
        return cls.success([TextBlock(text=text)])

    @classmethod
    def error(cls, error: str) -> "ToolResponse":
        """Create a failed response.

        The message is both the model-facing text and the diagnostic. Construct
        ``ToolResponse(blocks=..., error_message=...)`` to show the model something
        else.
        """
        if error is None:
            msg = "error cannot be None"
            raise ValueError(msg)
        return cls(blocks=[TextBlock(text=error)], error_message=error)

    def is_success(self) -> bool:
        """Return whether the tool operation succeeded."""
        return self.error_message is None

    def is_error(self) -> bool:
        """Return whether the tool operation failed."""
        return not self.is_success()

    def __str__(self) -> str:
        return self.get_text() if self.is_success() else str(self.error_message)
