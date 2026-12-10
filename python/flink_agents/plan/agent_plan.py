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

from pydantic import BaseModel, Field, field_serializer, model_validator

from flink_agents.api.agents.agent import Agent
from flink_agents.api.decorators import ActionDeclaration
from flink_agents.api.function import Function as ApiFunction
from flink_agents.api.function import JavaFunction as ApiJavaFunction
from flink_agents.api.function import PythonFunction as ApiPythonFunction
from flink_agents.api.hooks import ChatHookPoint, HookBinding, ToolHookPoint
from flink_agents.api.resource import (
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agents.api.skills import (
    BASH_TOOL,
    LOAD_SKILL_TOOL,
    Skills,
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
from flink_agents.plan.function_hook import FunctionHook
from flink_agents.plan.hooks import _is_declared_hook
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

    hook_bindings: list[HookBinding] = Field(
        default_factory=list, exclude_if=lambda value: not value
    )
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
            for action in _get_actions(agent) + BUILT_IN_ACTIONS:
                if action.name in actions:
                    msg = f"Duplicate action name: {action.name}"
                    raise RuntimeError(msg)
                actions[action.name] = action

            resource_providers = {}
            for provider in _get_resource_providers(agent, config, plan.hook_bindings):
                type = provider.type
                if type not in resource_providers:
                    resource_providers[type] = {}
                name = provider.name
                if type == ResourceType.HOOK and name in resource_providers[type]:
                    msg = f"Duplicate hook name: {name}"
                    raise ValueError(msg)
                assert name not in resource_providers[type], (
                    f"Duplicate resource name: {name}"
                )
                resource_providers[type][name] = provider

            # Populate the placeholder in place so any references handed to
            # child plans during the walk above see the finished plan.
            plan.hook_bindings.extend(agent.hook_bindings)
            plan.actions = actions
            plan.resource_providers = resource_providers
            plan.agent_name = (
                agent_name if agent_name is not None else agent.__class__.__name__
            )
            plan.config = config
            from flink_agents.plan.routing.validation import validate_routing

            validate_routing(resource_providers)
            if owner:
                plan._validate_hook_bindings(plan)
                for child in _subagent.compiled_plans():
                    child._validate_hook_bindings(plan)
            return plan
        finally:
            if owner:
                _subagent.end()

    def _validate_hook_bindings(self, root: "AgentPlan") -> None:
        """Check local declarations against this scope and the runtime's root cache."""
        local = self.resource_providers or {}
        shared = root.resource_providers or {}

        for binding in self.hook_bindings:
            for hook_name in binding.hooks:
                if hook_name not in local.get(
                    ResourceType.HOOK, {}
                ) and hook_name not in shared.get(ResourceType.HOOK, {}):
                    msg = f"Unknown hook '{hook_name}' on agent {self.agent_name}"
                    raise ValueError(msg)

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


def _get_actions(agent: Agent) -> List[Action]:
    """Extract all registered agent actions from an agent.

    Parameters
    ----------
    agent : Agent
        The agent to be analyzed.

    Returns:
    -------
    List[Action]
        List of Action defined in the agent.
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
        actions.append(
            Action(
                name=name,
                exec=_to_plan_function(action_tuple[1]),
                trigger_conditions=list(action_tuple[0]),
                config=action_tuple[2],
            )
        )
    return actions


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


def _get_resource_providers(
    agent: Agent, config: AgentConfiguration, hook_bindings: list[HookBinding]
) -> List[ResourceProvider]:
    resource_providers = []
    skills_descriptors = {}
    # retrieve resource declared by decorator
    for name, value in agent.__class__.__dict__.items():
        if _is_declared_hook(value):
            if not isinstance(value, staticmethod):
                msg = f"Hook {name} must be a static method"
                raise ValueError(msg)
            resource_providers.append(
                PythonSerializableResourceProvider.from_resource(
                    name=name,
                    resource=FunctionHook(
                        function=PythonFunction.from_callable(value.__func__)
                    ),
                )
            )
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
            or hasattr(value, "_is_rerank_model")
        ):
            pre, post = getattr(
                value,
                "_chat_hooks",
                getattr(getattr(value, "__func__", None), "_chat_hooks", ((), ())),
            )
            for point, hooks in (
                (ChatHookPoint.PRE_CHAT, pre),
                (ChatHookPoint.POST_CHAT, post),
            ):
                if hooks:
                    hook_bindings.append(
                        HookBinding(
                            resource_type=ResourceType.CHAT_MODEL,
                            target_name=name,
                            hook_point=point,
                            hooks=hooks,
                        )
                    )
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
                        "_is_rerank_model": ResourceType.RERANK_MODEL,
                    }.items()
                    if hasattr(value, marker)
                    or hasattr(agent.__class__.__dict__[name], marker)
                )
                provider = (
                    JavaResourceProvider
                    if descriptor.language == "java"
                    else PythonResourceProvider
                )
                resource_providers.append(provider.get(name, descriptor, resource_type))

        elif hasattr(value, "_is_tool"):
            _check_tool_name_not_reserved(name)
            pre, post = getattr(value, "_tool_hooks", ((), ()))
            for point, hooks in (
                (ToolHookPoint.PRE_CALL, pre),
                (ToolHookPoint.POST_CALL, post),
            ):
                if hooks:
                    hook_bindings.append(
                        HookBinding(
                            resource_type=ResourceType.TOOL,
                            target_name=name,
                            hook_point=point,
                            hooks=hooks,
                        )
                    )
            injected_args = getattr(value, "_injected_args", None)
            if isinstance(value, staticmethod):
                value = value.__func__
                injected_args = injected_args or getattr(value, "_injected_args", None)

            if callable(value):
                # TODO: support other tool type.
                tool = Tool.from_callable(func=value, injected_args=injected_args)
                resource_providers.append(
                    PythonSerializableResourceProvider.from_resource(
                        name=name,
                        resource=FunctionTool(
                            resource_name=name,
                            func=_to_plan_function(tool.func),
                            injected_args=dict(tool.injected_args),
                        ),
                    )
                )
        elif hasattr(value, "_is_prompt"):
            if isinstance(value, staticmethod):
                value = value.__func__
            prompt = value()
            resource_providers.append(
                PythonSerializableResourceProvider.from_resource(
                    name=name, resource=prompt
                )
            )
        elif hasattr(value, "_is_mcp_server"):
            if isinstance(value, staticmethod):
                value = value.__func__

            descriptor = value()
            _add_mcp_server(name, resource_providers, descriptor)
        elif hasattr(value, "_is_skills"):
            if isinstance(value, staticmethod):
                value = value.__func__
            skills_descriptors[name] = value()

    # retrieve resource declared by add interface
    for name, prompt in agent.resources[ResourceType.PROMPT].items():
        resource_providers.append(
            PythonSerializableResourceProvider.from_resource(name=name, resource=prompt)
        )

    for name, hook in agent.resources[ResourceType.HOOK].items():
        resource_providers.append(
            PythonSerializableResourceProvider.from_resource(
                name=name, resource=FunctionHook(function=_to_plan_function(hook.func))
            )
        )

    for name, tool in agent.resources[ResourceType.TOOL].items():
        _check_tool_name_not_reserved(name)
        if isinstance(tool, ResourceDescriptor):
            provider = (
                JavaResourceProvider
                if tool.language == "java"
                else PythonResourceProvider
            )
            resource_providers.append(provider.get(name, tool, ResourceType.TOOL))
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
        resource_providers.append(
            PythonSerializableResourceProvider.from_resource(name=name, resource=tool)
        )

    for name, descriptor in agent.resources[ResourceType.MCP_SERVER].items():
        _add_mcp_server(name, resource_providers, descriptor)

    # Merge decorator-based and programmatic skills. A name declared both ways resolves
    # to the programmatic declaration and moves to the end: the flattened source order
    # decides which declaration wins, and decorator declarations are the lowest level.
    all_skills: Dict[str, Skills] = dict(skills_descriptors)
    for name, skills in agent.resources[ResourceType.SKILLS].items():
        all_skills.pop(name, None)
        all_skills[name] = skills
    _add_skills(all_skills, resource_providers)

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
        resource_providers.append(
            JavaResourceProvider(
                name=name, type=ResourceType.AGENT, descriptor=descriptor
            )
            if descriptor.language == "java"
            else PythonResourceProvider.get(
                name=name, descriptor=descriptor, resource_type=ResourceType.AGENT
            )
        )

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
            resource_providers.append(provider.get(name, descriptor, resource_type))

    _add_builtin_tools(resource_providers)
    return resource_providers


def _add_builtin_tools(resource_providers: List[ResourceProvider]) -> None:
    if not any(
        provider.type == ResourceType.CHAT_MODEL
        and isinstance(provider, PythonResourceProvider | JavaResourceProvider)
        and BASH_TOOL in (provider.descriptor.arguments.get("tools") or [])
        for provider in resource_providers
    ):
        return
    if not any(
        provider.type == ResourceType.TOOL and provider.name == BASH_TOOL
        for provider in resource_providers
    ):
        resource_providers.append(
            PythonResourceProvider.get(
                name=BASH_TOOL,
                resource_type=ResourceType.TOOL,
                descriptor=ResourceDescriptor(clazz=ResourceName.Tool.BASH),
            )
        )


def _add_mcp_server(
    name: str,
    resource_providers: List[ResourceProvider],
    descriptor: ResourceDescriptor,
) -> None:
    """Register the MCP server only.

    The server is not contacted here. Its tools and prompts are discovered when
    the operator starts, see ``flink_agents.runtime.mcp_resource_discovery``.
    """
    resource_providers.append(
        PythonResourceProvider.get(name=name, descriptor=descriptor)
    )


SKILLS_CONFIG = "_skills_config"


def _add_skills(
    skills_objects: Dict[str, Skills],
    resource_providers: List[ResourceProvider],
) -> None:
    """Register skill configuration and skill tools.

    Merges all Skills objects into a single Skills config resource,
    and registers the built-in load_skill tool.
    """
    if not skills_objects:
        return

    resource_providers.append(
        PythonResourceProvider.get(
            name=LOAD_SKILL_TOOL,
            resource_type=ResourceType.TOOL,
            descriptor=ResourceDescriptor(clazz=ResourceName.Tool.LOAD_SKILL),
        )
    )

    # TODO: Currently, we construct a global agent skill manager for all skill
    #  resource descriptors. In the future, we can support crate individual
    #  agent skill manager for each resource descriptor, and support specifying
    #  skill names and which skill manager they belong to when declaring a chat
    #  model setup. MCP prompts and tools face the same situation, we can refactor
    #  them as a whole.
    sources = []
    for skills_obj in skills_objects.values():
        sources.extend(skills_obj.sources)

    merged = Skills(sources=list(dict.fromkeys(sources)))

    resource_providers.append(
        PythonSerializableResourceProvider.from_resource(
            name=SKILLS_CONFIG, resource=merged
        )
    )
