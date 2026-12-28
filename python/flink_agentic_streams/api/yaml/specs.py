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
"""Pydantic schema for the declarative YAML API.

The models in this module define the file-level wire format. Pydantic
validation is the ground truth for the JSON Schema published in
docs/yaml-schema.json.
"""

import json
import sys
from enum import Enum
from typing import Annotated, Any, Dict, List, Literal

from pydantic import (
    BaseModel,
    BeforeValidator,
    ConfigDict,
    Field,
    PrivateAttr,
    RootModel,
    StrictBool,
    field_validator,
    model_validator,
)

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.chat_message import DataContentBlock
from flink_agentic_streams.api.hooks import ChatHookPoint, HookTarget, ToolHookPoint
from flink_agentic_streams.api.stability import Experimental, Internal, Stable, internal
from flink_agentic_streams.api.tools.tool_parameter_injection import (
    InjectedArg,
    ToolParameterSource,
    normalize_injected_args,
)
from flink_agentic_streams.api.yaml import Language as Language
from flink_agentic_streams.api.yaml._lifecycle import (
    _apply_field_lifecycles,
    _lifecycle_metadata,
    _YamlJsonSchemaGenerator,
)
from flink_agentic_streams.api.yaml.aliases import (
    _clazz_alias_metadata,
    _event_alias_metadata,
)


@internal
class DescriptorSpec(BaseModel):
    """Schema for any ResourceDescriptor-backed resource.

    Required: ``name`` and ``clazz``. ``type`` selects the implementation
    language (``"python"`` or ``"java"``; ``None`` means Python). All
    remaining fields are passed verbatim through the ``arguments`` mapping of
    ``ResourceDescriptor`` (or of the Java wrapper when ``type: java``), so they
    may match its constructor parameters; the forwarding and language-aware
    wrapping is done by ``loader._build_descriptor``.
    """

    model_config = ConfigDict(
        extra="allow", json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )

    name: str
    clazz: str
    type: Language | None = None


@internal
class InternalSubagentSpec(BaseModel):
    """Reference a child Agent in this file or already registered in the environment."""

    model_config = ConfigDict(
        extra="forbid",
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )

    name: str
    agent: Annotated[str, Field(pattern=r"\S")]
    description: str | None = None
    input_schema: Dict[str, Any] | None = None


def _parse_subagent(value: Any) -> Any:
    if isinstance(value, dict):
        spec = DescriptorSpec if "clazz" in value else InternalSubagentSpec
        return spec.model_validate(value)
    return value


SubagentSpec = Annotated[
    InternalSubagentSpec | DescriptorSpec,
    BeforeValidator(_parse_subagent),
    Internal(),
]


@internal
class MessageRole(str, Enum):
    """Role of a message in a chat conversation."""

    SYSTEM = "system"
    USER = "user"
    ASSISTANT = "assistant"
    TOOL = "tool"


@internal
class PromptMessage(BaseModel):
    """One message in a multi-turn prompt template.

    ``content`` is either text or a non-empty list of content blocks in the
    ``ChatMessage`` block format (``text``, ``image``, ``audio``, ``video`` or
    ``document``), so a prompt can carry media next to its text.
    """

    model_config = ConfigDict(
        extra="forbid", json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )

    role: MessageRole = MessageRole.USER
    content: str | Annotated[List[DataContentBlock], Field(min_length=1)]


@internal
class PromptSpec(BaseModel):
    """Declarative prompt: either a single ``text`` template or a list of
    role-tagged ``messages``. Exactly one of the two fields must be set.
    """

    model_config = ConfigDict(
        extra="forbid", json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )

    name: str
    text: str | None = None
    messages: List[PromptMessage] | None = None

    @model_validator(mode="after")
    def _require_exactly_one(self) -> "PromptSpec":
        # Treat empty string / empty list as "unset" so that ``text: ""`` and
        # ``messages: []`` are rejected rather than silently producing a
        # nonsense empty prompt at load time.
        if bool(self.text) == bool(self.messages):
            msg = "prompt must define exactly one non-empty 'text' or 'messages'"
            raise ValueError(msg)
        return self


_INJECTION_SOURCES = tuple(source.value for source in ToolParameterSource)
_Name = Annotated[str, Field(pattern=r"\S")]


