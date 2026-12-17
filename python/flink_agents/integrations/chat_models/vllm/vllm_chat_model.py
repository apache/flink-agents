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
from typing import Any, ClassVar, List, Mapping

from typing_extensions import override

from flink_agents.api.agents.types import OutputSchema, native_output_model
from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_option import ResourceOption
from flink_agents.api.stability import stable
from flink_agents.api.tools.tool import Tool
from flink_agents.integrations.chat_models.openai.openai_chat_model import (
    OpenAIChatModelConnection,
    OpenAIChatModelSetup,
    OpenAICompatibleConnectionConfiguration,
)

DEFAULT_VLLM_API_BASE_URL = "http://localhost:8000/v1"
"""Default base URL of a local ``vllm serve`` instance."""

DEFAULT_VLLM_API_KEY = "EMPTY"
"""Placeholder credential used when the vLLM server is started without
``--api-key``. The OpenAI SDK requires a non-empty key, but the server ignores
its value."""


@stable(since=V1_0_0)
class VLLMConnectionConfiguration(OpenAICompatibleConnectionConfiguration):
    """Connection parameters for a local or remote vLLM server."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.ChatModel.VLLM_CONNECTION

    API_KEY: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_key",
        str,
        DEFAULT_VLLM_API_KEY,
        description="Key configured by the vLLM server. Defaults to a placeholder.",
    )
    API_BASE_URL: ClassVar[ResourceOption[str]] = ResourceOption(
        "api_base_url",
        str,
        DEFAULT_VLLM_API_BASE_URL,
        description="Base URL of the vLLM server.",
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Use vLLM defaults for missing or blank credentials."""
        options = dict(arguments)
        for key in ("api_key", "api_base_url"):
            value = options.get(key)
            if value is not None and not isinstance(value, str):
                msg = f"{key}: expected a string"
                raise ValueError(msg)
            if not value or not value.strip():
                options.pop(key, None)
        super().__init__(options)


class VLLMChatModelConnection(OpenAIChatModelConnection):
    """Connection to a `vLLM <https://docs.vllm.ai>`_ server.

    vLLM exposes an OpenAI-compatible API, so this connection reuses
    :class:`OpenAIChatModelConnection` with vLLM-friendly defaults:

    * ``api_base_url`` defaults to ``http://localhost:8000/v1``, the default
      address of ``vllm serve``.
    * ``api_key`` defaults to a placeholder, since vLLM servers started without
      ``--api-key`` do not require a credential. Set it explicitly when the
      server is started with ``--api-key``.

    Defaults are applied for ``None``, empty, and whitespace-only values,
    matching the Java connection. Unlike :class:`OpenAIChatModelConnection`,
    the ``OPENAI_API_KEY`` / ``OPENAI_API_BASE_URL`` environment variables are
    **not** consulted: the vLLM defaults deliberately do not depend on the
    developer's environment, and the Java connection has no environment
    fallback either.

    All other attributes (``timeout``, ``max_retries``, ``default_headers``,
    ``reuse_client``) behave exactly as in :class:`OpenAIChatModelConnection`.
    """

    _configuration: ClassVar[type[VLLMConnectionConfiguration]] = (
        VLLMConnectionConfiguration
    )

    @override
    def _model_supports_native_structured_output(
        self, effective_model: str | None
    ) -> bool:
        """VLLM implements the OpenAI ``json_schema`` response format for whatever
        model it serves (via guided decoding), so structured-output capability does
        not depend on OpenAI model names — the inherited allowlist would wrongly
        report served models such as ``Qwen/Qwen2.5-7B-Instruct`` as not capable.
        See https://docs.vllm.ai/en/stable/features/structured_outputs.html.
        """
        return bool(effective_model and effective_model.strip())

    @override
    def _can_apply_native_structured_output(
        self,
        output_schema: OutputSchema | None,
        tools: List[Tool] | None,
        model_kwargs: Mapping[str, Any] | None,
    ) -> bool:
        """Whether a request built from these inputs would carry a native
        ``response_format``, leaving the effective model's capability out of the answer.

        Unlike OpenAI, a schema that admits undeclared keys, such as one with a
        ``dict`` field, still applies: vLLM does not enforce OpenAI's strict-mode
        rules, and its guided decoding honours ``additionalProperties``, so a map
        keeps its value type. Only a ``BaseModel`` subclass has a native translation.
        """
        return native_output_model(output_schema) is not None


class VLLMChatModelSetup(OpenAIChatModelSetup):
    """Settings for a chat model served by vLLM.

    Behaves like :class:`OpenAIChatModelSetup` with one difference: ``model``
    is required and has no default, because a vLLM server only serves the
    model(s) it was started with — there is no meaningful universal default.
    The value must match the model name announced by the server (see
    ``vllm serve <model>``, or query ``GET /v1/models``).
    """

    def __init__(self, *, model: str | None = None, **kwargs: Any) -> None:
        """Init method."""
        if not model or not model.strip():
            msg = (
                "model is required for vLLM: it must match the model name served "
                "by the vLLM server (see `vllm serve <model>` or GET /v1/models)."
            )
            raise ValueError(msg)
        super().__init__(model=model, **kwargs)
