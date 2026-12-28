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
from typing import TYPE_CHECKING, Any, ClassVar, Iterator, Mapping, Sequence

from openai.types.chat import ChatCompletionMessage
from pydantic import (
    Field,
    JsonValue,
    PrivateAttr,
    field_validator,
    model_validator,
)
from typing_extensions import override

from flink_agents.api.agents.types import (
    OutputSchema,
    native_output_model,
    render_output_schema,
)
from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import ChatMessage, UnsupportedContentBlockError
from flink_agents.api.chat_models.chat_model import (
    BaseChatModelConnection,
    BaseChatModelSetup,
    BaseChatModelSetupConfiguration,
    NativeStructuredOutputSupport,
)
from flink_agents.api.chat_result import ChatResult, ChatResultMetadataKeys, TokenUsage
from flink_agents.api.configuration import NonBlank
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import experimental
from flink_agents.api.tools.tool import Tool
from flink_agents.integrations.chat_models.chat_model_utils import to_openai_tool
from flink_agents.integrations.chat_models.openai.openai_utils import (
    convert_from_openai_message,
    convert_to_openai_messages,
)

if TYPE_CHECKING:
    from litellm import ModelResponse, Router


_SYNC_STRATEGIES = frozenset(
    {
        "simple-shuffle",
        "least-busy",
        "latency-based-routing",
        "usage-based-routing",
    }
)


_ROUTING_KEYS = ("routing_strategy", "routing_strategy_args", "routing_groups")
_REQUEST_KEYS = {"model", "messages", "tools", "output_schema"}


