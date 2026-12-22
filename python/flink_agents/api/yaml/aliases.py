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
"""Static alias tables for the YAML loader.

Two tables:
- ``EVENT_ALIASES`` maps short event names to ``EVENT_TYPE`` constants.
- ``CLAZZ_ALIASES`` maps short provider names to fully-qualified class
  paths. The bucket is keyed on the resource type *and* the
  implementation language so the same alias (``ollama``) can refer to
  different classes across sections and languages.

A class name that matches an alias resolves to its registered class path.
A name containing a dot is treated as a fully-qualified custom class name
and passes through unchanged. Any other alias miss is rejected, which
catches typos and aliases that belong only to the other language. Java
classes in the default package are not supported.

For Java resources, the loader resolves the alias to the Java FQN and
creates a JavaResourceDescriptor. Plan selects the execution wrapper.

The ``router`` alias is the entry that is not a class path: its declaration
carries a placeholder (``ResourceName.ModelRouter.MODEL_ROUTER``, in both
languages), and the plan names the built-in implementation class. The ``mcp``
alias resolves directly to the built-in implementation for the declared
language.
"""

from dataclasses import dataclass
from typing import Annotated, Dict

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.events.event_type import EventType
from flink_agents.api.resource import ResourceName, ResourceType
from flink_agents.api.stability import (
    Deprecated,
    Experimental,
    Internal,
    Stable,
    internal,
)
from flink_agents.api.yaml import Language
from flink_agents.api.yaml._lifecycle import _lifecycle_metadata


@dataclass(frozen=True)
class _Alias:
    """Lifecycle of the YAML name in its mapping, independent of the target."""

    target: str
    stability: Stable | Experimental
    deprecated: Deprecated | None = None
    replacement: str | None = None


# TODO: Remove plain string support once all event and resource aliases use _Alias.
_EVENT_ALIAS_DEFINITIONS: dict[str, str | _Alias] = {
    "input": EventType.InputEvent,
    "output": EventType.OutputEvent,
    "chat_request": EventType.ChatRequestEvent,
    "chat_response": EventType.ChatResponseEvent,
    "decision_request": EventType.DecisionRequestEvent,
    "decision_response": EventType.DecisionResponseEvent,
    "tool_request": EventType.ToolRequestEvent,
    "tool_response": EventType.ToolResponseEvent,
    "context_retrieval_request": EventType.ContextRetrievalRequestEvent,
    "context_retrieval_response": EventType.ContextRetrievalResponseEvent,
}