@internal
class ChatModelSetupSpec(DescriptorSpec):
    """A model setup with agent-scoped hook bindings."""

    pre_hooks: List[_Name] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(in_progress=True)),
    )
    post_hooks: List[_Name] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(in_progress=True)),
    )


@internal
class ToolSpec(BaseModel):
    """Points ``function:`` at a callable tool.

    ``function`` is written as ``<module-or-class>:<qualname>`` — the
    colon separates the Python module (or Java class FQN) from the
    attribute path inside it. For Python, the right side may be a
    nested ``Class.method``.

    ``parameter_types`` is required when ``type: java`` and is forbidden
    otherwise (Python tools are reflected from the callable signature).
    The list contains one string per declared parameter of the Java
    method, in declaration order — the loader uses it to disambiguate
    overloaded methods on the Java class. Each string is one of:

    - A Java primitive name: one of ``boolean``, ``byte``, ``short``,
      ``int``, ``long``, ``float``, ``double``, ``char``.
    - A fully-qualified Java reference type (including boxed
      primitives), e.g. ``java.lang.Double``, ``java.lang.String``,
      ``java.util.List``.

    Generic type arguments are not part of the JVM method descriptor
    and must not be included (``java.util.List``, not
    ``java.util.List<String>``).
    """

    model_config = ConfigDict(
        extra="forbid",
        json_schema_extra={
            **_lifecycle_metadata(Stable(since=V1_0_0)),
            "if": {
                "required": ["type"],
                "properties": {"type": {"const": "java"}},
            },
            "then": {
                "required": ["parameter_types"],
                "properties": {"parameter_types": {"type": "array"}},
            },
            "else": {"properties": {"parameter_types": {"type": "null"}}},
        },
    )

    name: str
    function: str
    type: Language | None = None
    parameter_types: List[str] | None = None
    injected_args: Dict[str, InjectedArg] = Field(
        default_factory=dict,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    pre_hooks: List[_Name] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    post_hooks: List[_Name] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )

    @field_validator("injected_args", mode="before")
    @classmethod
    def _normalize_injected_args(cls, value: Any) -> Any:
        # Check YAML before the shared model drops extras and normalizes sources.
        if isinstance(value, dict):
            for name, spec in value.items():
                if not isinstance(spec, dict):
                    continue
                for field in spec:
                    if field not in InjectedArg.model_fields:
                        msg = f"Unknown field injected_args.{name}.{field}"
                        raise ValueError(msg)
                if "source" in spec and spec["source"] not in _INJECTION_SOURCES:
                    msg = f"Invalid injected_args.{name}.source: {spec['source']!r}"
                    raise ValueError(msg)
        return normalize_injected_args(value) if value is not None else value


@internal
class PackageSkillSpec(BaseModel):
    """A single ``package`` skill source entry: a Python package name plus a
    resource path relative to that package's root.
    """

    model_config = ConfigDict(
        extra="forbid", json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )

    package: str
    resource: str


@internal
class UrlSkillSpec(BaseModel):
    """A URL-backed skill archive with optional integrity and transport policy."""

    model_config = ConfigDict(
        extra="forbid", json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )

    url: str
    sha256: str | None = None
    allow_insecure_http: StrictBool = False


@internal
class SkillsSpec(BaseModel):
    """Declarative Skills resource: one or more skill sources grouped by scheme.

    Each list below maps to a skill source scheme:

    - ``paths`` — ``local`` scheme: directories or ``.zip`` files
    - ``urls`` — ``url`` scheme: HTTPS URLs pointing to ``.zip`` archives
    - ``url_sources`` — ``url`` scheme: archive configurations with optional
      digest and transport policy
    - ``classpath`` — ``classpath`` scheme: resource
      paths on the Java classpath
    - ``package`` — ``package`` scheme: resources
      inside installed Python packages, given as ``{package, resource}`` pairs

    At least one source list must be non-empty. Cross-language sources require
    the corresponding Java or Python runtime bridge at execution time.
    """

    model_config = ConfigDict(
        extra="forbid", json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )

    name: str
    paths: List[str] = Field(default_factory=list)
    urls: List[str] = Field(default_factory=list)
    url_sources: List[UrlSkillSpec] = Field(default_factory=list)
    classpath: List[str] = Field(default_factory=list)
    package: List[PackageSkillSpec] = Field(default_factory=list)

    @model_validator(mode="after")
    def _require_one_source(self) -> "SkillsSpec":
        if not (
            self.paths
            or self.urls
            or self.url_sources
            or self.classpath
            or self.package
        ):
            msg = (
                f"skills '{self.name}': at least one of "
                "paths/urls/url_sources/classpath/package must be non-empty."
            )
            raise ValueError(msg)
        return self


