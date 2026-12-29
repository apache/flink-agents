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
"""Built-in tool that lets an agent search a registered vector store."""

import base64
import datetime
import math
from collections.abc import Mapping
from typing import Any, ClassVar, Dict, List

from pydantic import BaseModel, Field, PrivateAttr
from typing_extensions import override

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.configuration import NumericRange
from flink_agentic_streams.api.resource import ResourceName, ResourceType
from flink_agentic_streams.api.resource_configuration import ResourceConfiguration
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.stability import experimental
from flink_agentic_streams.api.tools._argument_binding import _BoundToolArguments
from flink_agentic_streams.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agentic_streams.api.vector_stores.vector_store import (
    BaseVectorStore,
    VectorStoreQuery,
)

NO_RESULTS_MESSAGE = "No relevant documents found."


class VectorStoreSearchArgs(BaseModel):
    """Arguments of VectorStoreSearchTool that are visible to the model."""

    query: str = Field(
        ...,
        description="Natural-language query describing the information to find.",
    )


@experimental(since=V1_0_0)
class VectorStoreSearchToolConfiguration(ResourceConfiguration):
    """Initialization parameters for the vector search tool."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.Tool.VECTOR_STORE_SEARCH
    NAME: ClassVar[ResourceOption[str]] = ResourceOption(
        "name", str, required=True, description="Tool name shown to the model."
    )
    DESCRIPTION: ClassVar[ResourceOption[str]] = ResourceOption(
        "description",
        str,
        required=True,
        description="Tool description shown to the model.",
    )
    VECTOR_STORE: ClassVar[ResourceOption[str]] = ResourceOption(
        "vector_store",
        str,
        required=True,
        description="Name of the vector store resource.",
    )
    MAX_RESULTS: ClassVar[ResourceOption[int]] = ResourceOption(
        "max_results",
        int,
        default=3,
        constraint=NumericRange.greater_than(0),
        description="Maximum number of documents per search.",
    )


class VectorStoreSearchTool(Tool):
    """Search a vector store resolved once in the current agent scope."""

    vector_store: str
    max_results: int
    _resolved_store: BaseVectorStore | None = PrivateAttr(default=None)

    def __init__(
        self, *, resource_context: ResourceContext | None = None, **kwargs: Any
    ) -> None:
        """Build the model-facing schema from the descriptor's tool settings."""
        options = VectorStoreSearchToolConfiguration
        config = options.from_arguments(kwargs)
        super().__init__(
            metadata=ToolMetadata(
                name=config.get(options.NAME),
                description=config.get(options.DESCRIPTION),
                args_schema=VectorStoreSearchArgs,
            ),
            vector_store=config.get(options.VECTOR_STORE),
            max_results=config.get(options.MAX_RESULTS),
            resource_context=resource_context,
        )

    @classmethod
    @override
    def tool_type(cls) -> ToolType:
        """Return tool type of class."""
        return ToolType.FUNCTION

    @override
    def open(self) -> None:
        # Calls may run concurrently in async workers; resolve before them.
        if self.resource_context is None:
            msg = "VectorStoreSearchTool requires a ResourceContext."
            raise RuntimeError(msg)
        store = self.resource_context.get_resource(
            self.vector_store, ResourceType.VECTOR_STORE
        )
        if not isinstance(store, BaseVectorStore):
            msg = f"Resource '{self.vector_store}' must be a vector store."
            raise TypeError(msg)
        self._resolved_store = store

    @override
    def _bind_arguments(
        self, args: tuple, kwargs: Mapping[str, Any]
    ) -> _BoundToolArguments:
        return _BoundToolArguments.single("query", args, kwargs)

    @override
    def call(self, *args: Any, **kwargs: Any) -> List[Dict[str, Any]] | str:
        """Search the vector store and return the matching documents."""
        if args:
            kwargs = self._bind_arguments(args, kwargs).arguments
        parsed = VectorStoreSearchArgs(**kwargs)
        if self._resolved_store is None:
            msg = (
                f"Vector store '{self.vector_store}' has not been resolved. "
                "Ensure open() is called before calling the tool."
            )
            raise TypeError(msg)
        result = self._resolved_store.query(
            VectorStoreQuery(query_text=parsed.query, limit=self.max_results)
        )
        if not result.documents:
            return NO_RESULTS_MESSAGE
        return [
            {"content": doc.content, "metadata": _to_json_compatible(doc.metadata)}
            for doc in result.documents
        ]


def _to_json_compatible(value: Any) -> Any:
    """Convert a metadata value into a value ``json.dumps`` accepts."""
    if value is None or isinstance(value, str | bool | int):
        return value
    if isinstance(value, float):
        return value if math.isfinite(value) else str(value)
    if isinstance(value, dict):
        return {str(k): _to_json_compatible(v) for k, v in value.items()}
    if isinstance(value, list | tuple | set):
        return [_to_json_compatible(v) for v in value]
    if isinstance(value, bytes | bytearray):
        return base64.b64encode(value).decode("ascii")
    if isinstance(value, datetime.datetime | datetime.date | datetime.time):
        return value.isoformat()
    if hasattr(value, "dtype") and hasattr(value, "tolist"):
        return _to_json_compatible(value.tolist())
    return str(value)
