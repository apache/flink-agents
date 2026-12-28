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
"""YAML loader: parse a YAML document and register agents on an execution
environment.
"""

import json
from pathlib import Path
from typing import TYPE_CHECKING, Any, Dict, List, Tuple

if TYPE_CHECKING:
    from flink_agentic_streams.api.execution_environment import (
        AgentsExecutionEnvironment,
    )

import yaml

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole
from flink_agentic_streams.api.function import (
    ACTION_PARAMETER_TYPES,
    Function,
    JavaFunction,
    PythonFunction,
)
from flink_agentic_streams.api.hooks import (
    ChatHookPoint,
    Hook,
    HookTarget,
    ToolHookPoint,
)
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.resource import (
    JavaResourceDescriptor,
    ResourceDescriptor,
    ResourceType,
    check_model_name_collision,
)
from flink_agentic_streams.api.skills import Skills, SkillSourceSpec
from flink_agentic_streams.api.stability import internal
from flink_agentic_streams.api.subagent import InternalSubagentResourceDescriptorBuilder
from flink_agentic_streams.api.tools.function_tool import FunctionTool
from flink_agentic_streams.api.yaml import Language
from flink_agentic_streams.api.yaml.aliases import (
    resolve_clazz,
    resolve_event_type,
)
from flink_agentic_streams.api.yaml.specs import (
    ActionSpec,
    AgentSpec,
    DescriptorSpec,
    HookSpec,
    PromptSpec,
    SkillsSpec,
    SubagentSpec,
    ToolSpec,
    YamlAgentsDocument,
)

_DESCRIPTOR_TYPES: Dict[str, ResourceType] = {
    "chat_model_connections": ResourceType.CHAT_MODEL_CONNECTION,
    "chat_model_setups": ResourceType.CHAT_MODEL,
    "decision_model_connections": ResourceType.DECISION_MODEL_CONNECTION,
    "decision_model_setups": ResourceType.DECISION_MODEL,
    "embedding_model_connections": ResourceType.EMBEDDING_MODEL_CONNECTION,
    "embedding_model_setups": ResourceType.EMBEDDING_MODEL,
    "vector_stores": ResourceType.VECTOR_STORE,
    "media_model_connections": ResourceType.MEDIA_MODEL_CONNECTION,
    "media_model_setups": ResourceType.MEDIA_MODEL,
    "rerank_model_connections": ResourceType.RERANK_MODEL_CONNECTION,
    "rerank_model_setups": ResourceType.RERANK_MODEL,
    "mcp_servers": ResourceType.MCP_SERVER,
    "model_routers": ResourceType.MODEL_ROUTER,
}


@internal
def resolve_function(
    *,
    name: str,
    function: str | None,
    language: Language | None = None,
    parameter_types: List[str] | None = None,
) -> PythonFunction | JavaFunction:
    """Resolve a YAML function reference to a flink-agents Function.

    Returns a ``PythonFunction`` when ``language`` is ``"python"`` (or
    None — the default). Returns a ``JavaFunction`` when ``language``
    is ``"java"``. Java parameter types must be passed in by the caller
    (actions use a fixed signature; tools vary per method).

    ``function`` must be ``<left>:<right>`` — a colon separates the
    module (or Java class FQN) from the attribute path inside it:

    - Python: ``flink_agentic_streams.tools:add`` or
      ``flink_agentic_streams.tools:MyTools.add`` (the right side is the
      ``PythonFunction.qualname``, so nested ``Class.method`` is fine).
    - Java: ``com.example.MyClass:method`` (or
      ``com.example.Outer$Inner:method`` for inner classes).

    The colon is what lets a cross-language YAML loader recognise the
    module/class boundary without language-specific import probing.
    """
    if function is None:
        msg = (
            f"Action/tool {name!r}: 'function' is required and must be "
            "of the form '<module-or-class>:<qualname>'."
        )
        raise ValueError(msg)

    parts = function.split(":")
    if len(parts) != 2 or not parts[0] or not parts[1]:
        kind = "java" if language == "java" else "python"
        msg = (
            f"Action/tool {name!r}: {kind} function {function!r} must be "
            "of the form '<module-or-class>:<qualname>' (e.g. "
            "'pkg.tools:add', 'pkg.tools:MyTools.add', "
            "'com.example.MyClass:method')."
        )
        raise ValueError(msg)
    left, right = parts

    if language == "java":
        return JavaFunction(
            qualname=left,
            method_name=right,
            parameter_types=parameter_types or [],
        )
    return PythonFunction(module=left, qualname=right)