@internal
class ActionSpec(BaseModel):
    """An action referencing a user function and its trigger conditions.

    ``function`` uses ``<module-or-class>:<qualname>``.

    Each ``trigger_conditions`` entry is an event-type name or Boolean
    condition expression. Entries combine with OR semantics. Expression
    validation occurs when the plan is applied.
    """

    model_config = ConfigDict(
        extra="forbid", json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )

    name: str
    function: str
    trigger_conditions: List[Annotated[str, Field(pattern=r"\S")]] = Field(min_length=1)
    config: Dict[str, Any] | None = None
    type: Language | None = None


@internal
class HookSpec(BaseModel):
    """Named function implementing a hook."""

    model_config = ConfigDict(
        extra="forbid",
        json_schema_extra={
            **_lifecycle_metadata(Experimental(since=V1_0_0)),
            "if": {
                "required": ["parameter_types"],
                "properties": {"parameter_types": {"type": "array"}},
            },
            "then": {
                "required": ["type"],
                "properties": {
                    "type": {"const": "java"},
                    "parameter_types": {"minItems": 1, "maxItems": 1},
                },
            },
        },
    )
    name: str
    function: str
    type: Language | None = None

    parameter_types: List[str] | None = None

    @model_validator(mode="after")
    def _validate_parameter_types(self) -> "HookSpec":
        if self.parameter_types is not None and (
            self.type != "java" or len(self.parameter_types) != 1
        ):
            msg = "Only a Java hook accepts parameter_types, with one context class"
            raise ValueError(msg)
        return self


class _Tools(BaseModel, frozen=True, extra="forbid"):
    model_config = ConfigDict(
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0))
    )
    tools: Literal["*"] | Annotated[tuple[_Name, ...], Field(min_length=1)]


class _MatchingTools(BaseModel, frozen=True, extra="forbid"):
    model_config = ConfigDict(
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0))
    )
    tools_matching: _Name


class _ChatModels(BaseModel, frozen=True, extra="forbid"):
    model_config = ConfigDict(
        json_schema_extra=_lifecycle_metadata(Experimental(in_progress=True))
    )
    chat_models: Literal["*"] | Annotated[tuple[_Name, ...], Field(min_length=1)]


class _MatchingChatModels(BaseModel, frozen=True, extra="forbid"):
    model_config = ConfigDict(
        json_schema_extra=_lifecycle_metadata(Experimental(in_progress=True))
    )
    chat_models_matching: _Name


class _McpToolsByServer(BaseModel, frozen=True, extra="forbid"):
    model_config = ConfigDict(
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0))
    )
    server: _Name


class _McpToolsByServerAndPattern(_McpToolsByServer):
    pattern: _Name


class _McpTools(BaseModel, frozen=True, extra="forbid"):
    model_config = ConfigDict(
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0))
    )
    mcp_tools: _McpToolsByServer | _McpToolsByServerAndPattern


@internal
class HookTargetSpec(
    RootModel[_Tools | _MatchingTools | _McpTools | _ChatModels | _MatchingChatModels],
    frozen=True,
):
    """A single YAML selector for a hook binding."""

    model_config = ConfigDict(
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0))
    )
    _target: HookTarget = PrivateAttr()

    def model_post_init(self, context: Any) -> None:
        """Resolve YAML shorthand through the public factories during validation."""
        if isinstance(self.root, _Tools):
            names = self.root.tools
            self._target = (
                HookTarget.all_tools()
                if names == "*"
                else HookTarget.tools(list(names))
            )
        elif isinstance(self.root, _ChatModels):
            names = self.root.chat_models
            self._target = (
                HookTarget.all_chat_models()
                if names == "*"
                else HookTarget.chat_models(list(names))
            )
        elif isinstance(self.root, _MatchingChatModels):
            self._target = HookTarget.chat_models_matching(
                self.root.chat_models_matching
            )
        elif isinstance(self.root, _MatchingTools):
            self._target = HookTarget.tools_matching(self.root.tools_matching)
        else:
            mcp = self.root.mcp_tools
            self._target = HookTarget.mcp_tools(
                mcp.server,
                mcp.pattern if isinstance(mcp, _McpToolsByServerAndPattern) else None,
            )

    def to_hook_target(self) -> HookTarget:
        """Return the validated resource selection."""
        return self._target


