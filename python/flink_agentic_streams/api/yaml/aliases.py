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

from collections.abc import Mapping
from dataclasses import dataclass
from typing import Annotated, Dict

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.resource import ResourceName, ResourceType
from flink_agentic_streams.api.stability import (
    Deprecated,
    Experimental,
    Internal,
    Stable,
    internal,
)
from flink_agentic_streams.api.yaml import Language
from flink_agentic_streams.api.yaml._lifecycle import _lifecycle_metadata


@dataclass(frozen=True)
class _Alias:
    """Lifecycle of the YAML name in its mapping, independent of the target."""

    target: str
    stability: Stable | Experimental
    deprecated: Deprecated | None = None
    replacement: str | None = None


_EVENT_ALIAS_DEFINITIONS: dict[str, _Alias] = {
    "input": _Alias(EventType.InputEvent, Stable(since=V1_0_0)),
    "output": _Alias(EventType.OutputEvent, Stable(since=V1_0_0)),
    "chat_request": _Alias(EventType.ChatRequestEvent, Stable(since=V1_0_0)),
    "chat_response": _Alias(EventType.ChatResponseEvent, Stable(since=V1_0_0)),
    "decision_request": _Alias(
        EventType.DecisionRequestEvent, Experimental(since=V1_0_0)
    ),
    "decision_response": _Alias(
        EventType.DecisionResponseEvent, Experimental(since=V1_0_0)
    ),
    "tool_request": _Alias(EventType.ToolRequestEvent, Stable(since=V1_0_0)),
    "tool_response": _Alias(EventType.ToolResponseEvent, Stable(since=V1_0_0)),
    "context_retrieval_request": _Alias(
        EventType.ContextRetrievalRequestEvent, Stable(since=V1_0_0)
    ),
    "context_retrieval_response": _Alias(
        EventType.ContextRetrievalResponseEvent, Stable(since=V1_0_0)
    ),
}