def _mapping(value: object, field: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        msg = f"{field} must be a mapping."
        raise ValueError(msg)  # noqa: TRY004 - Pydantic validation failure
    return value


def _validate_fallbacks(options: Mapping[str, Any]) -> None:
    """Dictionary targets let LiteLLM rewrite the request during failover."""
    for key in (
        "fallbacks",
        "context_window_fallbacks",
        "content_policy_fallbacks",
        "default_fallbacks",
    ):
        entries = options.get(key)
        if entries is None:
            continue
        msg = f"{key} targets must be model group names."
        if not isinstance(entries, list):
            raise ValueError(msg)  # noqa: TRY004 - Pydantic validation failure
        for entry in entries:
            if isinstance(entry, str):
                continue
            if key == "default_fallbacks" or not isinstance(entry, Mapping):
                raise ValueError(msg)
            for targets in entry.values():
                if not isinstance(targets, list) or not all(
                    isinstance(target, str) for target in targets
                ):
                    raise ValueError(msg)


def _validate_request_options(options: Mapping[str, Any]) -> None:
    """Check settings that can override the request or change the result type."""
    _validate_fallbacks(options)
    if "tools" in options:
        msg = "Bind tools through Flink instead of LiteLLM parameters."
        raise ValueError(msg)
    if options.keys() & _ROUTING_KEYS:
        msg = "Set routing_strategy and routing_groups in router_kwargs only."
        raise ValueError(msg)
    if options.get("stream"):
        msg = "LiteLLM chat requires stream=False."
        raise ValueError(msg)
    extra = options.get("extra_body")
    if extra is not None:
        overrides = _mapping(extra, "extra_body").keys() & (
            _REQUEST_KEYS | {"stream", "response_format"}
        )
        if overrides:
            msg = f"extra_body cannot override {sorted(overrides)}."
            raise ValueError(msg)
    dropped = options.get("additional_drop_params")
    if dropped is None:
        return
    if not isinstance(dropped, list | tuple) or not all(
        isinstance(path, str) for path in dropped
    ):
        msg = "additional_drop_params must be a list of strings."
        raise ValueError(msg)
    for path in dropped:
        # LiteLLM skips leading dots and unmatched opening brackets.
        root = path.lstrip(".[").partition(".")[0].partition("[")[0]
        if root in {"response_format", "tools"}:
            msg = f"additional_drop_params cannot remove {path}."
            raise ValueError(msg)


def _validate_output_options(
    options: Mapping[str, Any], source: str, *, native: bool
) -> None:
    if native and "response_format" in options:
        msg = f"Native output_schema conflicts with response_format in {source}."
        raise ValueError(msg)
    if options.get("drop_params"):
        field = "Native output_schema" if native else "Bound tools"
        msg = f"{field} conflicts with drop_params in {source}."
        raise ValueError(msg)


def _validate_strategy(options: Mapping[str, Any]) -> None:
    strategy = options.get("routing_strategy", "simple-shuffle")
    if not isinstance(strategy, str) or strategy not in _SYNC_STRATEGIES:
        msg = f"Unsupported synchronous routing_strategy {strategy!r}. Expected one of {sorted(_SYNC_STRATEGIES)}."
        raise ValueError(msg)


@experimental(since=V1_0_0)
class LiteLLMRouterConnectionConfiguration(ResourceConfiguration):
    """Deployment and strategy options shared by all setups on this connection."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.LITELLM_ROUTER_CONNECTION
    MODEL_LIST: ClassVar[ResourceOption[list]] = ResourceOption(
        "model_list",
        list,
        required=True,
        description="LiteLLM deployments grouped by model_name.",
    )
    ROUTER_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "router_kwargs", dict, {}, description="LiteLLM Router constructor options."
    )
    CUSTOM_STRATEGY_CLASS: ClassVar[ResourceOption[str]] = ResourceOption(
        "custom_strategy_class",
        str,
        description="Importable synchronous LiteLLM strategy class.",
    )
    CUSTOM_STRATEGY_ARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "custom_strategy_args",
        dict,
        {},
        description="Keyword arguments for the custom strategy.",
    )


@experimental(since=V1_0_0)
class LiteLLMRouterSetupConfiguration(BaseChatModelSetupConfiguration):
    """Parameters for an individual model group."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.LITELLM_ROUTER_SETUP
    MODEL: ClassVar[ResourceOption[str]] = ResourceOption(
        "model",
        str,
        required=True,
        constraint=NonBlank(),
        description="Logical model group.",
    )
    OPTIONS = ("model",)


@experimental(since=V1_0_0)
class LiteLLMRouterChatModelConnection(BaseChatModelConnection):
    """Route text requests through a worker-local LiteLLM Router.

    Each model_list entry declares a deployment. Deployments with the same
    model_name serve the same logical group. Supply Router constructor options
    in router_kwargs. SDK retries default to zero. A custom strategy receives
    the live router and custom_strategy_args as keyword arguments at open time.
    """

    _configuration: ClassVar[type[LiteLLMRouterConnectionConfiguration]] = (
        LiteLLMRouterConnectionConfiguration
    )
    model_list: list[dict[str, JsonValue]] = Field(min_length=1)
    router_kwargs: dict[str, JsonValue]
    custom_strategy_class: str | None
    custom_strategy_args: dict[str, JsonValue]
    _router: "Router | None" = PrivateAttr(default=None)
    _output_options: dict[str, dict[str, Any]] = PrivateAttr(default_factory=dict)

    @model_validator(mode="before")
    @classmethod
    def _parse_options(cls, values: Any) -> Any:
        return cls._configuration._parse_resource_arguments(values)

    @model_validator(mode="after")
    def _validate_router(self) -> "LiteLLMRouterChatModelConnection":
        if "model_list" in self.router_kwargs:
            msg = "Declare model_list on the connection, outside router_kwargs."
            raise ValueError(msg)
        _validate_strategy(self.router_kwargs)
        _validate_fallbacks(self.router_kwargs)
        groups = self.router_kwargs.get("routing_groups", [])
        if not isinstance(groups, list):
            msg = "routing_groups must be a list."
            raise ValueError(msg)  # noqa: TRY004 - Pydantic validation failure
        for group in groups:
            _validate_strategy(_mapping(group, "routing_groups entry"))
        for _, options in self._deployment_options():
            _validate_request_options(options)

        if self.custom_strategy_class is None:
            if self.custom_strategy_args:
                msg = "custom_strategy_args requires custom_strategy_class."
                raise ValueError(msg)
            return self

        path = self.custom_strategy_class
        if "." not in path or not all(part.isidentifier() for part in path.split(".")):
            msg = "custom_strategy_class must be a fully qualified class name."
            raise ValueError(msg)
        if self.router_kwargs.keys() & _ROUTING_KEYS:
            msg = "Choose either a built-in routing strategy or custom_strategy_class."
            raise ValueError(msg)
        if "router" in self.custom_strategy_args:
            msg = "The connection supplies router to the custom strategy."
            raise ValueError(msg)
        return self

    def _deployment_options(self) -> Iterator[tuple[str, Mapping[str, Any]]]:
        defaults = self.router_kwargs.get("default_litellm_params", {})
        yield "default_litellm_params", _mapping(defaults, "default_litellm_params")
        for index, deployment in enumerate(self.model_list):
            source = f"model_list[{index}].litellm_params"
            yield source, _mapping(deployment.get("litellm_params", {}), source)

    @override
    def open(self) -> None:
        """Create the shared Router when the runtime opens this connection."""
        if self._router is not None:
            return
        try:
            from litellm import Router
            from litellm.router_api import ChangeSet
        except ModuleNotFoundError as exc:
            if exc.name != "litellm":
                raise
            msg = "Install flink-agents[litellm] to use the LiteLLM Router."
            raise ImportError(msg) from exc

        # Nested configuration is mutable. Check it again and retain the output
        # settings used by this Router for the lifetime of the open connection.
        self._validate_router()
        output_options = {
            source: {
                key: params[key]
                for key in ("response_format", "drop_params")
                if key in params
            }
            for source, params in self._deployment_options()
        }
        # The SDK can normalize deployment settings in place.
        options = deepcopy(self.router_kwargs)
        options.setdefault("num_retries", 0)
        # Strategy constructors register global callbacks before LiteLLM validates
        # deployments. Install the strategy once we have a Router we can retire.
        settings = {key: options.pop(key) for key in _ROUTING_KEYS if key in options}
        router = Router(model_list=deepcopy(self.model_list), **options)
        try:
            if settings:
                router.apply(ChangeSet(settings=settings))
            if self.custom_strategy_class:
                self._register_strategy(router, self.custom_strategy_class)
        except Exception:
            router.retire()
            raise
        self._output_options = deepcopy(output_options)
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
        _validate_request_options(kwargs)
        UnsupportedContentBlockError.reject_media("LiteLLM", messages)
        schema = native_output_model(output_schema)
        if tools or schema is not None:
            native = schema is not None
            _validate_output_options(kwargs, "request parameters", native=native)
            # LiteLLM selects the deployment and any fallbacks inside completion().
            for source, options in self._output_options.items():
                _validate_output_options(options, source, native=native)
            kwargs["drop_params"] = False
        if tools:
            kwargs["tools"] = [to_openai_tool(metadata=tool.metadata) for tool in tools]
        if schema is not None:
            kwargs["response_format"] = {
                "type": "json_schema",
                "json_schema": {
                    "name": schema.__name__,
                    "schema": render_output_schema(
                        schema, lambda model: model.model_json_schema()
                    ),
                },
            }
        response = router.completion(
            messages=convert_to_openai_messages(messages), **kwargs
        )
        return _chat_result(response, kwargs.get("model"))


def _routing_metadata(response: "ModelResponse", group: str | None) -> dict[str, Any]:
    """Read only Router signals. The reported group may be an alias."""
    routing: dict[str, str | bool] = {}
    if group is not None:
        routing["requested_group"] = group
    metadata = {"model_group": group, ChatResultMetadataKeys.PROVIDER_METADATA: routing}
    hidden = getattr(response, "_hidden_params", None)
    headers = hidden.get("additional_headers") if isinstance(hidden, Mapping) else None
    if not isinstance(headers, Mapping):
        return metadata

    reported = headers.get("x-litellm-model-group")
    if isinstance(reported, str) and reported.strip():
        routing["reported_group"] = reported
    attempts = headers.get("x-litellm-attempted-fallbacks")
    if isinstance(attempts, int) and not isinstance(attempts, bool) and attempts >= 0:
        routing["fallback"] = attempts > 0
    return metadata


def _chat_result(response: "ModelResponse", group: str | None) -> ChatResult:
    """Keep backend attribution separate from the requested group."""
    if not response.choices:
        msg = "LiteLLM returned no chat choices."
        raise ValueError(msg)
    choice = response.choices[0]
    message = ChatCompletionMessage.model_validate(choice.message.model_dump())
    # LiteLLM 1.114 also returns all zeros when the provider omits usage.
    counts = getattr(response, "usage", None)
    usage = None
    if counts and (counts.prompt_tokens or counts.completion_tokens):
        usage = TokenUsage(
            prompt_tokens=counts.prompt_tokens,
            completion_tokens=counts.completion_tokens,
        )
    return ChatResult(
        message=convert_from_openai_message(message),
        metadata=_routing_metadata(response, group),
        model=response.model,
        response_id=response.id,
        finish_reason=choice.finish_reason,
        usage=usage,
    )


@experimental(since=V1_0_0)
class LiteLLMRouterChatModelSetup(BaseChatModelSetup):
    """Select a LiteLLM model group and its generation parameters."""

    _setup_configuration = LiteLLMRouterSetupConfiguration
    additional_kwargs: dict[str, JsonValue]

    @field_validator("additional_kwargs")
    @classmethod
    def _validate_parameters(cls, value: dict[str, JsonValue]) -> dict[str, JsonValue]:
        _validate_request_options(value)
        return value
