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
import importlib
from abc import ABC, abstractmethod
from enum import Enum
from typing import TYPE_CHECKING, Annotated, Any, ClassVar, Dict, Literal, Type

from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    PrivateAttr,
    ValidationError,
    model_validator,
)
from typing_extensions import Self

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.resource_configuration import _sanitize_validation_error
from flink_agents.api.resource_context import ResourceContext
from flink_agents.api.stability import Experimental, Stable, experimental

if TYPE_CHECKING:
    from flink_agents.api.metric_group import MetricGroup


class ResourceType(Enum):
    """Type enum of resource.

    Currently, support chat_model, decision_model, tool, embedding_model,
    vector_store, media_model, media_model_connection, rerank_model,
    rerank_model_connection, prompt, mcp_server, skills, model_router, agent.
    """

    CHAT_MODEL = "chat_model"
    CHAT_MODEL_CONNECTION = "chat_model_connection"
    DECISION_MODEL = "decision_model"
    DECISION_MODEL_CONNECTION = "decision_model_connection"
    TOOL = "tool"
    EMBEDDING_MODEL = "embedding_model"
    EMBEDDING_MODEL_CONNECTION = "embedding_model_connection"
    VECTOR_STORE = "vector_store"
    MEDIA_MODEL = "media_model"
    MEDIA_MODEL_CONNECTION = "media_model_connection"
    RERANK_MODEL = "rerank_model"
    RERANK_MODEL_CONNECTION = "rerank_model_connection"
    PROMPT = "prompt"
    MCP_SERVER = "mcp_server"
    SKILLS = "skills"
    MODEL_ROUTER = "model_router"
    AGENT = "agent"

    # Keep enum assignments unannotated so type checkers infer their literal values.
    if not TYPE_CHECKING:
        RERANK_MODEL: Annotated[str, Experimental(since=V1_0_0)]
        RERANK_MODEL_CONNECTION: Annotated[str, Experimental(since=V1_0_0)]


def check_model_name_collision(
    name: str, resource_type: ResourceType, resources: dict
) -> None:
    """Chat models and routers share the name used by chat requests."""
    counterpart = {
        ResourceType.CHAT_MODEL: ResourceType.MODEL_ROUTER,
        ResourceType.MODEL_ROUTER: ResourceType.CHAT_MODEL,
    }.get(resource_type)
    if counterpart is not None and name in resources.get(counterpart, {}):
        msg = f"Resource '{name}' cannot name both a chat model and a model router."
        raise ValueError(msg)


class Resource(BaseModel, ABC):
    """Base abstract class of all kinds of resources, includes chat model,
    prompt, tools and so on.

    Resource extends BaseModel only for decreasing the complexity of attribute
    declaration of subclasses, this not represents Resource object is serializable.

    Attributes:
    ----------
    resource_context : ResourceContext
        Get other resource object declared in the same Agent. The first argument is
        resource name and the second argument is resource type.
    """

    model_config = ConfigDict(arbitrary_types_allowed=True)
    resource_context: ResourceContext | None = Field(exclude=True, default=None)

    # The metric group bound to this resource, injected in RunnerContext#get_resource
    _metric_group: "MetricGroup | None" = PrivateAttr(default=None)

    def __init__(self, /, **data: Any) -> None:
        """Validate resource arguments without retaining values in errors."""
        error = None
        try:
            super().__init__(**data)
        except ValidationError as exc:
            error = _sanitize_validation_error(exc)
        if error is not None:
            raise error from None

    @classmethod
    def model_validate(cls, obj: Any, **kwargs: Any) -> Self:
        """Validate a resource without retaining values in errors."""
        error = None
        try:
            return super().model_validate(obj, **kwargs)
        except ValidationError as exc:
            error = _sanitize_validation_error(exc)
        raise error from None

    @classmethod
    def model_validate_json(
        cls, json_data: str | bytes | bytearray, **kwargs: Any
    ) -> Self:
        """Validate resource JSON without retaining values in errors."""
        error = None
        try:
            return super().model_validate_json(json_data, **kwargs)
        except ValidationError as exc:
            error = _sanitize_validation_error(exc)
        raise error from None

    @classmethod
    def model_validate_strings(cls, obj: Any, **kwargs: Any) -> Self:
        """Validate resource strings without retaining values in errors."""
        error = None
        try:
            return super().model_validate_strings(obj, **kwargs)
        except ValidationError as exc:
            error = _sanitize_validation_error(exc)
        raise error from None

    @classmethod
    @abstractmethod
    def resource_type(cls) -> ResourceType:
        """Return resource type of class."""

    def set_metric_group(self, metric_group: "MetricGroup") -> None:
        """Set the metric group for this resource.

        Parameters
        ----------
        metric_group : MetricGroup
            The metric group to bind.
        """
        self._metric_group = metric_group

    @property
    def metric_group(self) -> "MetricGroup | None":
        """Get the bound metric group.

        Returns:
        -------
        MetricGroup | None
            The bound metric group, or None if not set.
        """
        return self._metric_group

    def open(self) -> None:
        """Open the resource."""

    def close(self) -> None:
        """Close the resource."""


