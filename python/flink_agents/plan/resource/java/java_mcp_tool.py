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
from collections.abc import Mapping
from typing import Any

from pydantic import Field
from typing_extensions import override

from flink_agents.api.tools import ToolExecutionMetadataProvider
from flink_agents.api.tools.tool import ToolType
from flink_agents.api.trace import ToolExecutionMetadataKeys
from flink_agents.plan.resource.java.java_resource_wrapper import JavaTool


class JavaMCPTool(JavaTool, ToolExecutionMetadataProvider):
    """Tool advertised by a Java MCP server.

    Holds the Java tool instance discovery handed over, so a call crosses the
    bridge with that instance instead of resolving the tool by resource name on
    every invocation. Reporting ``ToolType.MCP`` and carrying ``mcp_server_name``
    keeps the MCP-specific execution metadata and the per-server metrics the
    generic ``JavaTool`` loses.
    """

    j_tool: Any = Field(exclude=True)
    mcp_server_name: str | None = None

    @classmethod
    @override
    def tool_type(cls) -> ToolType:
        """Get the tool type."""
        return ToolType.MCP

    @override
    def call(self, *args: Any, **kwargs: Any) -> Any:
        """Invoke the Java tool instance through the bridge."""
        if args:
            err_msg = "Java tools accept keyword arguments only."
            raise TypeError(err_msg)
        if self.j_resource_adapter is None:
            err_msg = "Java tool is defined in Java and needs to be executed through the Java runtime."
            raise NotImplementedError(err_msg)
        from flink_agents.plan.function import decode_java_tool_result

        return decode_java_tool_result(
            self.j_resource_adapter.invokeTool(self.j_tool, dict(kwargs))
        )

    @override
    def get_tool_execution_metadata(
        self, parameters: Mapping[str, Any]
    ) -> Mapping[str, Any]:
        """Report the MCP server the tool was discovered from."""
        if self.mcp_server_name is None:
            return {}
        return {ToolExecutionMetadataKeys.MCP_SERVER: self.mcp_server_name}
