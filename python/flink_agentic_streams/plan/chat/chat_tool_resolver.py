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
"""Resolve tool resources for one chat attempt without mutating its setup."""

from __future__ import annotations

from dataclasses import dataclass
from typing import TYPE_CHECKING

from flink_agentic_streams.api.hooks import HookExecutionError
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.plan.resource.java.java_chat_model import JavaChatModelSetup

if TYPE_CHECKING:
    from collections.abc import Callable, Sequence

    from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelSetup
    from flink_agentic_streams.api.resource_context import ResourceContext
    from flink_agentic_streams.api.tools.tool import Tool
    from flink_agentic_streams.plan.resource.java.java_resource_adapter import (
        JavaResourceAdapter,
    )


@dataclass(frozen=True)
class ChatToolResolver:
    """Tool lookup bound to the agent scope of one model attempt."""

    context: ResourceContext
    has_tool: Callable[[str], bool]
    java_adapter: JavaResourceAdapter | None = None

    def validate_additions(
        self, configured: Sequence[str], selected: Sequence[str]
    ) -> None:
        """Check added names without opening tools or masking initialization errors."""
        if configured == selected:
            return
        available = set(configured)
        for name in selected:
            if name not in available and not self.has_tool(name):
                msg = f"Unknown tool selected by chat hook: {name}"
                raise HookExecutionError(msg)

    def prepare(self, setup: BaseChatModelSetup, names: Sequence[str]) -> list[Tool]:
        """Initialize tools on the action thread, including the peer cache."""
        if not names:
            return []
        if isinstance(setup, JavaChatModelSetup):
            setup.prepare_chat_tools(names, self.java_adapter)
            return []
        return self.resolve(setup, names)

    def resolve(self, setup: BaseChatModelSetup, names: Sequence[str]) -> list[Tool]:
        """Resolve tools in the captured scope."""
        if isinstance(setup, JavaChatModelSetup):
            # The bridge exposes names only. Resolve metadata in the calling scope.
            return [
                self.context.get_resource(name, ResourceType.TOOL) for name in names
            ]
        tools = setup._get_tools() if self.context is setup.resource_context else ()
        return self.resolve_explicit(tools, names)

    def resolve_explicit(
        self, tools: Sequence[Tool], names: Sequence[str]
    ) -> list[Tool]:
        """Keep supplied tools and resolve additions in the calling scope."""
        configured = {tool.name: tool for tool in tools}
        selected = []
        visible = set()
        for name in names:
            tool = configured.get(name)
            if tool is None:
                tool = self.context.get_resource(name, ResourceType.TOOL)
            if tool.name in visible:
                msg = f"Duplicate callable name: {tool.name}"
                raise ValueError(msg)
            visible.add(tool.name)
            selected.append(tool)
        return selected
