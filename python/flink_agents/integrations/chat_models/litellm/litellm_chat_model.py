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
from importlib import import_module
from inspect import iscoroutinefunction
from typing import TYPE_CHECKING, Any, Mapping, Sequence

from openai.types.chat import ChatCompletionMessage
from pydantic import Field, JsonValue, PrivateAttr, field_validator, model_validator
from typing_extensions import override

from flink_agents.api.agents.types import (
    OutputSchema,
    native_output_model,
    render_output_schema,
)
from flink_agents.api.chat_message import ChatMessage, UnsupportedContentBlockError
from flink_agents.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
    NativeStructuredOutputSupport,
)
from flink_agents.api.chat_result import ChatResult, TokenUsage
from flink_agents.api.stability import experimental
from flink_agents.api.tools.tool import Tool
from flink_agents.integrations.chat_models.chat_model_utils import to_openai_tool
from flink_agents.integrations.chat_models.openai.openai_utils import (
    convert_from_openai_message,
    convert_to_openai_messages,
)

if TYPE_CHECKING:
    from litellm import Router


_SYNC_STRATEGIES = frozenset(
    {
        "simple-shuffle",
        "least-busy",
        "latency-based-routing",
        "usage-based-routing",
    }
)


@experimental(in_progress=True)
class LiteLLMRouterChatModelConnection(BaseChatModelConnection):
    """Route text requests through a worker-local LiteLLM Router.

    Each model_list entry declares a deployment. Deployments with the same
    model_name serve the same logical group. Supply Router constructor options
    in router_kwargs. SDK retries default to zero. A custom strategy receives
    the live router and custom_strategy_args as keyword arguments at open time.
    """

    model_list: list[dict[str, JsonValue]] = Field(min_length=1)
    router_kwargs: dict[str, JsonValue] = Field(default_factory=dict)
    custom_strategy_class: str | None = None
    custom_strategy_args: dict[str, JsonValue] = Field(default_factory=dict)
    _router: "Router | None" = PrivateAttr(default=None)

    @model_validator(mode="after")
    def _validate_router(self) -> "LiteLLMRouterChatModelConnection":
        if "model_list" in self.router_kwargs:
            msg = "Declare model_list on the connection, outside router_kwargs."
            raise ValueError(msg)
        strategy = self.router_kwargs.get("routing_strategy", "simple-shuffle")
        if not isinstance(strategy, str) or strategy not in _SYNC_STRATEGIES:
            msg = f"Unsupported synchronous routing_strategy {strategy!r}. Expected one of {sorted(_SYNC_STRATEGIES)}."
            raise ValueError(msg)
        if self.custom_strategy_class is None:
            if self.custom_strategy_args:
                msg = "custom_strategy_args requires custom_strategy_class."
                raise ValueError(msg)
        else:
            if (
                not all(self.custom_strategy_class.split("."))
                or "." not in self.custom_strategy_class
            ):
                msg = "custom_strategy_class must be a fully qualified class name."
                raise ValueError(msg)
            if {
                "routing_strategy",
                "routing_strategy_args",
            } & self.router_kwargs.keys():
                msg = "Choose either a built-in routing strategy or custom_strategy_class."
                raise ValueError(msg)
            if "router" in self.custom_strategy_args:
                msg = "The connection supplies router to the custom strategy."
                raise ValueError(msg)
        return self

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
        options = deepcopy(self.router_kwargs)
        options.setdefault("num_retries", 0)
        router = Router(model_list=deepcopy(self.model_list), **options)
        if self.custom_strategy_class:
            try:
                self._register_strategy(router, self.custom_strategy_class)
            except Exception:
                router.retire()
                raise
        self._router = router

    def _register_strategy(self, router: "Router", path: str) -> None:
        from litellm.router import CustomRoutingStrategyBase

        module, _, name = path.rpartition(".")
        strategy = getattr(import_module(module), name)
        if (
            not isinstance(strategy, type)
            or not issubclass(strategy, CustomRoutingStrategyBase)
            or iscoroutinefunction(strategy.get_available_deployment)
            or strategy.get_available_deployment
            is CustomRoutingStrategyBase.get_available_deployment
        ):
            msg = f"{path} must implement CustomRoutingStrategyBase.get_available_deployment."
            raise TypeError(msg)
        router.register_plugin(
            strategy(router=router, **deepcopy(self.custom_strategy_args))
        )

    @override
    def close(self) -> None:
        """Remove callback registrations and prevent further use until reopened."""
        router, self._router = self._router, None
        if router is not None:
            router.retire()

    @override
    def supports_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: list[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> NativeStructuredOutputSupport:
        """A group may contain backends with different JSON schema capabilities."""
        if native_output_model(output_schema) is None:
            return NativeStructuredOutputSupport.INFEASIBLE
        return NativeStructuredOutputSupport.FEASIBLE

    @override
    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: list[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Send a non-streaming text request to the selected model group."""
        router = self._router
        if router is None:
            msg = "Open the LiteLLM Router connection before calling chat()."
            raise RuntimeError(msg)
        if kwargs.get("stream"):
            msg = "LiteLLM text chat does not support streaming."
            raise NotImplementedError(msg)
        UnsupportedContentBlockError.reject_media("LiteLLM", messages)
        if tools:
            kwargs["tools"] = [to_openai_tool(metadata=tool.metadata) for tool in tools]
        schema = native_output_model(output_schema)
        if schema is not None:
            if "response_format" in kwargs or kwargs.get("drop_params"):
                msg = "Native output_schema conflicts with response_format or drop_params."
                raise ValueError(msg)
            kwargs["response_format"] = {
                "type": "json_schema",
                "json_schema": {
                    "name": schema.__name__,
                    "schema": render_output_schema(
                        schema, lambda model: model.model_json_schema()
                    ),
                },
            }
            kwargs["drop_params"] = False
        response = router.completion(
            messages=convert_to_openai_messages(messages), **kwargs
        )
        if not response.choices:
            msg = "LiteLLM returned no chat choices."
            raise ValueError(msg)
        choice = response.choices[0]
        message = ChatCompletionMessage.model_validate(choice.message.model_dump())
        usage = getattr(response, "usage", None)
        return ChatResult(
            message=convert_from_openai_message(message),
            metadata={"model_group": kwargs.get("model")},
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