_CLAZZ_ALIAS_DEFINITIONS: dict[ResourceType, dict[str, dict[str, str | _Alias]]] = {
    ResourceType.CHAT_MODEL_CONNECTION: {
        "python": {
            "ollama": ResourceName.ChatModel.OLLAMA_CONNECTION,
            "openai": ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION,
            "anthropic": ResourceName.ChatModel.ANTHROPIC_CONNECTION,
            "dashscope": ResourceName.ChatModel.DASHSCOPE_CONNECTION,
            "azure_openai": _Alias(
                ResourceName.ChatModel.AZURE_OPENAI_CONNECTION, Stable(since=V1_0_0)
            ),
            "vllm": ResourceName.ChatModel.VLLM_CONNECTION,
            "watsonx": ResourceName.ChatModel.WATSONX_CONNECTION,
        },
        "java": {
            "ollama": ResourceName.ChatModel.Java.OLLAMA_CONNECTION,
            "openai_completions": ResourceName.ChatModel.Java.OPENAI_COMPLETIONS_CONNECTION,
            "openai_responses": ResourceName.ChatModel.Java.OPENAI_RESPONSES_CONNECTION,
            "anthropic": ResourceName.ChatModel.Java.ANTHROPIC_CONNECTION,
            "gemini": ResourceName.ChatModel.Java.GEMINI_CONNECTION,
            "azure_openai": _Alias(
                ResourceName.ChatModel.Java.AZURE_OPENAI_CONNECTION,
                Stable(since=V1_0_0),
            ),
            "bedrock": ResourceName.ChatModel.Java.BEDROCK_CONNECTION,
            "vllm": ResourceName.ChatModel.Java.VLLM_CONNECTION,
            "watsonx": ResourceName.ChatModel.Java.WATSONX_CONNECTION,
        },
    },
    ResourceType.CHAT_MODEL: {
        "python": {
            "ollama": ResourceName.ChatModel.OLLAMA_SETUP,
            "openai": ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP,
            "anthropic": ResourceName.ChatModel.ANTHROPIC_SETUP,
            "dashscope": ResourceName.ChatModel.DASHSCOPE_SETUP,
            "azure_openai": _Alias(
                ResourceName.ChatModel.AZURE_OPENAI_SETUP, Stable(since=V1_0_0)
            ),
            "vllm": ResourceName.ChatModel.VLLM_SETUP,
            "watsonx": ResourceName.ChatModel.WATSONX_SETUP,
        },
        "java": {
            "ollama": ResourceName.ChatModel.Java.OLLAMA_SETUP,
            "openai_completions": ResourceName.ChatModel.Java.OPENAI_COMPLETIONS_SETUP,
            "openai_responses": ResourceName.ChatModel.Java.OPENAI_RESPONSES_SETUP,
            "anthropic": ResourceName.ChatModel.Java.ANTHROPIC_SETUP,
            "gemini": ResourceName.ChatModel.Java.GEMINI_SETUP,
            "azure_openai": _Alias(
                ResourceName.ChatModel.Java.AZURE_OPENAI_SETUP, Stable(since=V1_0_0)
            ),
            "bedrock": ResourceName.ChatModel.Java.BEDROCK_SETUP,
            "vllm": ResourceName.ChatModel.Java.VLLM_SETUP,
            "watsonx": ResourceName.ChatModel.Java.WATSONX_SETUP,
        },
    },
    ResourceType.DECISION_MODEL_CONNECTION: {
        "python": {
            "typesafe": ResourceName.DecisionModel.TYPESAFE_CONNECTION,
            "openai": ResourceName.DecisionModel.OPENAI_CONNECTION,
        },
    },
    ResourceType.DECISION_MODEL: {
        "python": {
            "typesafe": ResourceName.DecisionModel.TYPESAFE_SETUP,
            "openai": ResourceName.DecisionModel.OPENAI_SETUP,
        },
    },
    ResourceType.EMBEDDING_MODEL_CONNECTION: {
        "python": {
            "ollama": ResourceName.EmbeddingModel.OLLAMA_CONNECTION,
            "openai": ResourceName.EmbeddingModel.OPENAI_CONNECTION,
            "dashscope": ResourceName.EmbeddingModel.DASHSCOPE_CONNECTION,
        },
        "java": {
            "ollama": ResourceName.EmbeddingModel.Java.OLLAMA_CONNECTION,
            "bedrock": ResourceName.EmbeddingModel.Java.BEDROCK_CONNECTION,
            "openai": ResourceName.EmbeddingModel.Java.OPENAI_CONNECTION,
        },
    },
    ResourceType.EMBEDDING_MODEL: {
        "python": {
            "ollama": ResourceName.EmbeddingModel.OLLAMA_SETUP,
            "openai": ResourceName.EmbeddingModel.OPENAI_SETUP,
            "dashscope": ResourceName.EmbeddingModel.DASHSCOPE_SETUP,
        },
        "java": {
            "ollama": ResourceName.EmbeddingModel.Java.OLLAMA_SETUP,
            "bedrock": ResourceName.EmbeddingModel.Java.BEDROCK_SETUP,
            "openai": ResourceName.EmbeddingModel.Java.OPENAI_SETUP,
        },
    },
    ResourceType.VECTOR_STORE: {
        "python": {
            "chroma": ResourceName.VectorStore.CHROMA_VECTOR_STORE,
            "mem0": ResourceName.VectorStore.MEM0_VECTOR_STORE,
        },
        "java": {
            "elasticsearch": ResourceName.VectorStore.Java.ELASTICSEARCH_VECTOR_STORE,
            "opensearch": ResourceName.VectorStore.Java.OPENSEARCH_VECTOR_STORE,
            "s3_vectors": ResourceName.VectorStore.Java.S3_VECTORS_VECTOR_STORE,
            "milvus": ResourceName.VectorStore.Java.MILVUS_VECTOR_STORE,
            "pgvector": ResourceName.VectorStore.Java.PGVECTOR_VECTOR_STORE,
        },
    },
    ResourceType.MCP_SERVER: {
        # Each bucket names the built-in implementation for its language directly:
        # `type` already fixes the language, so no placeholder step is needed.
        "python": {
            "mcp": "flink_agents.integrations.mcp.mcp.MCPServer",
        },
        "java": {
            "mcp": "org.apache.flink.agents.integrations.mcp.MCPServer",
        },
    },
    ResourceType.MODEL_ROUTER: {
        "python": {
            "router": ResourceName.ModelRouter.MODEL_ROUTER,
        },
        "java": {
            "router": ResourceName.ModelRouter.Java.MODEL_ROUTER,
        },
    },
    ResourceType.MEDIA_MODEL: {
        "python": {
            "dashscope_tts": ResourceName.MediaModel.DASHSCOPE_SPEECH_SYNTHESIS_SETUP,
            "dashscope_asr": ResourceName.MediaModel.DASHSCOPE_TRANSCRIPTION_SETUP,
            "dashscope_image": ResourceName.MediaModel.DASHSCOPE_IMAGE_GENERATION_SETUP,
            "dashscope_video": ResourceName.MediaModel.DASHSCOPE_VIDEO_GENERATION_SETUP,
        },
    },
    ResourceType.MEDIA_MODEL_CONNECTION: {
        "python": {
            "dashscope": ResourceName.MediaModel.DASHSCOPE_CONNECTION,
        },
    },
    ResourceType.RERANK_MODEL_CONNECTION: {
        "python": {
            "dashscope": ResourceName.RerankModel.DASHSCOPE_CONNECTION,
        },
    },
    ResourceType.RERANK_MODEL: {
        "python": {
            "dashscope": ResourceName.RerankModel.DASHSCOPE_SETUP,
        },
    },
}


