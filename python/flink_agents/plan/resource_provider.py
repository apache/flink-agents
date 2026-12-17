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
import json
from abc import ABC, abstractmethod
from typing import TYPE_CHECKING, Any, Dict

from pydantic import BaseModel, ConfigDict, Field, model_validator

from flink_agents.api.resource import (
    Resource,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
    SerializableResource,
)
from flink_agents.api.resource_context import ResourceContext
from flink_agents.plan.configuration import AgentConfiguration

if TYPE_CHECKING:
    from flink_agents.plan.resource.java.java_resource_adapter import (
        JavaResourceAdapter,
    )


def get_resource_class(module_path: str, class_name: str) -> type[Resource]:
    """Load a Python resource class by module and class name."""
    module = importlib.import_module(module_path)
    return getattr(module, class_name)


class ResourceProvider(BaseModel, ABC):
    """Resource provider that carries resource meta to crate
     Resource object in runtime.

    Attributes:
    ----------
    name : str
        The name of the resource
    type : ResourceType
        The type of the resource
    """

    name: str
    type: ResourceType

    @abstractmethod
    def provide(
        self, resource_context: ResourceContext, config: AgentConfiguration
    ) -> Resource:
        """Create resource in runtime.

        Parameters
        ----------
        resource_context : ResourceContext
            The context for the resource.

        config : AgentConfiguration
            Configuration for Flink Agents.
        """


class SerializableResourceProvider(ResourceProvider, ABC):
    """Resource Provider that carries Resource object or serialized object.

    Attributes:
    ----------
    module : str
        The module name of the resource.
    clazz : str
        The class name of the resource.
    resource : Optional[SerializableResource]
        The original or deserialized instance, excluded from the serialized plan.
    """

    module: str
    clazz: str
    resource: SerializableResource | None = Field(exclude=True, default=None)

    def provide(
        self, resource_context: ResourceContext, config: AgentConfiguration
    ) -> Resource:
        """Reuse the resource instance and bind it to the current context."""
        if self.resource is None:
            self.resource = self._deserialize_resource()
        self.resource.resource_context = resource_context
        return self.resource

    @abstractmethod
    def _deserialize_resource(self) -> SerializableResource:
        """Restore the resource from its serialized plan representation."""


# Resolve the placeholder locally, regardless of which language wrote the plan.
_BUILT_IN_TOOLS = {
    ResourceName.Tool.BASH: "flink_agents.plan.tools.bash.bash_tool.BashTool",
    ResourceName.Tool.LOAD_SKILL: "flink_agents.runtime.skill.skill_tools.LoadSkillTool",
    ResourceName.Tool.VECTOR_STORE_SEARCH: (
        "flink_agents.plan.tools.vector_store_search_tool.VectorStoreSearchTool"
    ),
}


class PythonResourceProvider(ResourceProvider):
    """Create a Python resource from its declaration."""

    descriptor: ResourceDescriptor

    @model_validator(mode="after")
    def _validate_language(self) -> "PythonResourceProvider":
        if self.descriptor.language != "python":
            msg = "PythonResourceProvider requires a Python descriptor"
            raise ValueError(msg)
        return self

    @staticmethod
    def get(
        name: str,
        descriptor: ResourceDescriptor,
        resource_type: ResourceType | None = None,
    ) -> "PythonResourceProvider":
        """Create PythonResourceProvider instance."""
        if descriptor.language != "python":
            msg = "PythonResourceProvider requires a Python descriptor"
            raise ValueError(msg)
        if (
            resource_type is None
            and descriptor.target_clazz in _BUILT_IN_TOOLS
            and not descriptor.target_module
        ):
            resource_type = ResourceType.TOOL
        if resource_type is None:
            resource_type = get_resource_class(
                descriptor.target_module, descriptor.target_clazz
            ).resource_type()
        return PythonResourceProvider(
            name=name, type=resource_type, descriptor=descriptor
        )

    def provide(
        self, resource_context: ResourceContext, config: AgentConfiguration
    ) -> Resource:
        """Create resource in runtime."""
        if self.type == ResourceType.TOOL and not self.descriptor.target_module:
            return _provide_builtin_tool(
                self.name, self.descriptor, resource_context, config
            )
        cls = get_resource_class(
            self.descriptor.target_module, self.descriptor.target_clazz
        )
        return _instantiate(cls, self.descriptor, resource_context, config)


