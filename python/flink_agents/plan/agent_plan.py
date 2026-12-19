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
from typing import Any, Dict, List

from pydantic import BaseModel, field_serializer, model_validator

from flink_agents.api.agents.agent import Agent
from flink_agents.api.decorators import ActionDeclaration
from flink_agents.api.function import Function as ApiFunction
from flink_agents.api.function import JavaFunction as ApiJavaFunction
from flink_agents.api.function import PythonFunction as ApiPythonFunction
from flink_agents.api.resource import (
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agents.api.skills import (
    BASH_TOOL,
    LOAD_SKILL_TOOL,
    Skills,
    SkillSourceSpec,
)
from flink_agents.api.tools.function_tool import FunctionTool as ApiFunctionTool
from flink_agents.api.tools.tool import Tool
from flink_agents.plan import subagent as _subagent
from flink_agents.plan.actions.action import Action
from flink_agents.plan.actions.chat_model_action import CHAT_MODEL_ACTION
from flink_agents.plan.actions.context_retrieval_action import CONTEXT_RETRIEVAL_ACTION
from flink_agents.plan.actions.decision_model_action import DECISION_MODEL_ACTION
from flink_agents.plan.actions.tool_call_action import TOOL_CALL_ACTION
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.function import JavaFunction, PythonFunction
from flink_agents.plan.resource_provider import (
    JavaResourceProvider,
    JavaSerializableResourceProvider,
    PythonResourceProvider,
    PythonSerializableResourceProvider,
    ResourceProvider,
)
from flink_agents.plan.subagent_constants import TOOL_NAME_PREFIX
from flink_agents.plan.tools.function_tool import FunctionTool

BUILT_IN_ACTIONS = [
    CHAT_MODEL_ACTION,
    TOOL_CALL_ACTION,
    CONTEXT_RETRIEVAL_ACTION,
    DECISION_MODEL_ACTION,
]


class AgentPlan(BaseModel):
    """Agent plan compiled from user defined agent.

    Attributes:
    ----------
    actions: Dict[str, Action]
        Mapping of action names to actions
    resource_providers: ResourceProvider
        Two level mapping of resource type to resource name to resource provider.
    """

    actions: Dict[str, Action]
    resource_providers: Dict[ResourceType, Dict[str, ResourceProvider]] | None = None
    agent_name: str | None = None
    config: AgentConfiguration | None = None

    @field_serializer("resource_providers")
    def __serialize_resource_providers(
        self, providers: Dict[ResourceType, Dict[str, ResourceProvider]] | None
    ) -> dict | None:
        # append meta info to help deserialize resource providers
        if providers is None:
            return None
        data = {}
        for type in providers:
            data[type] = {}
            for name, provider in providers[type].items():
                data[type][name] = provider.model_dump()
                if isinstance(provider, PythonResourceProvider):
                    data[type][name]["__resource_provider_type__"] = (
                        "PythonResourceProvider"
                    )
                elif isinstance(provider, PythonSerializableResourceProvider):
                    data[type][name]["__resource_provider_type__"] = (
                        "PythonSerializableResourceProvider"
                    )
                elif isinstance(provider, JavaResourceProvider):
                    data[type][name]["__resource_provider_type__"] = (
                        "JavaResourceProvider"
                    )
                elif isinstance(provider, JavaSerializableResourceProvider):
                    data[type][name]["__resource_provider_type__"] = (
                        "JavaSerializableResourceProvider"
                    )
        return data

    @model_validator(mode="before")
    def __custom_deserialize(self) -> "AgentPlan":
        if "resource_providers" in self:
            providers = self["resource_providers"]
            # restore exec from serialized json.
            if isinstance(providers, dict):
                for type in providers:
                    for name, provider in providers[type].items():
                        if isinstance(provider, dict):
                            provider_type = provider["__resource_provider_type__"]
                            if provider_type == "PythonResourceProvider":
                                self["resource_providers"][type][name] = (
                                    PythonResourceProvider.model_validate(provider)
                                )
                            elif provider_type == "PythonSerializableResourceProvider":
                                self["resource_providers"][type][name] = (
                                    PythonSerializableResourceProvider.model_validate(
                                        provider
                                    )
                                )
                            elif provider_type == "JavaResourceProvider":
                                self["resource_providers"][type][name] = (
                                    JavaResourceProvider.model_validate(provider)
                                )
                            elif provider_type == "JavaSerializableResourceProvider":
                                self["resource_providers"][type][name] = (
                                    JavaSerializableResourceProvider.model_validate(
                                        provider
                                    )
                                )
        return self

    @model_validator(mode="after")
    def __validate_restored_routing(self) -> "AgentPlan":
        # A plan built by from_agent assigns its providers after construction and
        # validates them there; a plan restored from JSON arrives with them.
        if self.resource_providers:
            from flink_agents.plan.routing.validation import validate_routing

            validate_routing(self.resource_providers, allow_java=True)
        return self

    @staticmethod
    def from_agent(
        agent: Agent, config: AgentConfiguration, agent_name: str | None = None
    ) -> "AgentPlan":
        """Build a AgentPlan from user defined agent."""
        # Track visited agents for sub-agent cycle detection and plan reuse.
        # The root owns the thread-local state and is responsible for
        # clearing it; registering the root as being compiled makes a cycle
        # running through it fail like any other.
        owner = _subagent.begin(agent)
        try:
            plan = AgentPlan(actions={})

            actions = {}
            agent_actions, router_skill_bindings = _get_actions(agent)
            for action in agent_actions + BUILT_IN_ACTIONS:
                if action.name in actions:
                    msg = f"Duplicate action name: {action.name}"
                    raise RuntimeError(msg)
                actions[action.name] = action

            resource_providers = _get_resource_providers(
                agent, config, router_skill_bindings
            )

            # Populate the placeholder in place so any references handed to
            # child plans during the walk above see the finished plan.
            plan.actions = actions
            plan.resource_providers = resource_providers
            plan.agent_name = (
                agent_name if agent_name is not None else agent.__class__.__name__
            )
            plan.config = config
            from flink_agents.plan.routing.validation import validate_routing

            validate_routing(resource_providers)
            return plan
        finally:
            if owner:
                _subagent.end()

    def get_action_config(self, action_name: str) -> Dict[str, Any]:
        """Get config of the action.

        Parameters
        ----------
        action_name : str
            The name of the action.

        Returns:
        -------
        Dict[str, Any]
            The config of action.
        """
        return self.actions[action_name].config

    def get_action_config_value(self, action_name: str, key: str) -> Any:
        """Get config of the action.

        Parameters
        ----------
        action_name : str
            The name of the action.
        key : str
            The name of the option.

        Returns:
        -------
        Dict[str, Any]
            The option value of the action config.
        """
        return self.actions[action_name].config.get(key, None)


def _native_action_marker(value: Any) -> tuple | None:
    """Return the native ``@action`` marker as a 3-tuple, or ``None``.

    The tuple is ``(inner_callable, trigger_conditions, name_override)``.
    ``@action`` may set ``_trigger_conditions`` on the outer wrapper (when ``@action``
    is the outer decorator) or on ``__func__`` (when ``@staticmethod`` is outer
    and ``@action`` inner). Accept either by checking both candidates.
    """
    inner = value.__func__ if isinstance(value, staticmethod) else value
    if not callable(inner):
        return None
    marker = (
        value
        if hasattr(value, "_trigger_conditions")
        else inner
        if hasattr(inner, "_trigger_conditions")
        else None
    )
    if marker is None:
        return None
    return inner, marker._trigger_conditions, getattr(marker, "_action_name", None)


def _is_action_attr(value: Any) -> bool:
    """True if ``value`` is an @action member: a declaration or a tagged callable."""
    return (
        isinstance(value, ActionDeclaration) or _native_action_marker(value) is not None
    )


_ROUTER_SKILL_BINDINGS_CONFIG_KEY = "_router_skill_bindings"
_DEFAULT_CHAT_MODEL = "_default_chat_model"


def _get_actions(agent: Agent) -> tuple[List[Action], Dict[str, Dict[str, Any]]]:
    """Extract all registered agent actions and compile-time router skill bindings.

    Parameters
    ----------
    agent : Agent
        The agent to be analyzed.

    Returns:
    -------
    tuple[List[Action], Dict[str, Dict[str, Any]]]
        Extracted actions (with compile-time ``_router_skill_bindings`` stripped
        from cloned configs) and the collected router skill bindings.
    """
    # __dict__ skips inherited @action members; reject loudly.
    agent_class = agent.__class__
    for parent in agent_class.__mro__[1:]:
        if parent is Agent or parent is object:
            break
        for parent_name, parent_value in parent.__dict__.items():
            if _is_action_attr(parent_value):
                msg = (
                    f"Inherited @action '{parent.__qualname__}.{parent_name}' is "
                    f"not supported; declare on the concrete agent."
                )
                raise RuntimeError(msg)

    actions = []
    router_skill_bindings: Dict[str, Dict[str, Any]] = {}
    for name, value in agent_class.__dict__.items():
        if isinstance(value, ActionDeclaration):
            # Cross-language: the attribute holds an immutable declaration that
            # wraps the executable descriptor.
            actions.append(
                Action(
                    name=value.name if value.name is not None else name,
                    exec=_to_plan_function(value.func),
                    trigger_conditions=list(value.trigger_conditions),
                )
            )
            continue
        marker = _native_action_marker(value)
        if marker is None:
            continue
        inner, trigger_conditions, name_override = marker
        actions.append(
            Action(
                name=name_override if name_override is not None else name,
                exec=PythonFunction.from_callable(inner),
                trigger_conditions=list(trigger_conditions),
            )
        )
    for name, action_tuple in agent.actions.items():
        raw_config = action_tuple[2]
        action_config: Dict[str, Any] | None = raw_config
        if (
            isinstance(raw_config, dict)
            and _ROUTER_SKILL_BINDINGS_CONFIG_KEY in raw_config
        ):
            cloned_config = dict(raw_config)
            extracted = cloned_config.pop(_ROUTER_SKILL_BINDINGS_CONFIG_KEY)
            if isinstance(extracted, dict):
                router_skill_bindings.update(
                    {
                        router_name: binding
                        for router_name, binding in extracted.items()
                        if isinstance(binding, dict)
                    }
                )
            action_config = cloned_config or None
        actions.append(
            Action(
                name=name,
                exec=_to_plan_function(action_tuple[1]),
                trigger_conditions=list(action_tuple[0]),
                config=action_config,
            )
        )
    return actions, router_skill_bindings


def _to_plan_function(func: ApiFunction) -> PythonFunction | JavaFunction:
    """Promote an api Function descriptor to its executable plan counterpart.

    Agent stores api-layer descriptors (pure data). Action.exec needs the
    plan-layer executable variants for ``check_signature`` and
    ``__call__``, so we rebuild here.
    """
    if isinstance(func, ApiPythonFunction):
        return PythonFunction(module=func.module, qualname=func.qualname)
    if isinstance(func, ApiJavaFunction):
        return JavaFunction(
            qualname=func.qualname,
            method_name=func.method_name,
            parameter_types=list(func.parameter_types),
        )
    msg = f"Unsupported function descriptor: {type(func).__name__}"
    raise TypeError(msg)


def _check_tool_name_not_reserved(name: str) -> None:
    """Reject a tool name carrying the reserved sub-agent callable prefix.

    Sub-agent callables are exposed to the model under the ``_subagent_`` prefix,
    and dispatch routes any prefixed call to the AGENT namespace, so a tool
    registered under the prefix could never be called. Fail clearly at
    plan-construction time rather than at call time.
    """
    if name.startswith(TOOL_NAME_PREFIX):
        msg = (
            f"Tool name '{name}' must not start with the reserved prefix "
            f"'{TOOL_NAME_PREFIX}', which identifies sub-agent callables."
        )
        raise ValueError(msg)


def _put_provider(
    providers: Dict[ResourceType, Dict[str, ResourceProvider]],
    provider: ResourceProvider,
) -> None:
    providers.setdefault(provider.type, {})[provider.name] = provider


def _descriptor_has_skills(descriptor: ResourceDescriptor) -> bool:
    skills = descriptor.arguments.get("skills")
    skills_sources = descriptor.arguments.get("skills_sources")
    return bool(skills) or bool(skills_sources)


def _augment_router_candidates(
    providers: Dict[ResourceType, Dict[str, ResourceProvider]],
    router_skill_bindings: Dict[str, Dict[str, Any]],
) -> tuple[list[_subagent.AncestorFrame], list[_subagent.AncestorFrame]]:
    """Augment router candidates with agent skills, localizing from root if needed.

    Returns ``(localized_all_owners, localized_skill_bearing_owners)``.
    """
    localized_all_owners: list[_subagent.AncestorFrame] = []
    localized_skill_bearing_owners: list[_subagent.AncestorFrame] = []
    seen_all_depths: set[int] = set()
    seen_skill_bearing_depths: set[int] = set()

    if not router_skill_bindings:
        return localized_all_owners, localized_skill_bearing_owners

    router_providers = providers.get(ResourceType.MODEL_ROUTER, {})

    for router_name, binding in router_skill_bindings.items():
        router_provider = router_providers.get(router_name)
        if not isinstance(
            router_provider, PythonResourceProvider | JavaResourceProvider
        ):
            continue
        candidates = router_provider.descriptor.arguments.get("candidates")
        if not isinstance(candidates, list):
            continue

        binding_skill_names = list(binding.get("skills") or [])
        binding_skill_sources = [
            SkillSourceSpec.model_validate(s)
            for s in (binding.get("skills_sources") or [])
        ]
        if not binding_skill_names and not binding_skill_sources:
            continue

        for candidate_name in candidates:
            if not isinstance(candidate_name, str):
                continue

            base_desc: ResourceDescriptor | None = None
            existing = providers.get(ResourceType.CHAT_MODEL, {}).get(candidate_name)
            if existing is not None:
                if isinstance(existing, PythonResourceProvider | JavaResourceProvider):
                    base_desc = existing.descriptor
            elif candidate_name in router_providers:
                # Local MODEL_ROUTER shadows <root>, matching ResourceCache.
                continue
            elif _subagent.has_ancestors():
                owner_frame, root_desc = _subagent.lookup_root_candidate(candidate_name)
                if owner_frame is not None and root_desc is not None:
                    base_desc = root_desc
                    if owner_frame.depth not in seen_all_depths:
                        seen_all_depths.add(owner_frame.depth)
                        localized_all_owners.append(owner_frame)
                    if (
                        _descriptor_has_skills(root_desc)
                        and owner_frame.depth not in seen_skill_bearing_depths
                    ):
                        seen_skill_bearing_depths.add(owner_frame.depth)
                        localized_skill_bearing_owners.append(owner_frame)

            if base_desc is None:
                continue

            cloned_args = dict(base_desc.arguments)
            if binding_skill_names:
                declared_skills = list(cloned_args.get("skills") or [])
                cloned_args["skills"] = list(
                    dict.fromkeys([*declared_skills, *binding_skill_names])
                )
            if binding_skill_sources:
                declared_sources = [
                    SkillSourceSpec.model_validate(s)
                    for s in (cloned_args.get("skills_sources") or [])
                ]
                cloned_args["skills_sources"] = list(
                    dict.fromkeys([*declared_sources, *binding_skill_sources])
                )

            augmented_desc = base_desc.model_copy(update={"arguments": cloned_args})
            provider_cls = (
                JavaResourceProvider
                if augmented_desc.language == "java"
                else PythonResourceProvider
            )
            providers.setdefault(ResourceType.CHAT_MODEL, {})[candidate_name] = (
                provider_cls.get(
                    candidate_name, augmented_desc, ResourceType.CHAT_MODEL
                )
            )

    return localized_all_owners, localized_skill_bearing_owners


def _get_resource_providers(
    agent: Agent,
    config: AgentConfiguration,
    router_skill_bindings: Dict[str, Dict[str, Any]] | None = None,
) -> Dict[ResourceType, Dict[str, ResourceProvider]]:
    providers: Dict[ResourceType, Dict[str, ResourceProvider]] = {}
    skills_descriptors: Dict[str, Skills] = {}
    # Phase 2B: collect all non-AGENT resources first (decorators + programmatic).
    for name, value in agent.__class__.__dict__.items():
        if (
            hasattr(value, "_is_chat_model_setup")
            or hasattr(value, "_is_chat_model_connection")
            or hasattr(value, "_is_decision_model_setup")
            or hasattr(value, "_is_decision_model_connection")
            or hasattr(value, "_is_embedding_model_setup")
            or hasattr(value, "_is_embedding_model_connection")
            or hasattr(value, "_is_vector_store")
            or hasattr(value, "_is_media_model_connection")
            or hasattr(value, "_is_media_model_setup")
            or hasattr(value, "_is_rerank_model_connection")
            or hasattr(value, "_is_rerank_model_setup")
        ):
            if isinstance(value, staticmethod):
                value = value.__func__

            if callable(value):
                descriptor = getattr(agent, name)()
                resource_type = next(
                    resource_type
                    for marker, resource_type in {
                        "_is_chat_model_setup": ResourceType.CHAT_MODEL,
                        "_is_chat_model_connection": ResourceType.CHAT_MODEL_CONNECTION,
                        "_is_decision_model_setup": ResourceType.DECISION_MODEL,
                        "_is_decision_model_connection": ResourceType.DECISION_MODEL_CONNECTION,
                        "_is_embedding_model_setup": ResourceType.EMBEDDING_MODEL,
                        "_is_embedding_model_connection": ResourceType.EMBEDDING_MODEL_CONNECTION,
                        "_is_vector_store": ResourceType.VECTOR_STORE,
                        "_is_media_model_connection": ResourceType.MEDIA_MODEL_CONNECTION,
                        "_is_media_model_setup": ResourceType.MEDIA_MODEL,
                        "_is_rerank_model_connection": ResourceType.RERANK_MODEL_CONNECTION,
                        "_is_rerank_model_setup": ResourceType.RERANK_MODEL,
                    }.items()
                    if hasattr(value, marker)
                    or hasattr(agent.__class__.__dict__[name], marker)
                )
                provider = (
                    JavaResourceProvider
                    if descriptor.language == "java"
                    else PythonResourceProvider
                )
                _put_provider(providers, provider.get(name, descriptor, resource_type))

        elif hasattr(value, "_is_tool"):
            _check_tool_name_not_reserved(name)
            injected_args = getattr(value, "_injected_args", None)
            if isinstance(value, staticmethod):
                value = value.__func__
                injected_args = injected_args or getattr(value, "_injected_args", None)

            if callable(value):
                # TODO: support other tool type.
                tool = Tool.from_callable(func=value, injected_args=injected_args)
                _put_provider(
                    providers,
                    PythonSerializableResourceProvider.from_resource(
                        name=name,
                        resource=FunctionTool(
                            resource_name=name,
                            func=_to_plan_function(tool.func),
                            injected_args=dict(tool.injected_args),
                        ),
                    ),
                )
        elif hasattr(value, "_is_prompt"):
            if isinstance(value, staticmethod):
                value = value.__func__
            prompt = value()
            _put_provider(
                providers,
                PythonSerializableResourceProvider.from_resource(
                    name=name, resource=prompt
                ),
            )
        elif hasattr(value, "_is_mcp_server"):
            if isinstance(value, staticmethod):
                value = value.__func__

            descriptor = value()
            _add_mcp_server(name, providers, descriptor)
        elif hasattr(value, "_is_skills"):
            if isinstance(value, staticmethod):
                value = value.__func__
            skills_descriptors[name] = value()

    # Retrieve non-AGENT resources declared programmatically via add_resource.
    for name, prompt in agent.resources[ResourceType.PROMPT].items():
        _put_provider(
            providers,
            PythonSerializableResourceProvider.from_resource(
                name=name, resource=prompt
            ),
        )

    for name, tool in agent.resources[ResourceType.TOOL].items():
        _check_tool_name_not_reserved(name)
        if isinstance(tool, ResourceDescriptor):
            provider = (
                JavaResourceProvider
                if tool.language == "java"
                else PythonResourceProvider
            )
            _put_provider(providers, provider.get(name, tool, ResourceType.TOOL))
            continue
        if isinstance(tool, ApiFunctionTool):
            tool = FunctionTool(
                resource_name=name,
                func=_to_plan_function(tool.func),
                injected_args=dict(tool.injected_args),
            )
        elif isinstance(tool, FunctionTool):
            tool = FunctionTool(
                resource_name=name,
                func=tool.func,
                metadata=tool.metadata,
                injected_args=tool.injected_args,
            )
        _put_provider(
            providers,
            PythonSerializableResourceProvider.from_resource(name=name, resource=tool),
        )

    for name, descriptor in agent.resources[ResourceType.MCP_SERVER].items():
        _add_mcp_server(name, providers, descriptor)

    for resource_type in [
        ResourceType.MODEL_ROUTER,
        ResourceType.CHAT_MODEL,
        ResourceType.CHAT_MODEL_CONNECTION,
        ResourceType.DECISION_MODEL,
        ResourceType.DECISION_MODEL_CONNECTION,
        ResourceType.EMBEDDING_MODEL,
        ResourceType.EMBEDDING_MODEL_CONNECTION,
        ResourceType.VECTOR_STORE,
        ResourceType.MEDIA_MODEL_CONNECTION,
        ResourceType.MEDIA_MODEL,
        ResourceType.RERANK_MODEL_CONNECTION,
        ResourceType.RERANK_MODEL,
    ]:
        for name, descriptor in agent.resources[resource_type].items():
            if (
                resource_type == ResourceType.MODEL_ROUTER
                and descriptor.language != "python"
            ):
                msg = f"Model router '{name}' must use a Python descriptor in a Python agent."
                raise TypeError(msg)
            provider = (
                JavaResourceProvider
                if descriptor.language == "java"
                else PythonResourceProvider
            )
            _put_provider(providers, provider.get(name, descriptor, resource_type))

    # Merge decorator-based and programmatic skills without emitting _skills_config yet.
    all_skills: Dict[str, Skills] = dict(skills_descriptors)
    for name, skills in agent.resources[ResourceType.SKILLS].items():
        all_skills.pop(name, None)
        all_skills[name] = skills

    own_skill_sources = tuple(
        dict.fromkeys(
            source
            for skills_obj in all_skills.values()
            for source in skills_obj.sources
        )
    )
    unaugmented_chat_models = {
        name: provider.descriptor
        for name, provider in providers.get(ResourceType.CHAT_MODEL, {}).items()
        if name != _DEFAULT_CHAT_MODEL
        and isinstance(provider, PythonResourceProvider | JavaResourceProvider)
    }
    model_router_names = frozenset(providers.get(ResourceType.MODEL_ROUTER, {}).keys())
    frame = _subagent.AncestorFrame(
        depth=_subagent.current_depth(),
        unaugmented_chat_models=unaugmented_chat_models,
        model_router_names=model_router_names,
        own_skill_sources=own_skill_sources,
        effective_skill_sources=own_skill_sources,
    )

    # Phase 2C: compile child AGENT resources with unaugmented ancestor snapshot.
    _subagent.push_frame(frame)
    try:
        for name, descriptor in agent.resources[ResourceType.AGENT].items():
            if not isinstance(descriptor, ResourceDescriptor):
                msg = (
                    f"AGENT resource '{name}' must be a ResourceDescriptor; "
                    "setup instances cannot be registered"
                )
                raise TypeError(msg)
            descriptor = _subagent.compile_descriptor(
                name, descriptor, lambda child: AgentPlan.from_agent(child, config)
            )
            _put_provider(
                providers,
                JavaResourceProvider(
                    name=name, type=ResourceType.AGENT, descriptor=descriptor
                )
                if descriptor.language == "java"
                else PythonResourceProvider.get(
                    name=name, descriptor=descriptor, resource_type=ResourceType.AGENT
                ),
            )
    finally:
        _subagent.pop_frame()

    # Phase 2E: augment router candidates AFTER AGENT compilation and BEFORE
    # _add_skills / _add_builtin_tools / validate_routing.
    bindings = router_skill_bindings or {}
    localized_all_owners, localized_skill_bearing_owners = _augment_router_candidates(
        providers, bindings
    )

    prepend_skill_sources: list[SkillSourceSpec] = []
    if all_skills:
        # Case 1: child has own SKILLS shadowing <root>._skills_config.
        has_explicit_skill_names = any(bool(b.get("skills")) for b in bindings.values())
        owners_to_merge: list[_subagent.AncestorFrame] = list(
            localized_skill_bearing_owners
        )
        if has_explicit_skill_names:
            seen_depths = {owner.depth for owner in owners_to_merge}
            for owner in localized_all_owners:
                if owner.depth not in seen_depths:
                    seen_depths.add(owner.depth)
                    owners_to_merge.append(owner)
        owners_to_merge.sort(key=lambda o: o.depth)
        prepend_skill_sources = list(
            dict.fromkeys(
                source
                for owner in owners_to_merge
                for source in owner.effective_skill_sources
            )
        )
    elif localized_all_owners:
        # Case 2 & Case 3: child has no own SKILLS but localized at least one
        # candidate; always record NEAREST_INHERITED_SKILLS dependency.
        child_inherited_skills = _subagent.record_inherited_skills_dependency()
        divergent_owners = [
            owner
            for owner in localized_skill_bearing_owners
            if owner.effective_skill_sources != child_inherited_skills
        ]
        if divergent_owners:
            divergent_owners.sort(key=lambda o: o.depth)
            prepend_skill_sources = list(
                dict.fromkeys(
                    [
                        *(
                            source
                            for owner in divergent_owners
                            for source in owner.effective_skill_sources
                        ),
                        *child_inherited_skills,
                    ]
                )
            )

    _add_skills(all_skills, providers, prepend_sources=prepend_skill_sources)
    _add_builtin_tools(providers)
    return providers


def _add_builtin_tools(
    providers: Dict[ResourceType, Dict[str, ResourceProvider]],
) -> None:
    chat_providers = providers.get(ResourceType.CHAT_MODEL, {})
    if not any(
        isinstance(provider, PythonResourceProvider | JavaResourceProvider)
        and BASH_TOOL in (provider.descriptor.arguments.get("tools") or [])
        for provider in chat_providers.values()
    ):
        return
    tool_providers = providers.get(ResourceType.TOOL, {})
    if BASH_TOOL not in tool_providers:
        _put_provider(
            providers,
            PythonResourceProvider.get(
                name=BASH_TOOL,
                resource_type=ResourceType.TOOL,
                descriptor=ResourceDescriptor(clazz=ResourceName.Tool.BASH),
            ),
        )


def _add_mcp_server(
    name: str,
    providers: Dict[ResourceType, Dict[str, ResourceProvider]],
    descriptor: ResourceDescriptor,
) -> None:
    """Register the MCP server only.

    The server is not contacted here. Its tools and prompts are discovered when
    the operator starts, see ``flink_agents.runtime.mcp_resource_discovery``.
    """
    _put_provider(
        providers, PythonResourceProvider.get(name=name, descriptor=descriptor)
    )


SKILLS_CONFIG = "_skills_config"


def _add_skills(
    skills_objects: Dict[str, Skills],
    providers: Dict[ResourceType, Dict[str, ResourceProvider]],
    prepend_sources: List[SkillSourceSpec] | None = None,
) -> None:
    """Register skill configuration and skill tools.

    Merges all Skills objects (and any inherited ancestor sources prepended ahead
    of them) into a single Skills config resource, and registers the built-in
    load_skill tool.
    """
    extra_sources = list(prepend_sources or [])
    if len(skills_objects) == 0 and len(extra_sources) == 0:
        return

    _put_provider(
        providers,
        PythonResourceProvider.get(
            name=LOAD_SKILL_TOOL,
            resource_type=ResourceType.TOOL,
            descriptor=ResourceDescriptor(clazz=ResourceName.Tool.LOAD_SKILL),
        ),
    )

    # TODO: Currently, we construct a global agent skill manager for all skill
    #  resource descriptors. In the future, we can support crate individual
    #  agent skill manager for each resource descriptor, and support specifying
    #  skill names and which skill manager they belong to when declaring a chat
    #  model setup. MCP prompts and tools face the same situation, we can refactor
    #  them as a whole.
    sources = list(extra_sources)
    for skills_obj in skills_objects.values():
        sources.extend(skills_obj.sources)

    merged = Skills(sources=list(dict.fromkeys(sources)))

    _put_provider(
        providers,
        PythonSerializableResourceProvider.from_resource(
            name=SKILLS_CONFIG, resource=merged
        ),
    )