class SerializableResource(Resource, ABC):
    """Resource which is serializable."""

    @model_validator(mode="after")
    def validate_serializable(self) -> "SerializableResource":
        """Ensure resource is serializable."""
        self.model_dump_json()
        return self


MODEL_ROUTER_PLACEHOLDER = "MODEL_ROUTER_PLACEHOLDER"


class ResourceDescriptor(BaseModel):
    """Descriptor for Resource instances, storing metadata for serialization and
    instantiation.

    Attributes:
        target_module: The module name of the resource class.
        target_clazz: The class name of the resource.
        arguments: Dictionary containing resource initialization parameters.
    """

    _clazz: Type[Resource] = None
    language: Literal["python", "java"] = "python"
    _default_language: ClassVar[str] = "python"
    target_module: str
    target_clazz: str
    arguments: Dict[str, Any]

    def __init__(
        self,
        /,
        *,
        clazz: str | None = None,
        target_module: str | None = None,
        target_clazz: str | None = None,
        arguments: Dict[str, Any] | None = None,
        language: str | None = None,
        **kwargs: Any,
    ) -> None:
        """Initialize ResourceDescriptor.

        Args:
            clazz: The fully qualified name of the resource implementation, including
                    module and class.
            target_module: The module name of the resource class.
            target_clazz: The class name of the resource.
            arguments: Dictionary containing resource initialization parameters.
            language: Serialized implementation language; must match this descriptor.
            **kwargs: Additional keywords arguments for resource initialization,
            will merge into arguments.

        Usage:
            descriptor = ResourceDescriptor(clazz="flink_agents.integrations.chat_models
                                            .ollama_chat_model.OllamaChatModelConnection",
                                            param1="value1",
                                            param2="value2")
        """
        language = language or self._default_language
        if language != self._default_language:
            msg = "Use the descriptor class matching the resource language"
            raise ValueError(msg)
        if clazz is not None:
            if language == "java" or clazz in _PLACEHOLDERS:
                target_module, target_clazz = "", clazz
            else:
                target_module, separator, target_clazz = clazz.rpartition(".")
                if not separator or not target_module or not target_clazz:
                    msg = "Expected a Python module.ClassName"
                    raise ValueError(msg)

        if target_clazz is None or target_module is None:
            msg = "The fully qualified name of the resource must be specified"
            raise ValueError(msg)

        args = {}
        if arguments is not None:
            args.update(arguments)
        args.update(kwargs)

        super().__init__(
            language=language,
            target_module=target_module,
            target_clazz=target_clazz,
            arguments=args,
        )

    @model_validator(mode="wrap")
    @classmethod
    def _restore_language(cls, value: Any, handler: Any) -> "ResourceDescriptor":
        if (
            cls is ResourceDescriptor
            and isinstance(value, dict)
            and value.get("language") == "java"
        ):
            return JavaResourceDescriptor.model_validate(value)
        return handler(value)

    @model_validator(mode="after")
    def _validate_target(self) -> "ResourceDescriptor":
        if not self.target_clazz.strip():
            msg = "Resource class must not be empty"
            raise ValueError(msg)
        if self.language == "java" and self.target_module:
            msg = "Java resources require a full class name and an empty module"
            raise ValueError(msg)
        if (
            self.language == "python"
            and not self.target_module.strip()
            and self.target_clazz not in _PLACEHOLDERS
        ):
            msg = "Python resources require a module"
            raise ValueError(msg)
        return self

    @property
    def clazz(self) -> Type[Resource]:
        """Get the class of the resource."""
        if self.language != "python":
            msg = "A Java resource class can only be loaded by the Java provider"
            raise TypeError(msg)
        if self._clazz is None:
            module = importlib.import_module(self.target_module)
            self._clazz = getattr(module, self.target_clazz)
        return self._clazz

    def __eq__(self, other: object) -> bool:
        """Compare ResourceDescriptor objects, ignoring private _clazz field.

        This ensures that deserialized objects (with _clazz=None) can be compared
        equal to runtime objects (with _clazz set) as long as their serializable
        fields match.
        """
        if not isinstance(other, ResourceDescriptor):
            return False
        return (
            self.language == other.language
            and self.target_module == other.target_module
            and self.target_clazz == other.target_clazz
            and self.arguments == other.arguments
        )

    def __hash__(self) -> int:
        """Generate hash for ResourceDescriptor."""
        return hash(
            (
                self.language,
                self.target_module,
                self.target_clazz,
                tuple(sorted(self.arguments.items())),
            )
        )