def _provide_builtin_tool(
    name: str,
    descriptor: ResourceDescriptor,
    resource_context: ResourceContext,
    config: AgentConfiguration,
) -> Resource:
    implementation = _BUILT_IN_TOOLS.get(descriptor.target_clazz)
    if implementation is None:
        raise NotImplementedError(_unsupported_java_tool(name, descriptor.target_clazz))
    module, clazz = implementation.rsplit(".", 1)
    return _instantiate(
        get_resource_class(module, clazz), descriptor, resource_context, config
    )


def _instantiate(
    cls: type[Resource],
    descriptor: ResourceDescriptor,
    resource_context: ResourceContext,
    config: AgentConfiguration,
) -> Resource:
    kwargs = dict(config.get_config_data_by_prefix(cls.__name__))
    kwargs.update(descriptor.arguments)
    return cls(**kwargs, resource_context=resource_context)


class PythonSerializableResourceProvider(SerializableResourceProvider):
    """Resource Provider that carries Resource object or serialized object.

    Attributes:
    ----------
    serialized : Dict[str, Any]
        serialized resource object
    """

    serialized: Dict[str, Any]

    @staticmethod
    def from_resource(
        name: str, resource: SerializableResource
    ) -> "PythonSerializableResourceProvider":
        """Create PythonSerializableResourceProvider from SerializableResource."""
        return PythonSerializableResourceProvider(
            name=name,
            type=resource.resource_type(),
            serialized=resource.model_dump(),
            module=resource.__module__,
            clazz=resource.__class__.__name__,
            resource=resource,
        )

    def _deserialize_resource(self) -> SerializableResource:
        module = importlib.import_module(self.module)
        clazz = getattr(module, self.clazz)
        return clazz.model_validate(self.serialized)


JAVA_RESOURCE_MAPPING: dict[ResourceType, str] = {
    ResourceType.CHAT_MODEL: "flink_agents.plan.resource.java.java_chat_model.JavaChatModelSetup",
    ResourceType.CHAT_MODEL_CONNECTION: "flink_agents.plan.resource.java.java_chat_model.JavaChatModelConnection",
    ResourceType.EMBEDDING_MODEL: "flink_agents.plan.resource.java.java_embedding_model.JavaEmbeddingModelSetup",
    ResourceType.EMBEDDING_MODEL_CONNECTION: "flink_agents.plan.resource.java.java_embedding_model.JavaEmbeddingModelConnection",
    ResourceType.VECTOR_STORE: "flink_agents.plan.resource.java.java_vector_store.JavaVectorStore",
    ResourceType.MCP_SERVER: "flink_agents.plan.resource.java.java_mcp.JavaMCPServer",
}


def get_java_resource_wrapper(
    resource_type: ResourceType, resource: Any, adapter: "JavaResourceAdapter"
) -> type[Resource]:
    """Select a wrapper after the Java cache has resolved the actual resource."""
    if (
        resource_type == ResourceType.VECTOR_STORE
        and adapter.supportsCollectionManagement(resource)
    ):
        from flink_agents.plan.resource.java.java_vector_store import (
            JavaCollectionManageableVectorStore,
        )

        return JavaCollectionManageableVectorStore

    class_path = JAVA_RESOURCE_MAPPING.get(resource_type)
    if not class_path:
        msg = f"No Java resource mapping found for {resource_type.value}"
        raise ValueError(msg)
    return get_resource_class(*class_path.rsplit(".", 1))


