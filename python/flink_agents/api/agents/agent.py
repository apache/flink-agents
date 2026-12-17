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
from abc import ABC
from collections.abc import Sequence
from typing import Annotated, Any, Callable, Dict, List, Tuple, Union

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.function import Function, PythonFunction
from flink_agents.api.hooks import Hook, HookBinding
from flink_agents.api.resource import (
    ResourceDescriptor,
    ResourceType,
    SerializableResource,
    check_model_name_collision,
)
from flink_agents.api.stability import Internal, experimental, internal, stable

STRUCTURED_OUTPUT: Annotated[str, Internal()] = "structured_output"


@stable(since=V1_0_0)
class Agent(ABC):
    """Base class for defining agent logic.


    Example:
        Users have two ways to create an Agent

        * Declare an Agent with decorators
        ::

            class MyAgent(Agent):
                @action(EventType.InputEvent)
                @staticmethod
                def my_action(event: Event, ctx: RunnerContext) -> None:
                    action logic

                @chat_model_connection
                @staticmethod
                def my_connection() -> ResourceDescriptor:
                    return ResourceDescriptor(
                        clazz=ResourceName.ChatModel.OLLAMA_CONNECTION,
                        host="http://localhost:11434",
                    )

                @chat_model_setup
                @staticmethod
                def my_chat_model() -> ResourceDescriptor:
                    return ResourceDescriptor(
                        clazz=ResourceName.ChatModel.OLLAMA_SETUP,
                        connection="my_connection",
                        model="qwen2:7b",
                    )

        * Add actions and resources to an Agent instance
        ::

            my_agent = Agent()
            my_agent.add_action(
                name="my_action",
                trigger_conditions=["_input_event"],
                func=action_function,
            ).add_resource(
                name="my_connection",
                resource_type=ResourceType.CHAT_MODEL_CONNECTION,
                instance=ResourceDescriptor(
                    clazz=ResourceName.ChatModel.OLLAMA_CONNECTION,
                    host="http://localhost:11434",
                ),
            ).add_resource(
                name="my_chat_model",
                resource_type=ResourceType.CHAT_MODEL,
                instance=ResourceDescriptor(
                    clazz=ResourceName.ChatModel.OLLAMA_SETUP,
                    connection="my_connection",
                    model="qwen2:7b",
                ),
            )
    """

    _actions: Dict[str, Tuple[List[str], Function, Dict[str, Any] | None]]
    _resources: Dict[ResourceType, Dict[str, Any]]

    def __init__(self) -> None:
        """Init method."""
        self._hook_bindings: list[HookBinding] = []
        self._actions = {}
        self._resources = {}
        for type in ResourceType:
            self._resources[type] = {}

    @property
    @internal
    def actions(
        self,
    ) -> Dict[str, Tuple[List[str], Function, Dict[str, Any] | None]]:
        """Get added actions."""
        return self._actions

    @property
    @internal
    def resources(self) -> Dict[ResourceType, Dict[str, Any]]:
        """Get added resources."""
        return self._resources

    @property
    @internal
    def hook_bindings(self) -> tuple[HookBinding, ...]:
        """Return binding declarations in registration order."""
        return tuple(self._hook_bindings)

    def add_action(
        self,
        name: str,
        trigger_conditions: List[str],
        func: Callable | Function,
        **config: Any,
    ) -> "Agent":
        """Add action to agent.

        Parameters
        ----------
        name : str
            The name of the action, should be unique in the same Agent.
        trigger_conditions : list[str]
            Raw event-type names or Boolean condition expressions combined with
            OR semantics. Expression validation occurs when the plan is applied.
        func : Callable | Function
            Either a raw Python callable (it will be wrapped as a
            ``PythonFunction``) or a pre-built flink-agents ``Function``
            (e.g. from the YAML loader).
        **config : Any
            Key named arguments can be used by this action in runtime.

        Returns:
        -------
        Agent
            The modified Agent instance.
        """
        self._add_action(name, trigger_conditions, func, config)
        return self

    def _add_action(
        self,
        name: str,
        trigger_conditions: List[str],
        func: Callable | Function,
        config: Dict[str, Any] | None,
    ) -> None:
        """Add an action whose config is a mapping.

        Unlike the keyword arguments of ``add_action``, the config keys may match
        its parameter names.
        """
        if name in self._actions:
            msg = f"Action {name} already defined"
            raise ValueError(msg)
        if not isinstance(func, Function):
            func = PythonFunction.from_callable(func)
        self._actions[name] = (
            trigger_conditions,
            func,
            dict(config) if config else None,
        )

    def add_resource(
        self,
        name: str,
        resource_type: ResourceType,
        instance: Union[SerializableResource, ResourceDescriptor, "Agent"],
    ) -> "Agent":
        """Add resource to agent instance.

        Parameters
        ----------
        name : str
            The name of the prompt, should be unique in the same Agent.
        resource_type: ResourceType
            The type of the resource.
        instance: SerializableResource | ResourceDescriptor | Agent
            The serializable resource instance, the descriptor of resource,
            or an Agent instance. For the AGENT resource type an ``Agent`` is
            wrapped in a descriptor here and compiled into an internal sub-agent
            during plan construction.

        Returns:
        -------
        Agent
            The agent to add the resource.
        """
        check_model_name_collision(name, resource_type, self._resources)
        if name in self._resources[resource_type]:
            msg = f"{resource_type.value} {name} already defined"
            raise ValueError(msg)

        if resource_type == ResourceType.AGENT and isinstance(instance, Agent):
            from flink_agents.api.subagent import (
                InternalSubagentResourceDescriptorBuilder,
            )

            instance = (
                InternalSubagentResourceDescriptorBuilder().agent(instance).build()
            )
        if resource_type == ResourceType.HOOK:
            if not isinstance(instance, Hook):
                msg = f"Expected a Hook resource for {name}"
                raise TypeError(msg)
        self._resources[resource_type][name] = instance
        return self

    @experimental(since=V1_0_0)
    def add_hooks(
        self,
        resource_type: ResourceType,
        target_name: str,
        *,
        hook_point: str,
        hooks: Sequence[str],
    ) -> "Agent":
        """Append named hooks in this scope, ignoring empty sequences."""
        binding = HookBinding(
            resource_type=resource_type,
            target_name=target_name,
            hook_point=hook_point,
            hooks=hooks,
        )
        if binding.hooks:
            self._hook_bindings.append(binding)
        return self