_CLAZZ_ALIAS_DEFINITIONS: dict[ResourceType, dict[str, dict[str, _Alias]]] = {
    ResourceType.CHAT_MODEL_CONNECTION: {
        "python": {
            "ollama": _Alias(
                ResourceName.ChatModel.OLLAMA_CONNECTION, Stable(since=V1_0_0)
            ),
            "openai": _Alias(
                ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION,
                Stable(since=V1_0_0),
            ),
            "anthropic": _Alias(
                ResourceName.ChatModel.ANTHROPIC_CONNECTION, Stable(since=V1_0_0)
            ),
            "dashscope": _Alias(
                ResourceName.ChatModel.DASHSCOPE_CONNECTION, Stable(since=V1_0_0)
            ),
            "litellm_router": _Alias(
                ResourceName.ChatModel.LITELLM_ROUTER_CONNECTION,
                Experimental(since=V1_0_0),
            ),
            "azure_openai": _Alias(
                ResourceName.ChatModel.AZURE_OPENAI_CONNECTION, Stable(since=V1_0_0)
            ),
            "vllm": _Alias(
                ResourceName.ChatModel.VLLM_CONNECTION, Stable(since=V1_0_0)
            ),
            "watsonx": _Alias(
                ResourceName.ChatModel.WATSONX_CONNECTION, Stable(since=V1_0_0)
            ),
        },
        "java": {
            "ollama": _Alias(
                ResourceName.ChatModel.Java.OLLAMA_CONNECTION, Stable(since=V1_0_0)
            ),
            "openai_completions": _Alias(
                ResourceName.ChatModel.Java.OPENAI_COMPLETIONS_CONNECTION,
                Stable(since=V1_0_0),
            ),
            "openai_responses": _Alias(
                ResourceName.ChatModel.Java.OPENAI_RESPONSES_CONNECTION,
                Stable(since=V1_0_0),
            ),
            "anthropic": _Alias(
                ResourceName.ChatModel.Java.ANTHROPIC_CONNECTION, Stable(since=V1_0_0)
            ),
            "gemini": _Alias(
                ResourceName.ChatModel.Java.GEMINI_CONNECTION, Stable(since=V1_0_0)
            ),
            "azure_openai": _Alias(
                ResourceName.ChatModel.Java.AZURE_OPENAI_CONNECTION,
                Stable(since=V1_0_0),
            ),
            "bedrock": _Alias(
                ResourceName.ChatModel.Java.BEDROCK_CONNECTION, Stable(since=V1_0_0)
            ),
            "vllm": _Alias(
                ResourceName.ChatModel.Java.VLLM_CONNECTION, Stable(since=V1_0_0)
            ),
            "watsonx": _Alias(
                ResourceName.ChatModel.Java.WATSONX_CONNECTION, Stable(since=V1_0_0)
            ),
        },
    },
    ResourceType.CHAT_MODEL: {
        "python": {
            "ollama": _Alias(ResourceName.ChatModel.OLLAMA_SETUP, Stable(since=V1_0_0)),
            "openai": _Alias(
                ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP, Stable(since=V1_0_0)
            ),
            "anthropic": _Alias(
                ResourceName.ChatModel.ANTHROPIC_SETUP, Stable(since=V1_0_0)
            ),
            "dashscope": _Alias(
                ResourceName.ChatModel.DASHSCOPE_SETUP, Stable(since=V1_0_0)
            ),
            "litellm_router": _Alias(
                ResourceName.ChatModel.LITELLM_ROUTER_SETUP, Experimental(since=V1_0_0)
            ),
            "azure_openai": _Alias(
                ResourceName.ChatModel.AZURE_OPENAI_SETUP, Stable(since=V1_0_0)
            ),
            "vllm": _Alias(ResourceName.ChatModel.VLLM_SETUP, Stable(since=V1_0_0)),
            "watsonx": _Alias(
                ResourceName.ChatModel.WATSONX_SETUP, Stable(since=V1_0_0)
            ),
        },
        "java": {
            "ollama": _Alias(
                ResourceName.ChatModel.Java.OLLAMA_SETUP, Stable(since=V1_0_0)
            ),
            "openai_completions": _Alias(
                ResourceName.ChatModel.Java.OPENAI_COMPLETIONS_SETUP,
                Stable(since=V1_0_0),
            ),
            "openai_responses": _Alias(
                ResourceName.ChatModel.Java.OPENAI_RESPONSES_SETUP, Stable(since=V1_0_0)
            ),
            "anthropic": _Alias(
                ResourceName.ChatModel.Java.ANTHROPIC_SETUP, Stable(since=V1_0_0)
            ),
            "gemini": _Alias(
                ResourceName.ChatModel.Java.GEMINI_SETUP, Stable(since=V1_0_0)
            ),
            "azure_openai": _Alias(
                ResourceName.ChatModel.Java.AZURE_OPENAI_SETUP, Stable(since=V1_0_0)
            ),
            "bedrock": _Alias(
                ResourceName.ChatModel.Java.BEDROCK_SETUP, Stable(since=V1_0_0)
            ),
            "vllm": _Alias(
                ResourceName.ChatModel.Java.VLLM_SETUP, Stable(since=V1_0_0)
            ),
            "watsonx": _Alias(
                ResourceName.ChatModel.Java.WATSONX_SETUP, Stable(since=V1_0_0)
            ),
        },
    },
    ResourceType.DECISION_MODEL_CONNECTION: {
        "python": {
            "typesafe": _Alias(
                ResourceName.DecisionModel.TYPESAFE_CONNECTION,
                Experimental(since=V1_0_0),
            ),
            "openai": _Alias(
                ResourceName.DecisionModel.OPENAI_CONNECTION, Experimental(since=V1_0_0)
            ),
        },
    },
    ResourceType.DECISION_MODEL: {
        "python": {
            "typesafe": _Alias(
                ResourceName.DecisionModel.TYPESAFE_SETUP, Experimental(since=V1_0_0)
            ),
            "openai": _Alias(
                ResourceName.DecisionModel.OPENAI_SETUP, Experimental(since=V1_0_0)
            ),
        },
    },
    ResourceType.EMBEDDING_MODEL_CONNECTION: {
        "python": {
            "ollama": _Alias(
                ResourceName.EmbeddingModel.OLLAMA_CONNECTION, Stable(since=V1_0_0)
            ),
            "openai": _Alias(
                ResourceName.EmbeddingModel.OPENAI_CONNECTION, Stable(since=V1_0_0)
            ),
            "dashscope": _Alias(
                ResourceName.EmbeddingModel.DASHSCOPE_CONNECTION, Stable(since=V1_0_0)
            ),
        },
        "java": {
            "ollama": _Alias(
                ResourceName.EmbeddingModel.Java.OLLAMA_CONNECTION, Stable(since=V1_0_0)
            ),
            "bedrock": _Alias(
                ResourceName.EmbeddingModel.Java.BEDROCK_CONNECTION,
                Stable(since=V1_0_0),
            ),
            "openai": _Alias(
                ResourceName.EmbeddingModel.Java.OPENAI_CONNECTION, Stable(since=V1_0_0)
            ),
        },
    },
    ResourceType.EMBEDDING_MODEL: {
        "python": {
            "ollama": _Alias(
                ResourceName.EmbeddingModel.OLLAMA_SETUP, Stable(since=V1_0_0)
            ),
            "openai": _Alias(
                ResourceName.EmbeddingModel.OPENAI_SETUP, Stable(since=V1_0_0)
            ),
            "dashscope": _Alias(
                ResourceName.EmbeddingModel.DASHSCOPE_SETUP, Stable(since=V1_0_0)
            ),
        },
        "java": {
            "ollama": _Alias(
                ResourceName.EmbeddingModel.Java.OLLAMA_SETUP, Stable(since=V1_0_0)
            ),
            "bedrock": _Alias(
                ResourceName.EmbeddingModel.Java.BEDROCK_SETUP, Stable(since=V1_0_0)
            ),
            "openai": _Alias(
                ResourceName.EmbeddingModel.Java.OPENAI_SETUP, Stable(since=V1_0_0)
            ),
        },
    },
    ResourceType.VECTOR_STORE: {
        "python": {
            "chroma": _Alias(
                ResourceName.VectorStore.CHROMA_VECTOR_STORE,
                Experimental(since=V1_0_0),
            ),
            "mem0": _Alias(
                ResourceName.VectorStore.MEM0_VECTOR_STORE, Experimental(since=V1_0_0)
            ),
        },
        "java": {
            "elasticsearch": _Alias(
                ResourceName.VectorStore.Java.ELASTICSEARCH_VECTOR_STORE,
                Experimental(since=V1_0_0),
            ),
            "opensearch": _Alias(
                ResourceName.VectorStore.Java.OPENSEARCH_VECTOR_STORE,
                Experimental(since=V1_0_0),
            ),
            "s3_vectors": _Alias(
                ResourceName.VectorStore.Java.S3_VECTORS_VECTOR_STORE,
                Experimental(since=V1_0_0),
            ),
            "milvus": _Alias(
                ResourceName.VectorStore.Java.MILVUS_VECTOR_STORE,
                Experimental(since=V1_0_0),
            ),
            "pgvector": _Alias(
                ResourceName.VectorStore.Java.PGVECTOR_VECTOR_STORE,
                Experimental(since=V1_0_0),
            ),
        },
    },
    ResourceType.MCP_SERVER: {
        # Each bucket names the built-in implementation for its language directly:
        # `type` already fixes the language, so no placeholder step is needed.
        "python": {
            "mcp": _Alias(
                "flink_agentic_streams.integrations.mcp.mcp.MCPServer", Stable(since=V1_0_0)
            ),
        },
        "java": {
            "mcp": _Alias(
                "org.apache.flink.agenticstreams.integrations.mcp.MCPServer",
                Stable(since=V1_0_0),
            ),
        },
    },
    ResourceType.MODEL_ROUTER: {
        "python": {
            "router": _Alias(
                ResourceName.ModelRouter.MODEL_ROUTER, Experimental(since=V1_0_0)
            ),
        },
        "java": {
            "router": _Alias(
                ResourceName.ModelRouter.Java.MODEL_ROUTER, Experimental(since=V1_0_0)
            ),
        },
    },
    ResourceType.MEDIA_MODEL: {
        "python": {
            "dashscope_tts": _Alias(
                ResourceName.MediaModel.DASHSCOPE_SPEECH_SYNTHESIS_SETUP,
                Experimental(since=V1_0_0),
            ),
            "dashscope_asr": _Alias(
                ResourceName.MediaModel.DASHSCOPE_TRANSCRIPTION_SETUP,
                Experimental(since=V1_0_0),
            ),
            "dashscope_image": _Alias(
                ResourceName.MediaModel.DASHSCOPE_IMAGE_GENERATION_SETUP,
                Experimental(since=V1_0_0),
            ),
            "dashscope_video": _Alias(
                ResourceName.MediaModel.DASHSCOPE_VIDEO_GENERATION_SETUP,
                Experimental(since=V1_0_0),
            ),
        },
    },
    ResourceType.MEDIA_MODEL_CONNECTION: {
        "python": {
            "dashscope": _Alias(
                ResourceName.MediaModel.DASHSCOPE_CONNECTION, Experimental(since=V1_0_0)
            ),
        },
    },
    ResourceType.RERANK_MODEL_CONNECTION: {
        "python": {
            "dashscope": _Alias(
                ResourceName.RerankModel.DASHSCOPE_CONNECTION,
                Experimental(since=V1_0_0),
            ),
        },
    },
    ResourceType.RERANK_MODEL: {
        "python": {
            "dashscope": _Alias(
                ResourceName.RerankModel.DASHSCOPE_SETUP, Experimental(since=V1_0_0)
            ),
        },
    },
}


def _targets(entries: Mapping[str, _Alias]) -> dict[str, str]:
    return {name: entry.target for name, entry in entries.items()}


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


def _alias_metadata(entries: Mapping[str, _Alias], path: str) -> dict[str, object]:
    return {
        name: _lifecycle_metadata(
            entry.stability, entry.deprecated, entry.replacement, path=f"{path}.{name}"
        )
        for name, entry in entries.items()
    }


def _event_alias_metadata() -> dict[str, object]:
    return _alias_metadata(_EVENT_ALIAS_DEFINITIONS, "x-event-aliases")


def _clazz_alias_metadata() -> dict[str, dict[str, dict[str, object]]]:
    return {
        resource_type.value: {
            language: _alias_metadata(
                entries, f"x-clazz-aliases.{resource_type.value}.{language}"
            )
            for language, entries in languages.items()
        }
        for resource_type, languages in _CLAZZ_ALIAS_DEFINITIONS.items()
    }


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