@internal
class HookBindingSpec(BaseModel, extra="forbid"):
    """Agent-scoped hooks for a resource selection."""

    model_config = ConfigDict(
        json_schema_extra={
            **_lifecycle_metadata(Experimental(since=V1_0_0)),
            "if": {
                "properties": {
                    "target": {
                        "anyOf": [
                            {"required": ["chat_models"]},
                            {"required": ["chat_models_matching"]},
                        ]
                    }
                }
            },
            "then": {
                "properties": {
                    "hook_point": {
                        "enum": [ChatHookPoint.PRE_CHAT, ChatHookPoint.POST_CHAT]
                    }
                }
            },
            "else": {
                "properties": {
                    "hook_point": {
                        "enum": [ToolHookPoint.PRE_CALL, ToolHookPoint.POST_CALL]
                    }
                }
            },
        }
    )
    target: HookTargetSpec
    hook_point: Literal["pre_call", "post_call", "pre_chat", "post_chat"]
    hooks: tuple[_Name, ...] = Field(min_length=1)

    @model_validator(mode="after")
    def _validate_point(self) -> "HookBindingSpec":
        chat = isinstance(self.target.root, _ChatModels | _MatchingChatModels)
        if chat != (
            self.hook_point in (ChatHookPoint.PRE_CHAT, ChatHookPoint.POST_CHAT)
        ):
            msg = "Hook point does not match the selected resource type"
            raise ValueError(msg)
        return self