class _DocumentLoader(yaml.SafeLoader):
    """Read scalars the way the Java YAML loader does.

    PyYAML follows YAML 1.1 and turns plain scalars such as ``2024-02-01`` into
    dates and ``12:30`` into the base-60 integer 750. Jackson keeps both as
    strings, so the same document gives Java and Python resources the same values.
    """


def _construct_plain_string(loader: yaml.SafeLoader, node: yaml.ScalarNode) -> str:
    return loader.construct_scalar(node)


def _construct_int(loader: yaml.SafeLoader, node: yaml.ScalarNode) -> int | str:
    if ":" in node.value:
        return loader.construct_scalar(node)
    return loader.construct_yaml_int(node)


_DocumentLoader.add_constructor("tag:yaml.org,2002:timestamp", _construct_plain_string)
_DocumentLoader.add_constructor("tag:yaml.org,2002:int", _construct_int)


def _load_document(path: Path | str) -> YamlAgentsDocument:
    text = Path(path).read_text()
    raw = yaml.load(text, Loader=_DocumentLoader)
    if raw is None:
        msg = f"YAML file {path} is empty"
        raise ValueError(msg)
    return YamlAgentsDocument.model_validate(raw)


def _build_descriptor(
    spec: DescriptorSpec, resource_type: ResourceType
) -> ResourceDescriptor:
    # Passed as a mapping, not as keyword arguments: the keys are free-form and may
    # match a parameter of the descriptor's constructor.
    arguments = dict(spec.model_extra or {})
    language = spec.type or "python"
    if language == "java":
        if resource_type not in {
            ResourceType.CHAT_MODEL,
            ResourceType.CHAT_MODEL_CONNECTION,
            ResourceType.EMBEDDING_MODEL,
            ResourceType.EMBEDDING_MODEL_CONNECTION,
            ResourceType.VECTOR_STORE,
            ResourceType.MCP_SERVER,
        }:
            msg = f"type='java' is not supported for {resource_type.value}"
            raise ValueError(msg)
        java_fqn = resolve_clazz(spec.clazz, resource_type, "java")
        return JavaResourceDescriptor(clazz=java_fqn, arguments=arguments)
    python_fqn = resolve_clazz(spec.clazz, resource_type, "python")
    return ResourceDescriptor(clazz=python_fqn, arguments=arguments)


def _build_subagent(spec: SubagentSpec, agents: Dict[str, Agent]) -> ResourceDescriptor:
    if isinstance(spec, DescriptorSpec):
        return _build_descriptor(spec, ResourceType.AGENT)
    child = agents.get(spec.agent)
    if child is None:
        msg = (
            f"Sub-agent {spec.name!r} references unknown agent {spec.agent!r}; "
            "the child must be declared in the same YAML file or already "
            "registered in this environment."
        )
        raise ValueError(msg)
    builder = (
        InternalSubagentResourceDescriptorBuilder()
        .agent(child)
        .description(spec.description or "")
    )
    if spec.input_schema is not None:
        builder.input_schema(json.dumps(spec.input_schema))
    return builder.build()


def _add_descriptors_to_agent(
    agent: Agent, attr_name: str, descriptors: list[DescriptorSpec]
) -> None:
    resource_type = _DESCRIPTOR_TYPES[attr_name]
    for spec in descriptors:
        agent.add_resource(
            spec.name, resource_type, _build_descriptor(spec, resource_type)
        )


def _resolve_action_function(action: ActionSpec) -> Function:
    parameter_types = ACTION_PARAMETER_TYPES if action.type == "java" else None
    return resolve_function(
        name=action.name,
        function=action.function,
        language=action.type,
        parameter_types=parameter_types,
    )


