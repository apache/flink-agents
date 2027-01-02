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
from typing import Any, Protocol

from flink_agentic_streams.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceType,
    SerializableResource,
)
from flink_agentic_streams.api.resource_context import ResourceContext


class JavaResourceAdapter(Protocol):
    """Services supplied by Runtime to Java-backed Plan resources."""

    def create_subagent_resource(
        self, descriptor: ResourceDescriptor, resource_context: ResourceContext
    ) -> Resource:
        """Create a Python caller for a Java-orchestrated sub-agent."""
        ...

    def getResource(self, name: str, resource_type: str) -> Any:
        """Resolve a resource through its owning runtime."""
        ...

    def get_resource_proxy(
        self, name: str, resource_type: ResourceType
    ) -> SerializableResource:
        """Wrap a Java tool or prompt that cannot be restored from the plan."""
        ...

    def supportsCollectionManagement(self, store: Any) -> bool:
        """Return whether the Java store implements CollectionManageableVectorStore."""
        ...

    def getVectorStoreEmbeddingModel(self, store: Any) -> Any:
        """Return the already bound Java or Python model, or None."""
        ...

    def formatPromptMessages(
        self, prompt: Any, role_value: str, variables: dict[str, str]
    ) -> list[dict]:
        """Format a Java prompt into flat message maps, resolving its role in Java."""
        ...

    def getMcpResources(self, server_name: str) -> Any:
        """Return the tools and prompts registered by Java at startup."""
        ...

    def getToolMetadata(self, tool: Any) -> dict[str, str]:
        """Flatten the metadata of a Java tool instance the caller holds."""
        ...

    def chatWithPythonTools(
        self,
        connection: Any,
        messages: list[Any],
        metadata: list[dict],
        model_params: dict,
    ) -> Any:
        """Bind Python tool definitions to the Java model request."""
        ...

    def prepareChatTools(self, model: Any, names: list[str]) -> None:
        """Initialize selected tools in the caller's scope."""
        ...

    def chatWithToolNames(
        self,
        model: Any,
        messages: list[Any],
        names: list[str],
        params: dict,
        schema_instruction: str | None,
    ) -> Any:
        """Resolve selected tool names and invoke the prepared Java setup."""
        ...

    def chat(
        self,
        model: Any,
        messages: list[Any],
        prompt_args: dict | None,
        model_params: dict,
        *,
        bind_tools: bool,
        schema_instruction: str | None,
    ) -> Any:
        """Build the request on the Java side, where the bound tools live."""
        ...

    def fromPythonChatMessage(self, message: dict) -> Any:
        """Create a Java message from Python values."""
        ...

    def fromPythonDataContentBlock(self, block: dict) -> Any:
        """Create a Java data content block from Python values."""
        ...

    def fromPythonDataContentBlocks(self, blocks: list[dict]) -> Any:
        """Create an ordered batch of Java data content blocks in one call."""
        ...

    def fromPythonDocument(
        self, content: str, metadata: dict, document_id: str, embedding: Any, score: Any
    ) -> Any:
        """Create a Java document from Python values."""
        ...

    def set_metric_group(self, resource: Any, metric_group: Any) -> None:
        """Bind runtime-specific metrics without exposing their implementation."""
        ...

    def getSubagentToolMetadata(self, name: str) -> str:
        """Serialize the model-visible tool metadata of a Java-owned subagent."""
        ...