@internal
class AgentSpec(BaseModel):
    """One agent inside a YAML file's ``agents:`` list.

    Holds the agent's own resources and actions. Resources/actions declared
    at the file level (siblings of ``agents:``) are merged in by the loader.
    """

    model_config = ConfigDict(
        extra="forbid", json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )

    name: str
    description: str | None = None

    prompts: List[PromptSpec] = Field(default_factory=list)
    hooks: List[HookSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    hook_bindings: List[HookBindingSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    tools: List[ToolSpec] = Field(default_factory=list)
    skills: List[SkillsSpec] = Field(default_factory=list)
    actions: List[ActionSpec | str] = Field(default_factory=list)

    chat_model_connections: List[DescriptorSpec] = Field(default_factory=list)
    chat_model_setups: List[ChatModelSetupSpec] = Field(default_factory=list)
    decision_model_connections: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    decision_model_setups: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    embedding_model_connections: List[DescriptorSpec] = Field(default_factory=list)
    embedding_model_setups: List[DescriptorSpec] = Field(default_factory=list)
    vector_stores: List[DescriptorSpec] = Field(default_factory=list)
    media_model_connections: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    media_model_setups: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    rerank_model_connections: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    rerank_model_setups: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    mcp_servers: List[DescriptorSpec] = Field(default_factory=list)
    model_routers: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    subagents: List[SubagentSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )


@internal
class YamlAgentsDocument(BaseModel):
    """Top-level YAML document.

    Agents are declared under ``agents:``. The block is optional, so a
    file may carry only shared infrastructure (chat-model connections,
    vector stores, ...) — useful for splitting a topology file from an
    infrastructure file that can be swapped per environment. Resources
    and actions declared at the same level as ``agents:`` are shared:
    resources are registered on the environment; actions can be
    referenced from any agent by name string.
    """

    model_config = ConfigDict(
        extra="forbid", json_schema_extra=_lifecycle_metadata(Stable(since=V1_0_0))
    )

    agents: List[AgentSpec] = Field(default_factory=list)

    prompts: List[PromptSpec] = Field(default_factory=list)
    hooks: List[HookSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    tools: List[
        Annotated[
            ToolSpec,
            Field(
                json_schema_extra={
                    "properties": {
                        "pre_hooks": {"maxItems": 0},
                        "post_hooks": {"maxItems": 0},
                    }
                }
            ),
        ]
    ] = Field(default_factory=list)
    skills: List[SkillsSpec] = Field(default_factory=list)
    actions: List[ActionSpec] = Field(default_factory=list)

    chat_model_connections: List[DescriptorSpec] = Field(default_factory=list)
    chat_model_setups: List[
        Annotated[
            ChatModelSetupSpec,
            Field(
                json_schema_extra={
                    "properties": {
                        "pre_hooks": {"maxItems": 0},
                        "post_hooks": {"maxItems": 0},
                    }
                }
            ),
        ]
    ] = Field(default_factory=list)
    decision_model_connections: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    decision_model_setups: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    embedding_model_connections: List[DescriptorSpec] = Field(default_factory=list)
    embedding_model_setups: List[DescriptorSpec] = Field(default_factory=list)
    vector_stores: List[DescriptorSpec] = Field(default_factory=list)
    media_model_connections: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    media_model_setups: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    rerank_model_connections: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    rerank_model_setups: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    mcp_servers: List[DescriptorSpec] = Field(default_factory=list)
    model_routers: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )
    subagents: List[DescriptorSpec] = Field(
        default_factory=list,
        json_schema_extra=_lifecycle_metadata(Experimental(since=V1_0_0)),
    )

    @field_validator("tools")
    @classmethod
    def _validate_shared_tools(cls, tools: List[ToolSpec]) -> List[ToolSpec]:
        for tool in tools:
            if tool.pre_hooks or tool.post_hooks:
                msg = f"Top-level tool '{tool.name}' cannot bind hooks. Declare the binding on the agent."
                raise ValueError(msg)
        return tools

    @field_validator("chat_model_setups")
    @classmethod
    def _validate_shared_chat_hooks(
        cls, setups: List[ChatModelSetupSpec]
    ) -> List[ChatModelSetupSpec]:
        for setup in setups:
            if setup.pre_hooks or setup.post_hooks:
                msg = f"Top-level model '{setup.name}' cannot bind hooks. Declare the binding on the agent."
                raise ValueError(msg)
        return setups


# Apply these lifecycles only to the YAML export. Shared models and enums
# have their own code API classifications and may appear in other schemas.
_DEFINITION_LIFECYCLES = {
    "MessageRole": _lifecycle_metadata(Stable(since=V1_0_0)),
    "TextBlock": _lifecycle_metadata(Stable(since=V1_0_0)),
    "ImageBlock": _lifecycle_metadata(Experimental(since=V1_0_0)),
    "AudioBlock": _lifecycle_metadata(Experimental(since=V1_0_0)),
    "VideoBlock": _lifecycle_metadata(Experimental(since=V1_0_0)),
    "DocumentBlock": _lifecycle_metadata(Experimental(since=V1_0_0)),
    "UrlSource": _lifecycle_metadata(Experimental(since=V1_0_0)),
    "Base64Source": _lifecycle_metadata(Experimental(since=V1_0_0)),
    "InjectedArg": _lifecycle_metadata(Experimental(since=V1_0_0)),
    "ToolParameterSource": _lifecycle_metadata(Experimental(since=V1_0_0)),
}

_DISCRIMINATED_DEFS = (
    "TextBlock",
    "ImageBlock",
    "AudioBlock",
    "VideoBlock",
    "DocumentBlock",
    "UrlSource",
    "Base64Source",
)


@internal
def export() -> str:
    """Return the JSON Schema for the YAML API as a string.

    Pydantic models in this module are the ground truth for the YAML
    file format; this helper serialises them so downstream consumers
    that can't read Python types directly (IDE YAML language servers,
    a future Java-side loader, generated docs) can use the same
    contract. The output is checked in at ``docs/yaml-schema.json``;
    keep it in sync by re-running this helper after editing the specs.
    """
    schema = YamlAgentsDocument.model_json_schema(
        schema_generator=_YamlJsonSchemaGenerator
    )
    schema["$comment"] = (
        "Generated from python/flink_agentic_streams/api/yaml/specs.py. Do not edit manually."
    )
    for name, metadata in _DEFINITION_LIFECYCLES.items():
        schema["$defs"][name].update(metadata)
    _apply_field_lifecycles(schema)
    schema["$defs"]["InjectedArg"]["additionalProperties"] = False
    schema["x-clazz-aliases"] = _clazz_alias_metadata()
    schema["x-event-aliases"] = _event_alias_metadata()
    # YAML parsing requires an explicit discriminator, even though direct
    # construction of concrete block/source models has defaults.
    for name in _DISCRIMINATED_DEFS:
        required = schema["$defs"][name].setdefault("required", [])
        if "type" not in required:
            required.append("type")
    return json.dumps(schema, indent=2, sort_keys=True) + "\n"


if __name__ == "__main__":
    sys.stdout.write(export())