def _add_action_to_agent(agent: Agent, action: ActionSpec) -> None:
    func = _resolve_action_function(action)
    trigger_conditions = [resolve_event_type(e) for e in action.trigger_conditions]
    # Not add_action: the config keys are free-form and may match its parameters.
    agent._add_action(action.name, trigger_conditions, func, action.config)


def _build_tool(spec: ToolSpec) -> FunctionTool:
    if spec.type == "java" and spec.parameter_types is None:
        msg = f"Tool {spec.name!r}: java tools must declare 'parameter_types' in YAML."
        raise ValueError(msg)
    if spec.type != "java" and spec.parameter_types is not None:
        msg = f"Tool {spec.name!r}: 'parameter_types' is only valid for Java tools."
        raise ValueError(msg)
    func = resolve_function(
        name=spec.name,
        function=spec.function,
        language=spec.type,
        parameter_types=spec.parameter_types,
    )
    return FunctionTool(func=func, injected_args=spec.injected_args)


def _build_prompt(spec: PromptSpec) -> Prompt:
    if spec.text:
        return Prompt.from_text(spec.text)
    messages = [
        ChatMessage.of(MessageRole(m.role.value), m.content)
        for m in (spec.messages or [])
    ]
    return Prompt.from_messages(messages)


def _build_skills(spec: SkillsSpec) -> Skills:
    sources: List[SkillSourceSpec] = [
        SkillSourceSpec(scheme="local", params={"path": p}) for p in spec.paths
    ]
    sources.extend(Skills.from_url(*spec.urls).sources)
    for url_spec in spec.url_sources:
        if url_spec.allow_insecure_http:
            url_skills = (
                Skills.from_url_unsafe(url_spec.url)
                if url_spec.sha256 is None
                else Skills.from_url_unsafe_with_sha256(url_spec.url, url_spec.sha256)
            )
        else:
            url_skills = (
                Skills.from_url(url_spec.url)
                if url_spec.sha256 is None
                else Skills.from_url_with_sha256(url_spec.url, url_spec.sha256)
            )
        sources.extend(url_skills.sources)
    sources.extend(
        SkillSourceSpec(scheme="classpath", params={"resource": r})
        for r in spec.classpath
    )
    sources.extend(
        SkillSourceSpec(
            scheme="package",
            params={"package": entry.package, "resource": entry.resource},
        )
        for entry in spec.package
    )
    return Skills(sources=sources)


def _build_hook(hook: HookSpec) -> Hook:
    function = resolve_function(
        name=hook.name,
        function=hook.function,
        language=hook.type,
        parameter_types=(
            hook.parameter_types
            or ["org.apache.flink.agenticstreams.api.hooks.HookContext"]
        )
        if hook.type == "java"
        else None,
    )
    return Hook(func=function)


def _build_agent(agent_spec: AgentSpec) -> Agent:
    agent = Agent()
    for attr in _DESCRIPTOR_TYPES:
        descriptors = getattr(agent_spec, attr)
        _add_descriptors_to_agent(agent, attr, descriptors)
    for setup in agent_spec.chat_model_setups:
        target = HookTarget.chat_models([setup.name])
        agent.add_hooks(
            target, hook_point=ChatHookPoint.PRE_CHAT, hooks=setup.pre_hooks
        )
        agent.add_hooks(
            target, hook_point=ChatHookPoint.POST_CHAT, hooks=setup.post_hooks
        )
    for tool_spec in agent_spec.tools:
        agent.add_resource(
            tool_spec.name,
            ResourceType.TOOL,
            _build_tool(tool_spec),
        )
        target = HookTarget.tools([tool_spec.name])
        agent.add_hooks(
            target, hook_point=ToolHookPoint.PRE_CALL, hooks=tool_spec.pre_hooks
        )
        agent.add_hooks(
            target, hook_point=ToolHookPoint.POST_CALL, hooks=tool_spec.post_hooks
        )
    for binding in agent_spec.hook_bindings:
        agent.add_hooks(
            binding.target.to_hook_target(),
            hook_point=binding.hook_point,
            hooks=binding.hooks,
        )
    for hook in agent_spec.hooks:
        agent.add_resource(hook.name, ResourceType.HOOK, _build_hook(hook))
    for prompt_spec in agent_spec.prompts:
        agent.add_resource(
            prompt_spec.name, ResourceType.PROMPT, _build_prompt(prompt_spec)
        )
    for skills_spec in agent_spec.skills:
        agent.add_resource(
            skills_spec.name, ResourceType.SKILLS, _build_skills(skills_spec)
        )
    return agent


