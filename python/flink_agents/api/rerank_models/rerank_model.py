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
from typing import Annotated, Any, ClassVar, Mapping, Sequence

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    PrivateAttr,
    field_validator,
    model_validator,
)
from typing_extensions import override

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.chat_message import (
    DataContentBlock,
    ImageBlock,
    TextBlock,
    VideoBlock,
)
from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import Experimental, experimental

RerankQuery = Annotated[TextBlock | ImageBlock, Experimental(since=V1_0_0)]
RerankDocument = Annotated[
    TextBlock | ImageBlock | VideoBlock, Experimental(since=V1_0_0)
]


@experimental(since=V1_0_0)
class RerankHit(BaseModel):
    """One document after ranking, ordered by descending relevance."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    index: int = Field(description="Position of this document in the request.")
    relevance_score: float = Field(description="Provider relevance score.")
    document: DataContentBlock | None = Field(
        default=None,
        description="Original document when the caller asked for it.",
    )


@experimental(since=V1_0_0)
class RerankResult(BaseModel):
    """Ranked documents from one synchronous rerank call."""

    model_config = ConfigDict(frozen=True, extra="forbid")

    results: list[RerankHit] = Field(
        description="Documents ordered from most relevant to least relevant."
    )
    usage: dict[str, int | float | str] = Field(
        default_factory=dict,
        description="Provider usage counters, kept as reported.",
    )
    request_id: str | None = Field(
        default=None, description="Provider request identifier."
    )


@experimental(since=V1_0_0)
class BaseRerankModelConnection(Resource, ABC):
    """Own credentials, transport settings and the client shared by rerank setups."""

    model_config = ConfigDict(extra="forbid")

    @classmethod
    @override
    def resource_type(cls) -> ResourceType:
        """Return the rerank connection resource type."""
        return ResourceType.RERANK_MODEL_CONNECTION

    @abstractmethod
    def rerank(
        self,
        query: RerankQuery,
        documents: Sequence[RerankDocument],
        *,
        model: str,
        model_parameters: Mapping[str, Any] | None = None,
        timeout: float | None = None,
    ) -> RerankResult:
        """Rank documents with the given model and effective request parameters.

        Parameters can include ``top_n``, ``return_documents`` and provider options.
        A timeout in seconds overrides the connection default for this call.
        """


@experimental(since=V1_0_0)
class BaseRerankModelSetupConfiguration(ResourceConfiguration):
    """Common rerank setup options inherited by provider configurations."""

    CONNECTION: ResourceOption[str] = ResourceOption(
        "connection",
        str,
        required=True,
        description="Registered rerank model connection name.",
    )
    MODEL: ResourceOption[str] = ResourceOption(
        "model", str, required=True, description="Rerank model identifier."
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Require explicit names without coercing other types to strings."""
        for option in (self.CONNECTION, self.MODEL):
            key = option.get_key()
            value = arguments.get(key)
            if value is not None and (not isinstance(value, str) or not value.strip()):
                msg = f"{key} must be a non-blank string."
                raise ValueError(msg)
        super().__init__(arguments)


@experimental(since=V1_0_0)
class BaseRerankModelSetup(Resource, ABC):
    """A model that ranks documents against one query.

    One instance binds a single ``model``. The call is synchronous: there is
    no submitted task to query or cancel.

    Methods never touch memory or emit events, so they can run inside a
    durable execution.
    """

    model_config = ConfigDict(extra="forbid")

    _setup_configuration: ClassVar[type[BaseRerankModelSetupConfiguration] | None] = (
        None
    )

    connection: str = Field(
        description=BaseRerankModelSetupConfiguration.CONNECTION.get_description()
    )
    model: str = Field(
        description=BaseRerankModelSetupConfiguration.MODEL.get_description()
    )
    _connection_type: ClassVar[type[BaseRerankModelConnection]] = (
        BaseRerankModelConnection
    )
    _resolved_connection: BaseRerankModelConnection | None = PrivateAttr(default=None)

    @model_validator(mode="before")
    @classmethod
    def _parse_setup_options(cls, values: Any) -> Any:
        if cls._setup_configuration is None:
            return values
        return cls._setup_configuration._parse_resource_arguments(values)

    @field_validator("connection")
    @classmethod
    def _check_connection(cls, value: str) -> str:
        if not value.strip():
            msg = "connection must be a non-blank string."
            raise ValueError(msg)
        return value

    @field_validator("model")
    @classmethod
    def _check_model(cls, value: str) -> str:
        if not value.strip():
            msg = "model must be a non-blank string."
            raise ValueError(msg)
        return value

    @classmethod
    @override
    def resource_type(cls) -> ResourceType:
        """Return resource type of class."""
        return ResourceType.RERANK_MODEL

    @override
    def open(self) -> None:
        """Resolve the named connection in the setup's resource scope."""
        if self._resolved_connection is not None:
            return
        if self.resource_context is None:
            msg = f"ResourceContext is required to resolve rerank connection '{self.connection}'."
            raise RuntimeError(msg)
        connection = self.resource_context.get_resource(
            self.connection, ResourceType.RERANK_MODEL_CONNECTION
        )
        if not isinstance(connection, self._connection_type):
            msg = (
                f"Rerank connection '{self.connection}' must be a "
                f"{self._connection_type.__name__}, got {type(connection).__name__}."
            )
            raise TypeError(msg)
        self._resolved_connection = connection

    @override
    def close(self) -> None:
        """Detach from the shared connection without closing it."""
        self._resolved_connection = None

    def _get_connection(self) -> BaseRerankModelConnection:
        if self._resolved_connection is None:
            msg = "The rerank setup is not open. Call open() before reranking."
            raise RuntimeError(msg)
        return self._resolved_connection

    @property
    def model_kwargs(self) -> dict[str, Any]:
        """Return the provider's default request parameters for this setup."""
        return {}

    def rerank(
        self,
        query: RerankQuery,
        documents: Sequence[RerankDocument],
        *,
        top_n: int | None = None,
        return_documents: bool | None = None,
        model_parameters: Mapping[str, Any] | None = None,
        timeout: float | None = None,
    ) -> RerankResult:
        """Rank ``documents`` against ``query``.

        Explicit call arguments override same-named entries in call-level
        ``model_parameters``, which in turn override configured defaults.

        Args:
            query: Text or, when the model accepts it, one image.
            documents: Candidates in request order. ``results[].index`` refers
                to this order.
            top_n: Maximum number of hits to return. None falls back to
                ``model_parameters["top_n"]``, configured defaults, or the
                provider default.
            return_documents: Whether hits include the original document.
                None falls back to ``model_parameters["return_documents"]``,
                configured defaults, or the provider default.
            model_parameters: Provider model parameters overriding configured
                defaults (for example ``instruct`` or ``fps``). Excludes ``model``.
            timeout: Seconds for this request. None uses the provider timeout.
        """
        if model_parameters is not None and "model" in model_parameters:
            msg = "model_parameters cannot override the setup's model."
            raise ValueError(msg)
        parameters = {**self.model_kwargs, **(model_parameters or {})}
        parameters.pop("model", None)
        if top_n is not None:
            parameters["top_n"] = top_n
        if return_documents is not None:
            parameters["return_documents"] = return_documents
        return self._get_connection().rerank(
            query,
            documents,
            model=self.model,
            model_parameters=parameters,
            timeout=timeout,
        )