class JavaResourceProvider(ResourceProvider):
    """Carry a Java implementation declaration and select its Plan wrapper."""

    descriptor: ResourceDescriptor
    _j_resource_adapter: Any = None

    @model_validator(mode="after")
    def _validate_language(self) -> "JavaResourceProvider":
        if self.descriptor.language != "java":
            msg = "JavaResourceProvider requires a Java descriptor"
            raise ValueError(msg)
        return self

    @staticmethod
    def get(
        name: str, descriptor: ResourceDescriptor, resource_type: ResourceType
    ) -> "JavaResourceProvider":
        """Create a Java provider without loading the target class in Python."""
        if descriptor.language != "java":
            msg = "JavaResourceProvider requires a Java descriptor"
            raise ValueError(msg)
        # AGENT descriptors are compiled into subagent plans, so the resource is
        # built from the descriptor instead of wrapping a Java instance and has
        # no JAVA_RESOURCE_MAPPING entry.
        if resource_type == ResourceType.TOOL:
            if descriptor.target_clazz not in _BUILT_IN_TOOLS:
                raise ValueError(_unsupported_java_tool(name, descriptor.target_clazz))
        elif resource_type not in JAVA_RESOURCE_MAPPING and resource_type not in {
            ResourceType.AGENT
        }:
            msg = f"Unsupported Java resource type: {resource_type}"
            raise ValueError(msg)
        return JavaResourceProvider(
            name=name, type=resource_type, descriptor=descriptor
        )

    def provide(
        self, resource_context: ResourceContext, config: AgentConfiguration
    ) -> Resource:
        """Create resource in runtime."""
        if self.type == ResourceType.TOOL:
            return _provide_builtin_tool(
                self.name, self.descriptor, resource_context, config
            )
        if not self._j_resource_adapter:
            err_msg = "java resource adapter is not set"
            raise RuntimeError(err_msg)
        if self.type == ResourceType.AGENT:
            return self._j_resource_adapter.create_subagent_resource(
                self.descriptor, resource_context
            )
        j_resource = self._j_resource_adapter.getResource(self.name, self.type.value)

        wrapper = get_java_resource_wrapper(
            self.type, j_resource, self._j_resource_adapter
        )
        return wrapper(
            **self.descriptor.arguments,
            resource_context=resource_context,
            j_resource=j_resource,
            j_resource_adapter=self._j_resource_adapter,
        )

    def set_java_resource_adapter(self, j_resource_adapter: Any) -> None:
        """Set java resource adapter for java resource initialization."""
        self._j_resource_adapter = j_resource_adapter


def _unsupported_java_tool(name: str, java_class: str) -> str:
    return (
        f"Cannot load Java tool '{name}' in Python. No built-in Python tool matches"
        f" '{java_class}'. For custom logic, register a FunctionTool."
    )


class JavaSerializableResourceProvider(SerializableResourceProvider):
    """Restore supported Java plan resources without importing Java classes."""

    model_config = ConfigDict(serialize_by_alias=True)
    serialized_resource: str = Field(alias="serializedResource")

    _j_resource_adapter: Any = None

    def set_java_resource_adapter(self, adapter: Any) -> None:
        """Custom tools and prompts need their Java instance to execute."""
        self._j_resource_adapter = adapter

    def _deserialize_resource(self) -> SerializableResource:
        if self.type == ResourceType.TOOL and self.clazz == (
            "org.apache.flink.agents.plan.tools.FunctionTool"
        ):
            from flink_agents.plan.tools.function_tool import FunctionTool

            return FunctionTool.from_java(json.loads(self.serialized_resource))
        if self.type == ResourceType.HOOK:
            from flink_agents.plan.function import read_function
            from flink_agents.plan.hook import Hook

            data = json.loads(self.serialized_resource)
            return Hook(function=read_function(data["function"]))
        if self.type == ResourceType.SKILLS and self.clazz == (
            "org.apache.flink.agents.api.skills.Skills"
        ):
            from flink_agents.api.skills import Skills

            return Skills.model_validate_json(self.serialized_resource)
        if self.type == ResourceType.PROMPT and self.clazz == (
            "org.apache.flink.agents.api.prompt.Prompt$LocalPrompt"
        ):
            from flink_agents.api.prompts.prompt import LocalPrompt

            return LocalPrompt.model_validate_json(self.serialized_resource)
        if (
            self.type in (ResourceType.TOOL, ResourceType.PROMPT)
            and self._j_resource_adapter is not None
        ):
            return self._j_resource_adapter.get_resource_proxy(self.name, self.type)
        msg = f"Unsupported Java serializable resource: {self.clazz}"
        raise NotImplementedError(msg)


def is_python_owned(provider: ResourceProvider) -> bool:
    """Whether this resource is constructed by the Python runtime."""
    return isinstance(
        provider, PythonResourceProvider | PythonSerializableResourceProvider
    )
