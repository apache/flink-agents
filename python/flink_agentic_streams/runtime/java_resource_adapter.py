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
from typing import Any

from flink_agentic_streams.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceType,
    SerializableResource,
)
from flink_agentic_streams.api.resource_context import ResourceContext
from flink_agentic_streams.runtime.flink_metric_group import FlinkMetricGroup
from flink_agentic_streams.runtime.subagent_tool import SubagentTool


class JavaResourceAdapterImpl:
    """Adapt the Java bridge and Python runtime services to the Plan contract."""

    def __init__(self, bridge: Any) -> None:
        """Bind the Java bridge injected by the runtime."""
        self._bridge = bridge

    def __getattr__(self, name: str) -> Any:
        if self._bridge is None:
            msg = (
                f"'{name}' needs the Java runtime: Java resources are reached"
                " through the resource bridge, which a standalone Python runtime"
                " does not have."
            )
            raise RuntimeError(msg)
        return getattr(self._bridge, name)

    def _require_bridge(self, name: str) -> Any:
        if self._bridge is None:
            msg = (
                f"Java resource '{name}' needs the Java runtime: it is resolved"
                " through the resource bridge, which a standalone Python runtime"
                " does not have."
            )
            raise RuntimeError(msg)
        return self._bridge

    def getResource(self, name: str, resource_type: str) -> Any:
        """Resolve a resource from the Java resource context."""
        return self._require_bridge(name).getResource(name, resource_type)

    def getMcpResources(self, server_name: str) -> Any:
        """Resolve the Java startup discovery result in the declaring scope."""
        return self._require_bridge(server_name).getMcpResources(server_name)

    def getVectorStoreEmbeddingModel(self, store: Any) -> Any:
        """Return the embedding model bound by the Java store."""
        return self._bridge.getVectorStoreEmbeddingModel(store)

    def get_resource_proxy(
        self, name: str, resource_type: ResourceType
    ) -> SerializableResource:
        """Wrap a custom Java tool or prompt that cannot be restored locally."""
        from flink_agentic_streams.plan.resource.java.java_resource_wrapper import (
            CallableJavaTool,
            JavaTool,
            read_java_tool_metadata,
        )
        from flink_agentic_streams.runtime.python_java_utils import from_java_prompt

        if resource_type == ResourceType.PROMPT:
            prompt = self.getResource(name, resource_type.value)
            return from_java_prompt(prompt, self._bridge)
        tool = self._require_bridge(name).getToolForPythonCache(name)
        metadata = read_java_tool_metadata(self._bridge.getToolMetadata(tool))
        if self._bridge.canInvokeTool(tool):
            return CallableJavaTool(
                metadata=metadata, j_tool=tool, adapter=self._bridge
            )
        return JavaTool(metadata=metadata)

    def formatPromptMessages(
        self, prompt: Any, role_value: str, variables: dict[str, str]
    ) -> list[dict]:
        """Format a Java-owned prompt and return its messages as flat maps."""
        return list(
            self._bridge.formatPromptMessages(prompt, role_value, variables) or []
        )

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
        return self._bridge.chat(
            model, messages, prompt_args, model_params, bind_tools, schema_instruction
        )

    def fromPythonChatMessage(self, message: dict) -> Any:
        """Convert message fields through the Java bridge."""
        return self._bridge.fromPythonChatMessage(message)

    def fromPythonDocument(
        self, content: str, metadata: dict, document_id: str, embedding: Any, score: Any
    ) -> Any:
        """Convert document fields through the Java bridge."""
        return self._bridge.fromPythonDocument(
            content, metadata, document_id, embedding, score
        )

    def get_subagent_tool(self, name: str) -> SubagentTool:
        """Bind Java metadata now and resolve the setup only on a Python call."""
        import json

        from flink_agentic_streams.plan.resource.java.java_resource_wrapper import (
            read_java_tool_metadata,
        )

        metadata = json.loads(self._bridge.getSubagentToolMetadata(name))
        return SubagentTool(agent_name=name, metadata=read_java_tool_metadata(metadata))

    def set_metric_group(self, resource: Any, metric_group: Any) -> None:
        """Forward the Java metric group without exposing runtime types to Plan."""
        if resource is None:
            return
        if metric_group is None:
            java_group = None
        elif isinstance(metric_group, FlinkMetricGroup):
            java_group = metric_group._j_metric_group
        else:
            msg = "Java resource metric groups must be FlinkMetricGroup or None."
            raise TypeError(msg)
        resource.setMetricGroup(java_group)

    def create_subagent_resource(
        self, descriptor: ResourceDescriptor, resource_context: ResourceContext
    ) -> Resource:
        """Bind Python calls to an internal sub-agent orchestrated by the operator."""
        from flink_agentic_streams.plan.subagent import decode_plan, is_internal
        from flink_agentic_streams.runtime.internal_subagent import (
            InternalSubagentSetup,
        )

        if not is_internal(descriptor):
            msg = "Calling external Java sub-agents from Python is not supported"
            raise NotImplementedError(msg)
        arguments = dict(descriptor.arguments)
        arguments["plan"] = decode_plan(descriptor)
        return InternalSubagentSetup(**arguments, resource_context=resource_context)