class JavaResourceDescriptor(ResourceDescriptor):
    """Declare a Java implementation without importing a Python wrapper class."""

    language: Literal["java"] = "java"
    _default_language: ClassVar[str] = "java"


def get_resource_class(module_path: str, class_name: str) -> Type[Resource]:
    """Get Resource class from separate module path and class name.

    Args:
        module_path: Python module path (e.g., 'your.module.path').
        class_name: Class name (e.g., 'YourResourceClass').

    Returns:
        The Resource class type.
    """
    module = importlib.import_module(module_path)
    return getattr(module, class_name)


class ResourceName:
    """Hierarchical resource class names for pointing a resource implementation in
    ResourceDescriptor.

    Structure:
        - Python implementation: ResourceType.PROVIDER_RESOURCEKIND
        - Java implementation: ResourceType.Java.PROVIDER_RESOURCEKIND

    Example usage:
        # Python implementation
        ResourceName.ChatModel.OLLAMA_CONNECTION
        ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP

        # Java implementation
        ResourceName.ChatModel.Java.OLLAMA_CONNECTION
    """

    class ChatModel:
        """ChatModel resource names."""

        # Anthropic
        ANTHROPIC_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.anthropic.anthropic_chat_model.AnthropicChatModelConnection"
        )
        ANTHROPIC_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.anthropic.anthropic_chat_model.AnthropicChatModelSetup"
        )

        # Azure OpenAI
        AZURE_OPENAI_CONNECTION = "flink_agents.integrations.chat_models.azure.azure_openai_chat_model.AzureOpenAIChatModelConnection"
        AZURE_OPENAI_SETUP = "flink_agents.integrations.chat_models.azure.azure_openai_chat_model.AzureOpenAIChatModelSetup"

        # Ollama
        OLLAMA_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.ollama_chat_model.OllamaChatModelConnection"
        )
        OLLAMA_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.ollama_chat_model.OllamaChatModelSetup"
        )

        # OpenAI
        OPENAI_COMPLETIONS_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.openai.openai_chat_model.OpenAIChatModelConnection"
        )
        OPENAI_COMPLETIONS_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.openai.openai_chat_model.OpenAIChatModelSetup"
        )

        # DashScope
        DASHSCOPE_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.dashscope_chat_model.DashScopeChatModelConnection"
        )
        DASHSCOPE_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.dashscope_chat_model.DashScopeChatModelSetup"
        )

        # vLLM (OpenAI-compatible)
        VLLM_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.vllm.vllm_chat_model.VLLMChatModelConnection"
        )
        VLLM_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.vllm.vllm_chat_model.VLLMChatModelSetup"
        )

        # Watsonx
        WATSONX_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.watsonx.watsonx_chat_model.WatsonxChatModelConnection"
        )
        WATSONX_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.chat_models.watsonx.watsonx_chat_model.WatsonxChatModelSetup"
        )

        class Java:
            """Java implementations of ChatModel."""

            # Anthropic
            ANTHROPIC_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicChatModelConnection"
            )
            ANTHROPIC_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.anthropic.AnthropicChatModelSetup"
            )

            # Bedrock
            BEDROCK_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.bedrock.BedrockChatModelConnection"
            )
            BEDROCK_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.bedrock.BedrockChatModelSetup"
            )

            # Gemini
            GEMINI_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.gemini.GeminiChatModelConnection"
            )
            GEMINI_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.gemini.GeminiChatModelSetup"
            )

            # Ollama
            OLLAMA_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.ollama.OllamaChatModelConnection"
            )
            OLLAMA_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.ollama.OllamaChatModelSetup"
            )

            # OpenAI Completions
            OPENAI_COMPLETIONS_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.openai.OpenAICompletionsConnection"
            )
            OPENAI_COMPLETIONS_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.openai.OpenAICompletionsSetup"
            )

            OPENAI_RESPONSES_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.openai.OpenAIResponsesModelConnection"
            )
            OPENAI_RESPONSES_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.openai.OpenAIResponsesModelSetup"
            )

            # Azure OpenAI
            AZURE_OPENAI_CONNECTION = "org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAIChatModelConnection"
            AZURE_OPENAI_SETUP = "org.apache.flink.agents.integrations.chatmodels.openai.AzureOpenAIChatModelSetup"

            # vLLM (OpenAI-compatible)
            VLLM_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.openai.VLLMChatModelConnection"
            )
            VLLM_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.openai.VLLMChatModelSetup"
            )

            # IBM watsonx.ai
            WATSONX_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.watsonx.WatsonxChatModelConnection"
            )
            WATSONX_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.chatmodels.watsonx.WatsonxChatModelSetup"
            )

    class DecisionModel:
        """Python implementations of DecisionModel."""

        TYPESAFE_CONNECTION: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.decision_models.typesafe_decision_model.TypeSafeDecisionModelConnection"
        )
        TYPESAFE_SETUP: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.decision_models.typesafe_decision_model.TypeSafeDecisionModelSetup"
        )
        OPENAI_CONNECTION: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.decision_models.openai_decision_model.OpenAIDecisionModelConnection"
        )
        OPENAI_SETUP: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.decision_models.openai_decision_model.OpenAIDecisionModelSetup"
        )

    class EmbeddingModel:
        """EmbeddingModel resource names."""

        # Ollama
        OLLAMA_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.embedding_models.local.ollama_embedding_model.OllamaEmbeddingModelConnection"
        )
        OLLAMA_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.embedding_models.local.ollama_embedding_model.OllamaEmbeddingModelSetup"
        )

        # OpenAI
        OPENAI_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.embedding_models.openai_embedding_model.OpenAIEmbeddingModelConnection"
        )
        OPENAI_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.embedding_models.openai_embedding_model.OpenAIEmbeddingModelSetup"
        )

        # DashScope
        DASHSCOPE_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.embedding_models.dashscope_embedding_model.DashScopeEmbeddingModelConnection"
        )
        DASHSCOPE_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
            "flink_agents.integrations.embedding_models.dashscope_embedding_model.DashScopeEmbeddingModelSetup"
        )

        class Java:
            """Java implementations of EmbeddingModel."""

            # Ollama
            OLLAMA_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.embeddingmodels.ollama.OllamaEmbeddingModelConnection"
            )
            OLLAMA_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.embeddingmodels.ollama.OllamaEmbeddingModelSetup"
            )

            # Bedrock
            BEDROCK_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.embeddingmodels.bedrock.BedrockEmbeddingModelConnection"
            )
            BEDROCK_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.embeddingmodels.bedrock.BedrockEmbeddingModelSetup"
            )

            # OpenAI
            OPENAI_CONNECTION: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.embeddingmodels.openai.OpenAIEmbeddingModelConnection"
            )
            OPENAI_SETUP: Annotated[str, Stable(since=V1_0_0)] = (
                "org.apache.flink.agents.integrations.embeddingmodels.openai.OpenAIEmbeddingModelSetup"
            )

    @experimental(since=V1_0_0)
    class Tool:
        """Language-neutral tool identifiers resolved by the runtime provider."""

        BASH = "BASH_TOOL_PLACEHOLDER"
        LOAD_SKILL = "LOAD_SKILL_TOOL_PLACEHOLDER"
        VECTOR_STORE_SEARCH = "VECTOR_STORE_SEARCH_PLACEHOLDER"

    class VectorStore:
        """VectorStore resource names."""

        # Chroma
        CHROMA_VECTOR_STORE = "flink_agents.integrations.vector_stores.chroma.chroma_vector_store.ChromaVectorStore"

        # Mem0 (gateway to Mem0's native vector stores: pgvector, milvus, qdrant,
        # redis, ...)
        MEM0_VECTOR_STORE = "flink_agents.integrations.vector_stores.mem0.mem0_vector_store.Mem0VectorStore"

        class Java:
            """Java implementations of VectorStore."""

            # Elasticsearch
            ELASTICSEARCH_VECTOR_STORE = "org.apache.flink.agents.integrations.vectorstores.elasticsearch.ElasticsearchVectorStore"

            # Amazon OpenSearch (Serverless or Service domains)
            OPENSEARCH_VECTOR_STORE = "org.apache.flink.agents.integrations.vectorstores.opensearch.OpenSearchVectorStore"

            # Amazon S3 Vectors
            S3_VECTORS_VECTOR_STORE = "org.apache.flink.agents.integrations.vectorstores.s3vectors.S3VectorsVectorStore"

            # Milvus
            MILVUS_VECTOR_STORE = "org.apache.flink.agents.integrations.vectorstores.milvus.MilvusVectorStore"

            # PostgreSQL pgvector
            PGVECTOR_VECTOR_STORE = "org.apache.flink.agents.integrations.vectorstores.pgvector.PgVectorVectorStore"

    class ModelRouter:
        """ModelRouter resource names."""

        MODEL_ROUTER = "MODEL_ROUTER_PLACEHOLDER"

        class Java:
            """Java ModelRouter declaration.

            A placeholder, as in the Java API: the Java plan names the router
            resource class when it builds the agent plan.
            """

            MODEL_ROUTER = "MODEL_ROUTER_PLACEHOLDER"

    class MediaModel:
        """MediaModel resource names."""

        # DashScope
        DASHSCOPE_CONNECTION: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.media_models."
            "dashscope_media_model.DashScopeMediaModelConnection"
        )
        DASHSCOPE_SPEECH_SYNTHESIS_SETUP: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.media_models."
            "dashscope_media_model.DashScopeSpeechSynthesisModelSetup"
        )
        DASHSCOPE_TRANSCRIPTION_SETUP: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.media_models."
            "dashscope_media_model.DashScopeTranscriptionModelSetup"
        )
        DASHSCOPE_IMAGE_GENERATION_SETUP: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.media_models."
            "dashscope_media_model.DashScopeImageGenerationModelSetup"
        )
        DASHSCOPE_VIDEO_GENERATION_SETUP: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.media_models."
            "dashscope_media_model.DashScopeVideoGenerationModelSetup"
        )

    class RerankModel:
        """RerankModel resource names."""

        # DashScope
        DASHSCOPE_CONNECTION: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.rerank_models.dashscope_rerank_model.DashScopeRerankModelConnection"
        )
        DASHSCOPE_SETUP: Annotated[str, Experimental(since=V1_0_0)] = (
            "flink_agents.integrations.rerank_models.dashscope_rerank_model.DashScopeRerankModelSetup"
        )

    # MCP resource names
    MCP_SERVER: Annotated[str, Stable(since=V1_0_0)] = (
        "flink_agents.integrations.mcp.mcp.MCPServer"
    )


# Framework-owned resources can be declared without an implementation module.
_PLACEHOLDERS = frozenset(
    {
        MODEL_ROUTER_PLACEHOLDER,
        ResourceName.Tool.BASH,
        ResourceName.Tool.LOAD_SKILL,
        ResourceName.Tool.VECTOR_STORE_SEARCH,
    }
)
