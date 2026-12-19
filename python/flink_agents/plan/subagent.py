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
################################################################################
"""Compile and traverse child plans carried by ordinary resource descriptors."""

import threading
from copy import deepcopy
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Callable, Mapping

from flink_agents.api.agents.agent import Agent
from flink_agents.api.resource import JavaResourceDescriptor, ResourceDescriptor
from flink_agents.api.skills import SkillSourceSpec
from flink_agents.api.subagent import INTERNAL_SUBAGENT_SETUP_CLASS

if TYPE_CHECKING:
    from flink_agents.plan.agent_plan import AgentPlan

# Thread-local cycle detection, ancestor-frame tracking, and binding-aware plan
# reuse for the recursive walk in ``AgentPlan.from_agent``: completed plans with
# zero ancestor dependencies are memoized per agent instance (an agent registered
# under multiple names shares one compiled plan), while ancestor-dependent plans
# are keyed by ``(agent_id, BindingDependency list)``. Cycles are rejected
# consistently — whether or not they run through the root agent — by tracking
# the agents currently being compiled. The root caller owns the state:
# :func:`begin` returns ``True`` for it and it must call :func:`end` in a
# finally block.

_STATE = threading.local()

_DEP_CANDIDATE_LOOKUP = "CANDIDATE_LOOKUP"
_DEP_NEAREST_INHERITED_SKILLS = "NEAREST_INHERITED_SKILLS"


@dataclass(frozen=True)
class AncestorFrame:
    """Immutable snapshot of an enclosing agent's unaugmented resources."""

    depth: int
    unaugmented_chat_models: Mapping[str, ResourceDescriptor]
    model_router_names: frozenset[str]
    own_skill_sources: tuple[SkillSourceSpec, ...]
    effective_skill_sources: tuple[SkillSourceSpec, ...]


@dataclass(frozen=True)
class BindingDependency:
    """An ancestor lookup observed while compiling a sub-agent."""

    kind: str
    name: str | None
    resolved_depth: int
    value: Any


def begin(root: Any) -> bool:
    """Mark the start of a compilation walk.

    The root is registered as being compiled, so a cycle running through it
    is detected like any other.

    Returns:
    -------
    bool
        ``True`` if this call created the state (i.e. this is the root); the
        caller must invoke :func:`end` in its ``finally`` block.
    """
    owner = getattr(_STATE, "compiled_independent", None) is None
    if owner:
        _STATE.compiled_independent = {}
        _STATE.compiled_dependent = {}
        _STATE.compiling = {}
        _STATE.path = []
        _STATE.ancestor_stack = []
        _STATE.dep_frames = []
        # Nested plans call begin too; only the owner registers the root.
        _STATE.compiling[id(root)] = "<root>"
        _STATE.path.append("<root>")
    return owner


def end() -> None:
    """Clean up the thread-local state.

    Only call when :func:`begin` returned ``True``.
    """
    _STATE.compiled_independent = None
    _STATE.compiled_dependent = None
    _STATE.compiling = None
    _STATE.path = None
    _STATE.ancestor_stack = None
    _STATE.dep_frames = None


def current_depth() -> int:
    """Return the depth of the agent currently being compiled (0 for root)."""
    stack = getattr(_STATE, "ancestor_stack", None)
    return len(stack) if stack is not None else 0


def has_ancestors() -> bool:
    """Return whether compilation is currently inside a sub-agent."""
    stack = getattr(_STATE, "ancestor_stack", None)
    return bool(stack)


def root_frame() -> AncestorFrame | None:
    """Return the root ancestor frame when compiling a sub-agent, else None."""
    stack = getattr(_STATE, "ancestor_stack", None)
    return stack[0] if stack else None


def push_frame(frame: AncestorFrame) -> None:
    """Push an ancestor snapshot before compiling child AGENT resources."""
    _STATE.ancestor_stack.append(frame)


def pop_frame() -> None:
    """Pop the most recent ancestor snapshot after compiling child AGENT resources."""
    _STATE.ancestor_stack.pop()


def _record_dependency(dep: BindingDependency) -> None:
    dep_frames = getattr(_STATE, "dep_frames", None)
    if not dep_frames:
        return
    frame_depth, deps = dep_frames[-1]
    if dep.resolved_depth < frame_depth:
        deps.append(dep)


def _propagate_dependencies(deps: list[BindingDependency]) -> None:
    dep_frames = getattr(_STATE, "dep_frames", None)
    if not dep_frames:
        return
    caller_depth, caller_deps = dep_frames[-1]
    for dep in deps:
        if dep.resolved_depth < caller_depth:
            caller_deps.append(dep)


def _lookup_root_candidate_raw(
    candidate_name: str,
) -> tuple[AncestorFrame | None, ResourceDescriptor | None]:
    root = root_frame()
    if root is None:
        return None, None
    if candidate_name in root.model_router_names:
        return None, None
    desc = root.unaugmented_chat_models.get(candidate_name)
    if desc is None:
        return None, None
    return root, desc


