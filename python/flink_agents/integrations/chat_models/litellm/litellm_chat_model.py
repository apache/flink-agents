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
from copy import deepcopy
from typing import TYPE_CHECKING, Any, Sequence

from pydantic import Field, JsonValue, PrivateAttr, field_validator
from typing_extensions import override

from flink_agents.api.agents.types import OutputSchema
from flink_agents.api.chat_message import ChatMessage, UnsupportedContentBlockError
from flink_agents.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
)
from flink_agents.api.chat_result import ChatResult, TokenUsage
from flink_agents.api.stability import experimental
from flink_agents.api.tools.tool import Tool
from flink_agents.integrations.chat_models.openai.openai_utils import (
    convert_to_openai_messages,
)

if TYPE_CHECKING:
    from litellm import Router


@experimental(in_progress=True)
class LiteLLMRouterChatModelConnection(BaseChatModelConnection):
    """Route text requests through a worker-local LiteLLM Router.

    Each model_list entry declares a deployment. Deployments with the same
    model_name serve the same logical group.
    """

    model_list: list[dict[str, JsonValue]] = Field(min_length=1)
    _router: "Router | None" = PrivateAttr(default=None)

    @override
    def open(self) -> None:
        """Create the shared Router when the runtime opens this connection."""
        if self._router is not None:
            return
        try:
            from litellm import Router
        except ModuleNotFoundError as exc:
            if exc.name != "litellm":
                raise
            msg = "Install flink-agents[litellm] to use the LiteLLM Router."
            raise ImportError(msg) from exc

        # The SDK can normalize deployment settings in place.
        self._router = Router(model_list=deepcopy(self.model_list), num_retries=0)

    @override
    def close(self) -> None:
        """Remove callback registrations and prevent further use until reopened."""
        router, self._router = self._router, None
        if router is not None:
            router.retire()

    @override
    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: list[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Send a non-streaming text request to the selected model group."""
        self._reject_unsupported_output_schema(output_schema)
        router = self._router
        if router is None:
            msg = "Open the LiteLLM Router connection before calling chat()."
            raise RuntimeError(msg)
        if tools or kwargs.get("stream"):
            msg = "LiteLLM text chat does not support tools or streaming."
            raise NotImplementedError(msg)
        UnsupportedContentBlockError.reject_media("LiteLLM", messages)
        response = router.completion(
            messages=convert_to_openai_messages(messages), **kwargs
        )
        choice = response.choices[0]
        if choice.message.tool_calls or not isinstance(choice.message.content, str):
            msg = "Expected a LiteLLM text response."
            raise ValueError(msg)
        usage = getattr(response, "usage", None)
        return ChatResult(
            message=ChatMessage.assistant(choice.message.content),
            model=response.model,
            response_id=response.id,
            finish_reason=choice.finish_reason,
            usage=TokenUsage(
                prompt_tokens=usage.prompt_tokens,
                completion_tokens=usage.completion_tokens,
            )
            if usage is not None
            else None,
        )


@experimental(in_progress=True)
class LiteLLMRouterChatModelSetup(BaseChatModelSetup):
    """Select a LiteLLM model group and its generation parameters."""

    additional_kwargs: dict[str, JsonValue] = Field(default_factory=dict)

    @field_validator("additional_kwargs")
    @classmethod
    def _validate_parameters(cls, value: dict[str, JsonValue]) -> dict[str, JsonValue]:
        reserved = value.keys() & {"model", "messages", "tools", "output_schema"}
        if reserved:
            msg = (
                f"Reserved LiteLLM parameters in additional_kwargs: {sorted(reserved)}"
            )
            raise ValueError(msg)
        return value

    @property
    @override
    def model_kwargs(self) -> dict[str, Any]:
        """Return a fresh parameter map for each call."""
        return {"model": self.model, **self.additional_kwargs}
