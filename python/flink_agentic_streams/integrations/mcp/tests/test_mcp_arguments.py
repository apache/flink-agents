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
"""Regression tests for MCP construction and provider precedence."""

from unittest.mock import Mock

import pytest

from flink_agentic_streams.api.resource import (
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.integrations.mcp.mcp import MCPServer
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.resource_provider import PythonResourceProvider

ENDPOINT = "http://localhost/mcp"


def test_non_string_header() -> None:
    with pytest.raises(ValueError, match="headers"):
        MCPServer(endpoint=ENDPOINT, headers={"X-Count": 7})


@pytest.mark.parametrize(
    ("setting", "argument"), [("max_retries", "maxRetries"), ("maxRetries", "max_retries")]
)
def test_provider_retry_overrides(setting: str, argument: str) -> None:
    def provide(key: str) -> MCPServer:
        descriptor = ResourceDescriptor(
            clazz=ResourceName.MCP_SERVER, endpoint=ENDPOINT, **{key: 0}
        )
        provider = PythonResourceProvider(
            name="remote", type=ResourceType.MCP_SERVER, descriptor=descriptor
        )
        return provider.provide(
            resource_context=Mock(spec=ResourceContext),
            config=AgentConfiguration(conf_data={f"MCPServer.{setting}": 5}),
        )

    assert provide(setting).max_retries == 0
    with pytest.raises(ValueError, match="max_retries"):
        provide(argument)