def lookup_root_candidate(
    candidate_name: str,
) -> tuple[AncestorFrame | None, ResourceDescriptor | None]:
    """Look up an unaugmented candidate CHAT_MODEL in ``<root>`` and record dependency.

    Matches runtime ``ResourceCache`` root-only fallback inheritance and
    ``MODEL_ROUTER`` shadowing semantics.
    """
    owner, desc = _lookup_root_candidate_raw(candidate_name)
    owner_skills = owner.effective_skill_sources if owner is not None else None
    _record_dependency(
        BindingDependency(
            kind=_DEP_CANDIDATE_LOOKUP,
            name=candidate_name,
            resolved_depth=0,
            value=(desc, owner_skills),
        )
    )
    return owner, desc


def record_inherited_skills_dependency() -> tuple[SkillSourceSpec, ...]:
    """Record a dependency on ``<root>``'s effective skill sources and return them."""
    root = root_frame()
    effective = root.effective_skill_sources if root is not None else ()
    if root is not None:
        _record_dependency(
            BindingDependency(
                kind=_DEP_NEAREST_INHERITED_SKILLS,
                name=None,
                resolved_depth=0,
                value=effective,
            )
        )
    return effective


def _dependency_matches(dep: BindingDependency) -> bool:
    if dep.kind == _DEP_CANDIDATE_LOOKUP:
        assert dep.name is not None
        owner, desc = _lookup_root_candidate_raw(dep.name)
        owner_skills = owner.effective_skill_sources if owner is not None else None
        return (desc, owner_skills) == dep.value
    if dep.kind == _DEP_NEAREST_INHERITED_SKILLS:
        root = root_frame()
        effective = root.effective_skill_sources if root is not None else ()
        return effective == dep.value
    return False


def get_or_compile(
    agent: Any, name: str, compiler: Callable[[Any], "AgentPlan"]
) -> "AgentPlan":
    """Return the previously compiled plan for ``agent``, compiling it once
    per compatible ancestor binding context.

    Raises:
    ------
    ValueError
        When ``agent`` is already being compiled higher up the call stack,
        reporting the resource-name path of the cycle.
    """
    compiled_independent = _STATE.compiled_independent
    compiled_dependent = _STATE.compiled_dependent
    compiling = _STATE.compiling
    path = _STATE.path
    key = id(agent)

    plan = compiled_independent.get(key)
    if plan is not None:
        return plan

    for cached_deps, cached_plan in compiled_dependent.get(key, ()):
        if all(_dependency_matches(dep) for dep in cached_deps):
            _propagate_dependencies(cached_deps)
            return cached_plan

    if key in compiling:
        names = list(path)
        start = 0
        for index, entry in enumerate(names):
            if entry == compiling[key]:
                start = index
                break
        cycle = " -> ".join(names[start:] + [name])
        msg = f"Cyclic sub-agent definition detected: {cycle}"
        raise ValueError(msg)

    compiling[key] = name
    path.append(name)
    child_depth = current_depth()
    _STATE.dep_frames.append((child_depth, []))
    try:
        plan = compiler(agent)
    except BaseException:
        if _STATE.dep_frames and _STATE.dep_frames[-1][0] == child_depth:
            _STATE.dep_frames.pop()
        raise
    else:
        _, deps = _STATE.dep_frames.pop()
        if not deps:
            compiled_independent[key] = plan
        else:
            compiled_dependent.setdefault(key, []).append((deps, plan))
            _propagate_dependencies(deps)
        return plan
    finally:
        del compiling[key]
        path.pop()


def is_internal(descriptor: ResourceDescriptor) -> bool:
    """Whether the descriptor constructs the internal sub-agent runtime."""
    return (
        descriptor.language == "java"
        and descriptor.target_clazz == INTERNAL_SUBAGENT_SETUP_CLASS
    )


def compile_descriptor(
    name: str,
    descriptor: ResourceDescriptor,
    compiler: Callable[[Agent], "AgentPlan"],
) -> ResourceDescriptor:
    """Compile a child Agent without modifying its declaration."""
    if not is_internal(descriptor):
        return descriptor
    arguments = dict(descriptor.arguments)
    agent = arguments.pop("agent", None)
    if not isinstance(agent, Agent) or "plan" in arguments:
        msg = (
            f"Internal sub-agent '{name}' requires an Agent declaration, "
            "not a compiled plan"
        )
        raise ValueError(msg)
    plan = get_or_compile(agent, name, compiler)
    arguments["plan"] = plan.model_dump(mode="json", serialize_as_any=True)
    arguments["scope"] = name
    return JavaResourceDescriptor(
        clazz=INTERNAL_SUBAGENT_SETUP_CLASS, arguments=arguments
    )


def decode_plan(descriptor: ResourceDescriptor) -> "AgentPlan":
    """Restore the typed plan from a descriptor's JSON data."""
    from flink_agents.plan.agent_plan import AgentPlan

    data = descriptor.arguments.get("plan")
    if not isinstance(data, dict):
        msg = "Internal sub-agent requires a compiled plan object"
        raise TypeError(msg)
    # AgentPlan's validator reconstructs providers in place; preserve the descriptor.
    return AgentPlan.model_validate(deepcopy(data))