def _targets(entries: dict[str, str | _Alias]) -> dict[str, str]:
    return {
        name: entry.target if isinstance(entry, _Alias) else entry
        for name, entry in entries.items()
    }


def _alias_targets() -> dict[ResourceType, dict[str, dict[str, str]]]:
    return {
        resource_type: {
            language: _targets(entries) for language, entries in languages.items()
        }
        for resource_type, languages in _CLAZZ_ALIAS_DEFINITIONS.items()
    }


EVENT_ALIASES: Annotated[Dict[str, str], Internal()] = _targets(
    _EVENT_ALIAS_DEFINITIONS
)
CLAZZ_ALIASES: Annotated[Dict[ResourceType, Dict[str, Dict[str, str]]], Internal()] = (
    _alias_targets()
)


def _alias_metadata(entries: dict[str, str | _Alias], path: str) -> dict[str, object]:
    return {
        name: _lifecycle_metadata(
            entry.stability, entry.deprecated, entry.replacement, path=f"{path}.{name}"
        )
        for name, entry in entries.items()
        if isinstance(entry, _Alias)
    }


def _event_alias_metadata() -> dict[str, object]:
    return _alias_metadata(_EVENT_ALIAS_DEFINITIONS, "x-event-aliases")


def _clazz_alias_metadata() -> dict[str, dict[str, dict[str, object]]]:
    """Include only mappings with an explicit lifecycle declaration."""
    result: dict[str, dict[str, dict[str, object]]] = {}
    for resource_type, languages in _CLAZZ_ALIAS_DEFINITIONS.items():
        for language, entries in languages.items():
            path = f"x-clazz-aliases.{resource_type.value}.{language}"
            if metadata := _alias_metadata(entries, path):
                result.setdefault(resource_type.value, {})[language] = metadata
    return result


@internal
def resolve_event_type(name: str) -> str:
    """Replace an event alias with its fully-qualified event type string,
    or pass through if no alias matches.
    """
    return EVENT_ALIASES.get(name, name)


@internal
def resolve_clazz(
    name: str, resource_type: ResourceType, language: Language = "python"
) -> str:
    """Resolve a YAML ``clazz`` value for ``(resource_type, language)``.

    If ``name`` matches an alias, return the mapped class name. Otherwise, if
    it contains ``.``, treat it as a fully-qualified custom class name and pass
    it through. Otherwise reject it as an unknown alias. This also rejects a
    short alias registered only for the other language. Java classes in the
    default package are not supported.

    The ``router`` alias returns the declaration placeholder instead of a class
    path; see the module docstring. The ``mcp`` alias returns the built-in
    implementation class for the declared language directly.
    """
    bucket = CLAZZ_ALIASES.get(resource_type, {}).get(language, {})
    resolved = bucket.get(name)
    if resolved is not None:
        return resolved
    if "." in name or name == ResourceName.ModelRouter.Java.MODEL_ROUTER:
        # The Java router alias resolves to this declaration placeholder; the plan
        # names the implementation class, so it is not a class path.
        return name
    msg = f"Unknown {language.capitalize()} alias {name!r} for {resource_type.value}"
    raise ValueError(msg)
