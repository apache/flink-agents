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
import json
from typing import get_args, get_type_hints

import pytest

from flink_agentic_streams.api.events.chat_event import (
    ChatRequestEvent,
    ChatResponseEvent,
)
from flink_agentic_streams.api.events.context_retrieval_event import (
    ContextRetrievalRequestEvent,
    ContextRetrievalResponseEvent,
)
from flink_agentic_streams.api.events.decision_event import (
    DecisionRequestEvent,
    DecisionResponseEvent,
)
from flink_agentic_streams.api.events.event import InputEvent, OutputEvent
from flink_agentic_streams.api.events.tool_event import (
    ToolRequestEvent,
    ToolResponseEvent,
)
from flink_agentic_streams.api.resource import ResourceName, ResourceType
from flink_agentic_streams.api.stability import Deprecated, Experimental, Stable
from flink_agentic_streams.api.yaml import aliases
from flink_agentic_streams.api.yaml.aliases import (
    CLAZZ_ALIASES,
    EVENT_ALIASES,
    _Alias,
    resolve_clazz,
    resolve_event_type,
)
from flink_agentic_streams.api.yaml.specs import export


def test_alias_lifecycle_is_scoped_to_each_mapping(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    chat = ResourceType.CHAT_MODEL
    connection = ResourceType.CHAT_MODEL_CONNECTION
    definitions = {
        chat: {
            "python": {
                "sample": _Alias(
                    "sample.Setup",
                    Stable(since="1.0.0"),
                    Deprecated(since="1.2.0"),
                    replacement="new_sample",
                ),
            },
            "java": {"sample": _Alias("org.Setup", Experimental(since="1.1.0"))},
        },
        connection: {
            "python": {
                "sample": _Alias("sample.Connection", Experimental(in_progress=True))
            },
        },
    }
    monkeypatch.setattr(aliases, "_CLAZZ_ALIAS_DEFINITIONS", definitions)
    monkeypatch.setattr(aliases, "CLAZZ_ALIASES", aliases._alias_targets())
    assert resolve_clazz("sample", chat) == "sample.Setup"
    assert resolve_clazz("sample", chat, "java") == "org.Setup"
    assert resolve_clazz("sample", connection) == "sample.Connection"

    assert json.loads(export())["x-clazz-aliases"] == {
        "chat_model": {
            "python": {
                "sample": {
                    "x-stability": "stable",
                    "x-since": "1.0.0",
                    "deprecated": True,
                    "x-deprecated-since": "1.2.0",
                    "x-replacement": "new_sample",
                }
            },
            "java": {"sample": {"x-stability": "experimental", "x-since": "1.1.0"}},
        },
        "chat_model_connection": {
            "python": {"sample": {"x-stability": "experimental", "x-in-progress": True}}
        },
    }


def test_azure_openai_alias_lifecycle() -> None:
    metadata = json.loads(export())["x-clazz-aliases"]
    for resource in ("chat_model_connection", "chat_model"):
        for language in ("python", "java"):
            assert metadata[resource][language]["azure_openai"] == {
                "x-stability": "stable",
                "x-since": "1.0.0",
            }


def test_litellm_router_alias_lifecycle() -> None:
    metadata = json.loads(export())["x-clazz-aliases"]
    for resource in ("chat_model_connection", "chat_model"):
        assert metadata[resource]["python"]["litellm_router"] == {
            "x-stability": "experimental",
            "x-since": "1.0.0",
        }
        assert "litellm_router" not in metadata[resource]["java"]


@pytest.mark.parametrize("alias", ["elasticsearch", "opensearch"])
def test_search_store_alias_lifecycle(alias: str) -> None:
    metadata = json.loads(export())["x-clazz-aliases"]
    assert metadata["vector_store"]["java"][alias] == {
        "x-stability": "experimental",
        "x-since": "1.0.0",
    }
    hints = get_type_hints(ResourceName.VectorStore.Java, include_extras=True)
    assert get_args(hints[f"{alias.upper()}_VECTOR_STORE"]) == (
        str,
        Experimental(since="1.0.0"),
    )


def test_chroma_alias_lifecycle() -> None:
    metadata = json.loads(export())["x-clazz-aliases"]
    assert metadata["vector_store"]["python"]["chroma"] == {
        "x-stability": "experimental",
        "x-since": "1.0.0",
    }
    hints = get_type_hints(ResourceName.VectorStore, include_extras=True)
    assert get_args(hints["CHROMA_VECTOR_STORE"]) == (
        str,
        Experimental(since="1.0.0"),
    )


def test_s3_vectors_alias_lifecycle() -> None:
    metadata = json.loads(export())["x-clazz-aliases"]
    assert metadata["vector_store"]["java"]["s3_vectors"] == {
        "x-stability": "experimental",
        "x-since": "1.0.0",
    }
    hints = get_type_hints(ResourceName.VectorStore.Java, include_extras=True)
    assert get_args(hints["S3_VECTORS_VECTOR_STORE"]) == (
        str,
        Experimental(since="1.0.0"),
    )


@pytest.mark.parametrize(
    ("stability", "deprecated", "message"),
    [
        (Stable(since=""), None, "requires x-since"),
        (Experimental(), None, "requires x-since"),
        (Experimental(in_progress="false"), None, "x-in-progress"),
        (Experimental(since="1.0.0", in_progress=0), None, "x-in-progress"),
        (Experimental(since="1.0.0", in_progress=True), None, "must omit x-since"),
        (Experimental(since="1.0.0"), Deprecated(since="1.1.0"), "only a stable"),
        (Stable(since="1.0.0"), Deprecated(since=""), "requires x-deprecated-since"),
    ],
)
def test_invalid_alias_lifecycle(
    monkeypatch: pytest.MonkeyPatch,
    stability: Stable | Experimental,
    deprecated: Deprecated | None,
    message: str,
) -> None:
    entry = _Alias("sample.Setup", stability, deprecated)
    monkeypatch.setattr(
        aliases,
        "_CLAZZ_ALIAS_DEFINITIONS",
        {ResourceType.CHAT_MODEL: {"java": {"sample": entry}}},
    )
    with pytest.raises(ValueError, match=message) as error:
        export()
    assert str(error.value).startswith("x-clazz-aliases.chat_model.java.sample: ")


def test_invalid_event_alias_reports_name(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(
        aliases,
        "_EVENT_ALIAS_DEFINITIONS",
        {"start": _Alias("sample.Event", Experimental())},
    )
    with pytest.raises(ValueError, match=r"x-event-aliases\.start: .*requires x-since"):
        export()


def _is_plan_named_placeholder(
    resource_type: ResourceType, lang: str, alias: str
) -> bool:
    """Whether the entry resolves to a declaration placeholder, not a class path.

    Only the model router declaration carries a placeholder; the plan names the
    built-in implementation class when it builds the providers. The ``mcp`` alias
    resolves directly to the built-in implementation, because ``type`` already
    fixes the language.
    """
    return (resource_type, lang, alias) in {
        (ResourceType.MODEL_ROUTER, "python", "router"),
        (ResourceType.MODEL_ROUTER, "java", "router"),
    }


def test_event_aliases_map_to_real_event_types() -> None:
    assert EVENT_ALIASES["input"] == InputEvent.EVENT_TYPE
    assert EVENT_ALIASES["output"] == OutputEvent.EVENT_TYPE
    assert EVENT_ALIASES["chat_request"] == ChatRequestEvent.EVENT_TYPE
    assert EVENT_ALIASES["chat_response"] == ChatResponseEvent.EVENT_TYPE
    assert resolve_event_type("decision_request") == DecisionRequestEvent.EVENT_TYPE
    assert resolve_event_type("decision_response") == DecisionResponseEvent.EVENT_TYPE
    assert EVENT_ALIASES["tool_request"] == ToolRequestEvent.EVENT_TYPE
    assert EVENT_ALIASES["tool_response"] == ToolResponseEvent.EVENT_TYPE
    assert (
        EVENT_ALIASES["context_retrieval_request"]
        == ContextRetrievalRequestEvent.EVENT_TYPE
    )
    assert (
        EVENT_ALIASES["context_retrieval_response"]
        == ContextRetrievalResponseEvent.EVENT_TYPE
    )


def test_resolve_event_type_replaces_alias() -> None:
    assert resolve_event_type("input") == InputEvent.EVENT_TYPE


def test_resolve_event_type_passes_through_custom() -> None:
    assert resolve_event_type("my_custom_event") == "my_custom_event"


def test_clazz_aliases_are_strings_with_dots() -> None:
    assert CLAZZ_ALIASES
    for resource_type, lang_map in CLAZZ_ALIASES.items():
        assert isinstance(resource_type, ResourceType)
        assert lang_map, f"empty lang map for {resource_type}"
        for lang, bucket in lang_map.items():
            assert bucket, f"empty alias bucket for ({resource_type}, {lang})"
            for alias, fqn in bucket.items():
                assert isinstance(alias, str)
                assert isinstance(fqn, str)
                if _is_plan_named_placeholder(resource_type, lang, alias):
                    assert fqn == ResourceName.ModelRouter.MODEL_ROUTER
                    continue
                assert "." in fqn, (
                    f"alias {alias!r} -> {fqn!r} in ({resource_type}, {lang}) is "
                    "not a qualified name"
                )


def test_resolve_clazz_replaces_alias_per_resource_type() -> None:
    # Same short name resolves differently per resource type
    conn = resolve_clazz("ollama", ResourceType.CHAT_MODEL_CONNECTION)
    setup = resolve_clazz("ollama", ResourceType.CHAT_MODEL)
    embed_conn = resolve_clazz("ollama", ResourceType.EMBEDDING_MODEL_CONNECTION)
    assert conn.endswith("OllamaChatModelConnection")
    assert setup.endswith("OllamaChatModelSetup")
    assert embed_conn.endswith("OllamaEmbeddingModelConnection")


def test_resolve_clazz_resolves_mcp_alias_per_language() -> None:
    # `type` fixes the language, so each bucket names the built-in implementation
    # for its language directly.
    assert (
        resolve_clazz("mcp", ResourceType.MCP_SERVER)
        == "flink_agentic_streams.integrations.mcp.mcp.MCPServer"
    )
    assert (
        resolve_clazz("mcp", ResourceType.MCP_SERVER, "java")
        == "org.apache.flink.agenticstreams.integrations.mcp.MCPServer"
    )


def test_resolve_clazz_passes_through_fqn() -> None:
    assert (
        resolve_clazz("my.custom.Klass", ResourceType.CHAT_MODEL) == "my.custom.Klass"
    )


def test_resolve_clazz_rejects_alias_for_other_language() -> None:
    with pytest.raises(
        ValueError, match=r"Unknown Java alias 'dashscope' for chat_model_connection"
    ):
        resolve_clazz("dashscope", ResourceType.CHAT_MODEL_CONNECTION, "java")
    with pytest.raises(
        ValueError, match=r"Unknown Python alias 'gemini' for chat_model_connection"
    ):
        resolve_clazz("gemini", ResourceType.CHAT_MODEL_CONNECTION, "python")


def test_resolve_clazz_rejects_unknown_alias() -> None:
    with pytest.raises(
        ValueError, match=r"Unknown Python alias 'ollmaa' for chat_model_connection"
    ):
        resolve_clazz("ollmaa", ResourceType.CHAT_MODEL_CONNECTION)


def test_clazz_aliases_have_per_language_buckets() -> None:
    for resource_type, lang_map in CLAZZ_ALIASES.items():
        assert "python" in lang_map, f"missing python bucket for {resource_type}"
        # Java bucket optional; some resource types are Python-only
        for lang, bucket in lang_map.items():
            assert bucket, f"empty bucket for ({resource_type}, {lang})"
            for alias, fqn in bucket.items():
                assert isinstance(alias, str)
                assert isinstance(fqn, str)
                if _is_plan_named_placeholder(resource_type, lang, alias):
                    assert fqn == ResourceName.ModelRouter.MODEL_ROUTER
                    continue
                assert "." in fqn


def test_resolve_clazz_dispatches_on_language() -> None:
    py = resolve_clazz("ollama", ResourceType.CHAT_MODEL_CONNECTION, "python")
    java = resolve_clazz("ollama", ResourceType.CHAT_MODEL_CONNECTION, "java")
    assert "OllamaChatModelConnection" in py
    assert "OllamaChatModelConnection" in java
    # Java FQN starts with `org.apache.flink.agenticstreams`
    assert java.startswith("org.apache.flink.agenticstreams")
    assert py.startswith("flink_agentic_streams")


def test_watsonx_aliases_resolve_for_java_and_python() -> None:
    assert (
        resolve_clazz("watsonx", ResourceType.CHAT_MODEL_CONNECTION, "python")
        == ResourceName.ChatModel.WATSONX_CONNECTION
    )
    assert (
        resolve_clazz("watsonx", ResourceType.CHAT_MODEL, "python")
        == ResourceName.ChatModel.WATSONX_SETUP
    )
    assert (
        resolve_clazz("watsonx", ResourceType.CHAT_MODEL_CONNECTION, "java")
        == ResourceName.ChatModel.Java.WATSONX_CONNECTION
    )
    assert (
        resolve_clazz("watsonx", ResourceType.CHAT_MODEL, "java")
        == ResourceName.ChatModel.Java.WATSONX_SETUP
    )


def test_resolve_clazz_default_language_is_python() -> None:
    default = resolve_clazz("ollama", ResourceType.CHAT_MODEL_CONNECTION)
    explicit = resolve_clazz("ollama", ResourceType.CHAT_MODEL_CONNECTION, "python")
    assert default == explicit


def test_resolve_clazz_covers_chat_model_vllm_in_both_languages() -> None:
    assert resolve_clazz("vllm", ResourceType.CHAT_MODEL_CONNECTION).endswith(
        "vllm_chat_model.VLLMChatModelConnection"
    )
    assert resolve_clazz("vllm", ResourceType.CHAT_MODEL).endswith(
        "vllm_chat_model.VLLMChatModelSetup"
    )
    # Like `azure_openai`, the Java and Python simple names collide
    # (VLLMChatModelConnection); pin both the package and the class so a Java entry
    # that lost its `.Java` suffix and resolved to the Python class fails here.
    java_conn = resolve_clazz("vllm", ResourceType.CHAT_MODEL_CONNECTION, "java")
    assert java_conn.startswith("org.apache.flink.agenticstreams")
    assert java_conn.endswith("VLLMChatModelConnection")
    java_setup = resolve_clazz("vllm", ResourceType.CHAT_MODEL, "java")
    assert java_setup.startswith("org.apache.flink.agenticstreams")
    assert java_setup.endswith("VLLMChatModelSetup")


def test_resolve_clazz_covers_chat_model_java_gemini_and_azure_openai() -> None:
    assert resolve_clazz("gemini", ResourceType.CHAT_MODEL_CONNECTION, "java").endswith(
        "GeminiChatModelConnection"
    )
    assert resolve_clazz("gemini", ResourceType.CHAT_MODEL, "java").endswith(
        "GeminiChatModelSetup"
    )
    # `azure_openai` (like `vllm`) has colliding Java/Python simple names
    # (AzureOpenAIChatModelConnection); pin the package so a Java entry that lost
    # its `.Java` suffix and resolved to the Python class would fail here.
    azure_conn = resolve_clazz(
        "azure_openai", ResourceType.CHAT_MODEL_CONNECTION, "java"
    )
    assert azure_conn.startswith("org.apache.flink.agenticstreams")
    assert azure_conn.endswith("AzureOpenAIChatModelConnection")
    azure_setup = resolve_clazz("azure_openai", ResourceType.CHAT_MODEL, "java")
    assert azure_setup.startswith("org.apache.flink.agenticstreams")
    assert azure_setup.endswith("AzureOpenAIChatModelSetup")


def test_resolve_clazz_covers_vector_store_java_and_python() -> None:
    assert resolve_clazz("elasticsearch", ResourceType.VECTOR_STORE, "java") == (
        ResourceName.VectorStore.Java.ELASTICSEARCH_VECTOR_STORE
    )
    assert resolve_clazz("opensearch", ResourceType.VECTOR_STORE, "java").endswith(
        "OpenSearchVectorStore"
    )
    assert resolve_clazz("s3_vectors", ResourceType.VECTOR_STORE, "java").endswith(
        "S3VectorsVectorStore"
    )
    assert resolve_clazz("milvus", ResourceType.VECTOR_STORE, "java").endswith(
        "MilvusVectorStore"
    )
    assert resolve_clazz("pgvector", ResourceType.VECTOR_STORE, "java").endswith(
        "PgVectorVectorStore"
    )
    assert resolve_clazz("mem0", ResourceType.VECTOR_STORE, "python").endswith(
        "Mem0VectorStore"
    )


def test_resolve_clazz_covers_media_and_rerank_dashscope() -> None:
    assert resolve_clazz("dashscope", ResourceType.MEDIA_MODEL_CONNECTION).endswith(
        "dashscope_media_model.DashScopeMediaModelConnection"
    )
    assert resolve_clazz("dashscope", ResourceType.RERANK_MODEL_CONNECTION).endswith(
        "dashscope_rerank_model.DashScopeRerankModelConnection"
    )
    assert resolve_clazz("dashscope", ResourceType.RERANK_MODEL).endswith(
        "dashscope_rerank_model.DashScopeRerankModelSetup"
    )
    assert (
        resolve_clazz("dashscope_tts", ResourceType.MEDIA_MODEL, "python")
        == ResourceName.MediaModel.DASHSCOPE_SPEECH_SYNTHESIS_SETUP
    )
    assert (
        resolve_clazz("dashscope_asr", ResourceType.MEDIA_MODEL, "python")
        == ResourceName.MediaModel.DASHSCOPE_TRANSCRIPTION_SETUP
    )
    assert (
        resolve_clazz("dashscope_image", ResourceType.MEDIA_MODEL, "python")
        == ResourceName.MediaModel.DASHSCOPE_IMAGE_GENERATION_SETUP
    )
    assert (
        resolve_clazz("dashscope_video", ResourceType.MEDIA_MODEL, "python")
        == ResourceName.MediaModel.DASHSCOPE_VIDEO_GENERATION_SETUP
    )
    for alias in (
        "dashscope_tts",
        "dashscope_asr",
        "dashscope_image",
        "dashscope_video",
    ):
        with pytest.raises(
            ValueError, match=rf"Unknown Java alias {alias!r} for media_model"
        ):
            resolve_clazz(alias, ResourceType.MEDIA_MODEL, "java")


def test_resolve_clazz_covers_embedding_model_openai_in_both_languages() -> None:
    assert resolve_clazz("openai", ResourceType.EMBEDDING_MODEL_CONNECTION).endswith(
        "openai_embedding_model.OpenAIEmbeddingModelConnection"
    )
    assert resolve_clazz("openai", ResourceType.EMBEDDING_MODEL).endswith(
        "openai_embedding_model.OpenAIEmbeddingModelSetup"
    )
    # The Java and Python simple names collide (OpenAIEmbeddingModelConnection); pin the
    # package so a Java entry that resolved to the Python class would fail here.
    java_conn = resolve_clazz("openai", ResourceType.EMBEDDING_MODEL_CONNECTION, "java")
    assert java_conn.startswith("org.apache.flink.agenticstreams")
    assert java_conn.endswith("OpenAIEmbeddingModelConnection")
    java_setup = resolve_clazz("openai", ResourceType.EMBEDDING_MODEL, "java")
    assert java_setup.startswith("org.apache.flink.agenticstreams")
    assert java_setup.endswith("OpenAIEmbeddingModelSetup")


def test_java_router_placeholder_passes_through() -> None:
    """The Java router alias value is a declaration placeholder, not a class path."""
    assert (
        resolve_clazz(
            ResourceName.ModelRouter.Java.MODEL_ROUTER,
            ResourceType.MODEL_ROUTER,
            "python",
        )
        == ResourceName.ModelRouter.Java.MODEL_ROUTER
    )
    assert (
        resolve_clazz(
            ResourceName.ModelRouter.Java.MODEL_ROUTER,
            ResourceType.MODEL_ROUTER,
            "java",
        )
        == ResourceName.ModelRouter.Java.MODEL_ROUTER
    )


def test_resolve_clazz_covers_model_router_in_both_languages() -> None:
    assert (
        resolve_clazz("router", ResourceType.MODEL_ROUTER, "python")
        == ResourceName.ModelRouter.MODEL_ROUTER
    )
    assert (
        resolve_clazz("router", ResourceType.MODEL_ROUTER, "java")
        == ResourceName.ModelRouter.Java.MODEL_ROUTER
    )
    # The section name already identifies the resource, and a bare unknown alias is
    # rejected rather than passed through.
    with pytest.raises(
        ValueError, match=r"Unknown Python alias 'model_router' for model_router"
    ):
        resolve_clazz("model_router", ResourceType.MODEL_ROUTER, "python")
    with pytest.raises(
        ValueError, match=r"Unknown Java alias 'model_router' for model_router"
    ):
        resolve_clazz("model_router", ResourceType.MODEL_ROUTER, "java")


def test_custom_java_resource_class_passes_through() -> None:
    assert (
        resolve_clazz("custom.models.Chat", ResourceType.CHAT_MODEL, "java")
        == "custom.models.Chat"
    )