def _build_in_file_state(
    path: Path | str,
    registered_agents: Dict[str, Agent] | None = None,
) -> Tuple[
    Dict[str, Agent],
    Dict[ResourceType, Dict[str, Any]],
    Dict[str, ActionSpec],
    Dict[str, AgentSpec],
    YamlAgentsDocument,
]:
    """Parse one YAML file and build its state without modifying the environment.

    Registered Agents are available for child references; their names must not
    collide with declarations in this file.

    Returns:
        agents: name -> Agent
        shared_resources: resource_type -> name -> descriptor/resource
        shared_actions: name -> ActionSpec (file-level, for cross-agent reference)
        agent_specs: name -> AgentSpec (kept so callers can resolve string
            action references back to the originating spec).

    Both :func:`build_agents` and :func:`load_yaml` go through this helper
    so the in-file rules (duplicate detection, build order) are defined in
    exactly one place.
    """
    doc = _load_document(path)
    registered_agents = registered_agents or {}
    agent_specs: Dict[str, AgentSpec] = {}
    agents: Dict[str, Agent] = {}
    for spec in doc.agents:
        if spec.name in agents:
            msg = f"Duplicate agent name {spec.name!r} in {path}"
            raise ValueError(msg)
        if spec.name in registered_agents:
            msg = f"Duplicate agent name {spec.name!r} (loading {path})"
            raise ValueError(msg)
        agent_specs[spec.name] = spec
        agents[spec.name] = _build_agent(spec)

    # Include previously loaded Agents without modifying the environment's registry.
    available_agents = {**registered_agents, **agents}
    # Create every in-file Agent before binding, allowing forward references.
    for spec in doc.agents:
        for subagent in spec.subagents:
            agents[spec.name].add_resource(
                subagent.name,
                ResourceType.AGENT,
                _build_subagent(subagent, available_agents),
            )

    shared_resources: Dict[ResourceType, Dict[str, Any]] = {t: {} for t in ResourceType}
    for spec in doc.subagents:
        if spec.name in shared_resources[ResourceType.AGENT]:
            msg = f"Duplicate shared resource name {spec.name!r} in {path}"
            raise ValueError(msg)
        shared_resources[ResourceType.AGENT][spec.name] = _build_descriptor(
            spec, ResourceType.AGENT
        )
    for attr, resource_type in _DESCRIPTOR_TYPES.items():
        for spec in getattr(doc, attr):
            if spec.name in shared_resources[resource_type]:
                msg = f"Duplicate shared resource name {spec.name!r} in {path}"
                raise ValueError(msg)
            shared_resources[resource_type][spec.name] = _build_descriptor(
                spec, resource_type
            )
    for hook in doc.hooks:
        if hook.name in shared_resources[ResourceType.HOOK]:
            msg = f"Duplicate shared hook name {hook.name!r} in {path}"
            raise ValueError(msg)
        shared_resources[ResourceType.HOOK][hook.name] = _build_hook(hook)
    for tool_spec in doc.tools:
        if tool_spec.name in shared_resources[ResourceType.TOOL]:
            msg = f"Duplicate shared tool name {tool_spec.name!r} in {path}"
            raise ValueError(msg)
        shared_resources[ResourceType.TOOL][tool_spec.name] = _build_tool(tool_spec)
    for prompt_spec in doc.prompts:
        if prompt_spec.name in shared_resources[ResourceType.PROMPT]:
            msg = f"Duplicate shared prompt name {prompt_spec.name!r} in {path}"
            raise ValueError(msg)
        shared_resources[ResourceType.PROMPT][prompt_spec.name] = _build_prompt(
            prompt_spec
        )
    for skills_spec in doc.skills:
        if skills_spec.name in shared_resources[ResourceType.SKILLS]:
            msg = f"Duplicate shared skills name {skills_spec.name!r} in {path}"
            raise ValueError(msg)
        shared_resources[ResourceType.SKILLS][skills_spec.name] = _build_skills(
            skills_spec
        )

    shared_actions: Dict[str, ActionSpec] = {}
    for action_spec in doc.actions:
        if action_spec.name in shared_actions:
            msg = f"Duplicate shared action name {action_spec.name!r} in {path}"
            raise ValueError(msg)
        shared_actions[action_spec.name] = action_spec

    return agents, shared_resources, shared_actions, agent_specs, doc


