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
from typing import Annotated, Any, ClassVar, List, Tuple

try:
    from typing import override
except ImportError:
    from typing_extensions import override
from uuid import UUID

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.events.event import (
    BuiltInAttribute,
    Event,
    copy_user_context,
)
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.stability import Experimental, experimental, stable
from flink_agentic_streams.api.vector_stores.vector_store import Document


@stable(since=V1_0_0)
class ContextRetrievalRequestEvent(Event):
    """Event representing a request for context retrieval.

    Attributes:
    ----------
    query : str
        The search query text to find relevant context for
    vector_store : str
        Name of the vector store setup resource to use
    max_results : int
        Maximum number of results to return (default: 3)
    user_context : dict[str, Any] | None
        Application-defined data propagated to the matching response. Not added
        to the vector-store query. Omitted when unset.
    """

    EVENT_TYPE: ClassVar[str] = EventType.ContextRetrievalRequestEvent

    _ATTRIBUTE_SCHEMA: ClassVar[Tuple[BuiltInAttribute, ...]] = (
        BuiltInAttribute.required("query", str),
        BuiltInAttribute.required("vector_store", str),
        BuiltInAttribute.required("max_results", int),
        BuiltInAttribute.optional("user_context", dict),
    )

    def __init__(
        self,
        query: str,
        vector_store: str,
        max_results: int = 3,
        user_context: Annotated[
            dict[str, Any] | None, Experimental(since=V1_0_0)
        ] = None,
    ) -> None:
        """Create a ContextRetrievalRequestEvent.

        Args:
        ----
        query: The search query text to find relevant context for.
        vector_store: Name of the vector store setup resource to use.
        max_results: Maximum number of results to return (default: 3). Must be positive.
        user_context: Application-defined data propagated to the response.
            Omitted when unset.

        Raises:
        ------
        ValueError: If `max_results` is not positive.
        """
        if max_results <= 0:
            msg = f"`max_results` must be positive, but was {max_results}."
            raise ValueError(msg)
        attributes: dict[str, Any] = {
            "query": query,
            "vector_store": vector_store,
            "max_results": max_results,
        }
        if user_context is not None:
            attributes["user_context"] = copy_user_context(user_context)
        super().__init__(
            type=ContextRetrievalRequestEvent.EVENT_TYPE,
            attributes=attributes,
        )

    @classmethod
    @override
    def from_event(cls, event: Event) -> "ContextRetrievalRequestEvent":
        attributes = event.attributes
        cls._validate_attribute_schema(
            cls.EVENT_TYPE, attributes, cls._ATTRIBUTE_SCHEMA
        )
        result = ContextRetrievalRequestEvent(
            query=attributes["query"],
            vector_store=attributes["vector_store"],
            max_results=attributes["max_results"],
            user_context=attributes.get("user_context"),
        )
        return result.reconstruct_from(event)

    @property
    def query(self) -> str:
        """Return the search query."""
        return self.get_attr("query")

    @property
    def vector_store(self) -> str:
        """Return the vector store name."""
        return self.get_attr("vector_store")

    @property
    def max_results(self) -> int:
        """Return the maximum number of results."""
        return self.get_attr("max_results")

    @property
    @experimental(since=V1_0_0)
    def user_context(self) -> dict[str, Any] | None:
        """Return application-defined data to propagate to the response, if set."""
        return self.get_attr("user_context")


@stable(since=V1_0_0)
class ContextRetrievalResponseEvent(Event):
    """Event representing retrieved context results.

    Attributes:
    ----------
    request_id : UUID
        ID of the original request event
    query : str
        The original search query from the request
    documents : List[Document]
        List of retrieved documents from the vector store
    user_context : dict[str, Any] | None
        Application-defined data from the originating request. Omitted when unset.
    """

    EVENT_TYPE: ClassVar[str] = EventType.ContextRetrievalResponseEvent

    _ATTRIBUTE_SCHEMA: ClassVar[Tuple[BuiltInAttribute, ...]] = (
        BuiltInAttribute.required_uuid("request_id"),
        BuiltInAttribute.required("query", str),
        BuiltInAttribute.required_list(
            "documents", "a Document or its serialized dict", (Document, dict)
        ),
        BuiltInAttribute.optional("user_context", dict),
    )

    def __init__(
        self,
        request_id: UUID,
        query: str,
        documents: List[Document],
        user_context: Annotated[
            dict[str, Any] | None, Experimental(since=V1_0_0)
        ] = None,
    ) -> None:
        """Create a ContextRetrievalResponseEvent."""
        attributes: dict[str, Any] = {
            "request_id": request_id,
            "query": query,
            "documents": documents,
        }
        if user_context is not None:
            attributes["user_context"] = copy_user_context(user_context)
        super().__init__(
            type=ContextRetrievalResponseEvent.EVENT_TYPE,
            attributes=attributes,
        )

    @classmethod
    @override
    def from_event(cls, event: Event) -> "ContextRetrievalResponseEvent":
        attributes = event.attributes
        cls._validate_attribute_schema(
            cls.EVENT_TYPE, attributes, cls._ATTRIBUTE_SCHEMA
        )
        documents = [
            Document.model_validate(d) if isinstance(d, dict) else d
            for d in attributes["documents"]
        ]
        result = ContextRetrievalResponseEvent(
            request_id=attributes["request_id"],
            query=attributes["query"],
            documents=documents,
            user_context=attributes.get("user_context"),
        )
        return result.reconstruct_from(event)

    @property
    def request_id(self) -> UUID:
        """Return the request event ID."""
        val = self.get_attr("request_id")
        return UUID(val) if isinstance(val, str) else val

    @property
    def query(self) -> str:
        """Return the original search query."""
        return self.get_attr("query")

    @property
    def documents(self) -> List[Document]:
        """Return the retrieved documents."""
        return self.get_attr("documents")

    @property
    @experimental(since=V1_0_0)
    def user_context(self) -> dict[str, Any] | None:
        """Return the originating request's application-defined data, if set."""
        return self.get_attr("user_context")
