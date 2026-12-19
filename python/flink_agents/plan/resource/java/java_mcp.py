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
"""Python views of the resources advertised by a Java MCP server.

Java owns the server and everything it advertises. These wrappers only carry the
Java instances across the bridge so Python discovery can register them in its
own cache; closing a Python scope must not close the Java resources.
"""
import json
from collections.abc import Mapping
from typing import Any, List

from pydantic import ConfigDict
from typing_extensions import override

from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.tools import ToolExecutionMetadataProvider
from flink_agents.api.tools.tool import ToolMetadata, ToolType
from flink_agents.api.trace import ToolExecutionMetadataKeys
from flink_agents.plan.resource.java.java_resource_adapter import JavaResourceAdapter
from flink_agents.plan.resource.java.java_resource_wrapper import (
    CallableJavaTool,
    JavaPrompt,
)


class JavaMCPTool(CallableJavaTool, ToolExecutionMetadataProvider):
    """Tool advertised by a Java MCP server.

    Inherits ``j_tool`` and ``adapter`` from the upstream ``CallableJavaTool``,
    so a call reuses its ``invokeToolInstance`` bridge path instead of looking
    the tool up by resource name. Only the MCP-specific type and execution
    metadata are added here.
    """

    mcp_server_name: str | None = None

    @classmethod
    @override
    def tool_type(cls) -> ToolType:
        """Get the tool type."""
        return ToolType.MCP

    @override
    def get_tool_execution_metadata(
        self, parameters: Mapping[str, Any]
    ) -> Mapping[str, Any]:
        """Report the MCP server the tool was discovered from."""
        if self.mcp_server_name is None:
            return {}
        return {ToolExecutionMetadataKeys.MCP_SERVER: self.mcp_server_name}


class JavaMCPPrompt(JavaPrompt):
    """Prompt advertised by a Java MCP server.

    The Java resource cache owns the server and everything it advertises, so
    closing this Python wrapper must not close the Java instance underneath it.
    That is the only difference from ``JavaPrompt``, which closes what it wraps:
    discovery registers these wrappers in the Python cache, and the cache closes
    every resource when the scope shuts down.
    """

    @override
    def close(self) -> None:
        """Leave the Java instance to the Java cache."""


class JavaMCPServer(Resource):
    """Python view of a Java MCP server, so the Python runtime can discover it.

    This wrapper holds the Java instance and asks it directly what it lists,
    returning ``JavaMCPTool`` and ``JavaMCPPrompt`` wrappers so the Python
    discovery flow registers them in its own cache. That is what lets
    ``has_resource`` and ``get_resource`` answer for Java-owned MCP resources
    through the ordinary lookup, instead of a Java-only fallback on every miss.
    """

    model_config = ConfigDict(arbitrary_types_allowed=True)

    _j_resource: Any
    _j_resource_adapter: JavaResourceAdapter

    def __init__(
        self, j_resource: Any, j_resource_adapter: JavaResourceAdapter, **kwargs: Any
    ) -> None:
        """Wrap the Java server instance the resource provider resolved.

        Args:
            j_resource: The Java MCP server instance.
            j_resource_adapter: The Java resource adapter for method invocation.
            **kwargs: The declared arguments, which Java already applied when it
                created the server, plus the resource context.
        """
        super().__init__(resource_context=kwargs.pop("resource_context", None))
        self._j_resource = j_resource
        self._j_resource_adapter = j_resource_adapter

    @classmethod
    @override
    def resource_type(cls) -> ResourceType:
        """Return the resource type of class."""
        return ResourceType.MCP_SERVER

    def list_tools(self) -> List[JavaMCPTool]:
        """Return the tools the Java server advertises, as Java wrappers."""
        return [self._wrap_tool(j_tool) for j_tool in self._j_resource.listTools()]

    def list_prompts(self) -> List[JavaMCPPrompt]:
        """Return the prompts the Java server advertises, as Java wrappers."""
        # A custom server may advertise tools only and not implement listPrompts()
        # at all, so ask first, the way JavaMCPResourceDiscovery does.
        if not self._j_resource.supportsPrompts():
            return []
        return [
            JavaMCPPrompt(
                j_prompt=j_prompt,
                j_resource_adapter=self._j_resource_adapter,
                name=j_prompt.getName(),
            )
            for j_prompt in self._j_resource.listPrompts()
        ]

    def close(self) -> None:
        """Leave the Java server to the Java cache."""

    def _wrap_tool(self, j_tool: Any) -> JavaMCPTool:
        """Wrap one advertised Java tool, carrying its metadata across the bridge."""
        metadata = self._j_resource_adapter.getToolMetadata(j_tool)
        return JavaMCPTool(
            j_tool=j_tool,
            metadata=ToolMetadata(
                name=metadata["name"],
                description=metadata["description"],
                args_schema=json.loads(metadata["inputSchema"]),
            ),
            adapter=self._j_resource_adapter,
        )