@internal
def build_agents(
    path: Path | str,
) -> Tuple[Dict[str, Agent], Dict[ResourceType, Dict[str, Any]], Dict[str, ActionSpec]]:
    """Parse one YAML file and build the agents it declares.

    Returns:
        agents: name -> Agent
        shared_resources: resource_type -> name -> descriptor/resource
        shared_actions: name -> ActionSpec (file-level, for cross-agent reference)

    This function only handles in-file structure. It does NOT enforce
    cross-file duplicate detection — that's the caller's job.
    """
    agents, shared_resources, shared_actions, specs, _ = _build_in_file_state(path)
    _register_actions(agents, specs, path)
    return agents, shared_resources, shared_actions


def _register_actions(
    agents: Dict[str, Agent],
    agent_specs: Dict[str, AgentSpec],
    path: Path | str,
    shared_actions: Dict[str, ActionSpec] | None = None,
) -> None:
    """Register in YAML order, skipping shared references for build_agents."""
    for agent_name, agent in agents.items():
        spec = agent_specs[agent_name]
        for item in spec.actions:
            if not isinstance(item, str):
                _add_action_to_agent(agent, item)
                continue
            if shared_actions is None:
                continue
            if item not in shared_actions:
                msg = (
                    f"Agent {agent_name!r} references shared action "
                    f"{item!r} in {path}, but no shared action with that "
                    "name is defined at the file level."
                )
                raise ValueError(msg)
            _add_action_to_agent(agent, shared_actions[item])


@internal
def load_yaml(
    env: "AgentsExecutionEnvironment",
    paths: Path | str | List[Path | str],
) -> None:
    """Load one or more YAML files and register their agents and shared
    resources on the environment.

    Multiple calls accumulate. Duplicate names — both within a single file
    and across the current environment — raise ``ValueError``. Files are loaded
    in order, so child references can use Agents from earlier files or calls.
    A registration conflict leaves the failing file's resources and agents
    unregistered.
    Agent name checks are delegated to :func:`_build_in_file_state` so
    that ``load_yaml`` and :func:`build_agents` share the same rules.
    """
    if isinstance(paths, str | Path):
        paths = [paths]

    for path in paths:
        agents, shared_resources, shared_actions, agent_specs, _ = _build_in_file_state(
            path, env._agents
        )

        # Agent name conflicts were already caught inside ``_build_in_file_state``.
        for resource_type, name_to_resource in shared_resources.items():
            for name in name_to_resource:
                if name in env.resources[resource_type]:
                    msg = (
                        f"Duplicate shared {resource_type.value} {name!r} "
                        f"(loading {path})"
                    )
                    raise ValueError(msg)
                # ``env.add_resource`` also rejects a chat model and a model router
                # sharing a name. Check the environment and this file here, so
                # the commit below cannot fail halfway.
                check_model_name_collision(name, resource_type, env.resources)
                check_model_name_collision(name, resource_type, shared_resources)

        _register_actions(agents, agent_specs, path, shared_actions)

        # Commit: write resources then agents to env.
        for resource_type, name_to_resource in shared_resources.items():
            for name, resource in name_to_resource.items():
                env.add_resource(name, resource_type, resource)
        env._agents.update(agents)
