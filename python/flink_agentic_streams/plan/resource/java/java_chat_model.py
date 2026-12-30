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
from typing import Any, Dict, List, Mapping, Sequence

from pydantic import ConfigDict
from typing_extensions import override

from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_models.chat_model import (
    _EMPTY_PROMPT_ARGS,
    BaseChatModelConnection,
    BaseChatModelSetup,
    BaseChatModelSetupConfiguration,
    StructuredOutputStrategy,
)
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.configuration import NonBlank
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.tools.tool import Tool
from flink_agentic_streams.plan.resource.java.conversions import (
    from_java_chat_message,
    from_java_chat_result,
)
from flink_agentic_streams.plan.resource.java.java_resource_adapter import (
    JavaResourceAdapter,
)


def _to_java_chat_message(
    j_resource_adapter: JavaResourceAdapter, message: ChatMessage
) -> Any:
    """Build a Java message from fields extracted on the Python calling thread.

    Content crosses as block maps so media blocks survive the bridge.
    """
    return j_resource_adapter.fromPythonChatMessage(message.model_dump(mode="json"))


class JavaChatModelConnection(BaseChatModelConnection):
    """Forward a Python setup's chat request to a Java connection."""

    model_config = ConfigDict(arbitrary_types_allowed=True, extra="ignore")

    _j_resource: Any
    _j_resource_adapter: JavaResourceAdapter

    def __init__(
        self, j_resource: Any, j_resource_adapter: JavaResourceAdapter, **kwargs: Any
    ) -> None:
        """Wrap the resolved Java resource.

        Args:
            j_resource: The Java resource object
            j_resource_adapter: The Java resource adapter for method invocation
            **kwargs: Additional keyword arguments
        """
        super().__init__(**kwargs)
        self._j_resource = j_resource
        self._j_resource_adapter = j_resource_adapter

    @override
    def set_metric_group(self, metric_group: Any) -> None:
        super().set_metric_group(metric_group)
        self._j_resource_adapter.set_metric_group(self._j_resource, metric_group)

    @override
    def chat(
        self,
        messages: Sequence[ChatMessage],
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Forward messages and model-facing tool metadata to the Java connection.

        A non-``None`` ``output_schema`` is rejected: only messages, tools and kwargs
        cross to the Java three-argument ``chat``, so a schema forwarded here would be
        dropped on the way. Declaring the parameter keeps a caller-supplied schema out
        of ``**kwargs``, which crosses to Java as ``modelParams`` — a provider-facing
        map, not a channel for framework execution metadata.
        """
        self._reject_unsupported_output_schema(output_schema)
        java_messages = [
            _to_java_chat_message(self._j_resource_adapter, message)
            for message in messages
        ]
        metadata = [tool.metadata.model_dump(mode="json") for tool in tools or ()]
        j_response_message = self._j_resource_adapter.chatWithPythonTools(
            self._j_resource, java_messages, metadata, kwargs
        )
        return from_java_chat_result(j_response_message)


class _JavaChatModelSetupConfiguration(BaseChatModelSetupConfiguration):
    """Only the Java setup selects the effective model and request parameters."""

    MODEL = ResourceOption("model", str, required=True, constraint=NonBlank())


class JavaChatModelSetup(BaseChatModelSetup):
    """Java-based implementation of ChatModelSetup that bridges Python and Java chat
    model functionality.

    This class wraps a Java chat model setup object and provides Python interface
    compatibility while delegating actual chat operations to the underlying Java
    implementation.
    """

    _setup_configuration = _JavaChatModelSetupConfiguration
    _j_resource: Any
    _j_resource_adapter: JavaResourceAdapter

    def __init__(
        self, j_resource: Any, j_resource_adapter: JavaResourceAdapter, **kwargs: Any
    ) -> None:
        """Creates a new JavaChatModelSetup.

        Args:
            j_resource: The Java resource object
            j_resource_adapter: The Java resource adapter for method invocation
            **kwargs: Additional keyword arguments
        """
        # Provider-specific arguments have already been parsed on the Java side.
        common = {
            key: kwargs[key]
            for key in (
                "resource_context",
                "prompt",
                "tools",
                "subagents",
                "allowed_commands",
                "allowed_script_dirs",
                "structured_output_strategy",
            )
            if key in kwargs
        }
        super().__init__(
            connection=kwargs["connection"]
            if "connection" in kwargs
            else j_resource.getConnectionName(),
            model=j_resource.getModel(),
            **common,
        )
        self._j_resource = j_resource
        self._j_resource_adapter = j_resource_adapter

    @override
    def set_metric_group(self, metric_group: Any) -> None:
        super().set_metric_group(metric_group)
        self._j_resource_adapter.set_metric_group(self._j_resource, metric_group)

    @property
    @override
    def model_kwargs(self) -> Dict[str, Any]:
        """Return chat model settings.

        Returns:
            Empty dictionary as parameters are managed by Java side
        """
        return {}

    @override
    def open(self) -> None:
        """Read the skills resolved by the Java cache during startup."""
        resolved = self._j_resource.getSkills()
        self.skills = list(resolved) if resolved else None

    @override
    def get_tool_names(self) -> list[str]:
        return list(self._j_resource.getToolNames())

    @override
    def chat(
        self,
        messages: Sequence[ChatMessage],
        prompt_args: Mapping[str, Any] | None = _EMPTY_PROMPT_ARGS,
        *,
        tools: List[Tool] | None = None,
        output_schema: OutputSchema | None = None,
        schema_instruction: str | None = None,
        **kwargs: Any,
    ) -> ChatResult:
        """Send a request with Java-owned tools or an explicit empty tool list."""
        if output_schema is not None or tools:
            msg = "Explicit non-empty tools or an output schema cannot cross the Java setup bridge."
            raise NotImplementedError(msg)
        java_messages = [
            _to_java_chat_message(self._j_resource_adapter, message)
            for message in messages
        ]
        return from_java_chat_result(
            self._j_resource_adapter.chat(
                self._j_resource,
                java_messages,
                dict(prompt_args) if prompt_args is not None else None,
                kwargs,
                bind_tools=tools is None,
                schema_instruction=schema_instruction,
            )
        )

    def prepare_chat_tools(
        self, names: Sequence[str], caller: JavaResourceAdapter | None
    ) -> None:
        """Initialize selected tools in the Java caller's scope before dispatch."""
        if caller is None:
            msg = "No Java bridge for the calling scope"
            raise RuntimeError(msg)
        caller.prepareChatTools(self._j_resource, list(names))

    def chat_with_tool_names(
        self,
        messages: Sequence[ChatMessage],
        names: Sequence[str],
        params: dict[str, Any],
        schema_instruction: str | None,
        caller: JavaResourceAdapter | None,
    ) -> ChatResult:
        """Keep the setup in its declaring scope and resolve tools in the caller's."""
        if caller is None:
            msg = "No Java bridge for the calling scope"
            raise RuntimeError(msg)
        java_messages = [_to_java_chat_message(caller, m) for m in messages]
        return from_java_chat_result(
            caller.chatWithToolNames(
                self._j_resource, java_messages, list(names), params, schema_instruction
            )
        )

    @override
    def prepare_request_messages(
        self,
        messages: Sequence[ChatMessage],
        prompt_args: Mapping[str, Any] | None = None,
    ) -> List[ChatMessage]:
        return self._prepare(
            self._j_resource.prepareRequestMessages, messages, prompt_args
        )

    @override
    def render_prompt(
        self,
        messages: Sequence[ChatMessage],
        prompt_args: Mapping[str, Any] | None = None,
    ) -> List[ChatMessage]:
        return self._prepare(self._j_resource.renderPrompt, messages, prompt_args)

    def _prepare(
        self,
        method: Any,
        messages: Sequence[ChatMessage],
        prompt_args: Mapping[str, Any] | None,
    ) -> List[ChatMessage]:
        java_messages = [
            _to_java_chat_message(self._j_resource_adapter, message)
            for message in messages
        ]
        return [
            from_java_chat_message(message)
            for message in method(java_messages, prompt_args or {})
        ]

    @override
    def will_apply_native_structured_output(
        self, output_schema: OutputSchema | None
    ) -> bool:
        """Never applies a schema natively, so a caller keeps describing the schema
        in the prompt, which works here.

        The bridge forwards a schema instruction as text and leaves tool binding
        to Java. It cannot pass a Python output schema to a Java provider.

        Raises:
            ValueError: If ``output_schema`` is not ``None`` and the strategy is
                ``NATIVE``, which this setup cannot honor.
        """
        if (
            output_schema is not None
            and self.structured_output_strategy == StructuredOutputStrategy.NATIVE
        ):
            msg = (
                "Structured output strategy NATIVE was requested, but a Java chat "
                "model setup reached from Python through JavaChatModelSetup cannot "
                "be given a Python output schema. Use AUTO or PROMPT, or apply the "
                "schema on the Java side."
            )
            raise ValueError(msg)
        return False
