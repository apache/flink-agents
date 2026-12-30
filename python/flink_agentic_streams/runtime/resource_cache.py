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
from collections.abc import Callable
from threading import current_thread
from typing import Any, Dict

from flink_agentic_streams.api.hooks import HookBinding
from flink_agentic_streams.api.resource import Resource, ResourceType
from flink_agentic_streams.api.subagent import SubagentSetup
from flink_agentic_streams.api.tools.tool import MCPServerNameProvider, Tool
from flink_agentic_streams.plan.chat.chat_hook_chain import ChatHookChain
from flink_agentic_streams.plan.chat.chat_tool_resolver import ChatToolResolver
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.function import JavaFunction
from flink_agentic_streams.plan.hook import Hook
from flink_agentic_streams.plan.resource_provider import (
    JavaResourceProvider,
    ResourceProvider,
)
from flink_agentic_streams.plan.subagent_constants import TOOL_NAME_PREFIX
from flink_agentic_streams.plan.tools.function_tool import FunctionTool
from flink_agentic_streams.runtime.chat_hook_resolver import ChatHookResolver
from flink_agentic_streams.runtime.close_utils import failure_of, first_or_logged
from flink_agentic_streams.runtime.java_resource_adapter import JavaResourceAdapterImpl
from flink_agentic_streams.runtime.resource_context import ResourceContextImpl
from flink_agentic_streams.runtime.subagent_executor import SubagentExecutor
from flink_agentic_streams.runtime.tool_hook_resolver import ToolHookResolver

# Internal sub-agents can be constructed locally even without a JVM bridge.
_STANDALONE_ADAPTER = JavaResourceAdapterImpl(None)


class ResourceCache:
    """Lazily resolves and caches Resource instances from ResourceProviders.

    Resources are created on first access via their provider's ``provide()`` method
    and cached for subsequent lookups. Supports recursive dependency resolution — a
    resource can depend on other resources.

    Async workers may reuse open resources. Only the operator thread or an
    action worker holding the execution lock can initialize a resource.
    """

    def __init__(
        self,
        resource_providers: Dict[ResourceType, Dict[str, ResourceProvider]],
        config: AgentConfiguration | None = None,
        parent: "ResourceCache | None" = None,
        hook_bindings: list[HookBinding] | None = None,
        can_initialize_resources: Callable[[], bool] | None = None,
        scope: str | None = None,
    ) -> None:
        """Create a ResourceCache from the given resource providers and config.

        Parameters
        ----------
        resource_providers : Dict[ResourceType, Dict[str, ResourceProvider]]
            Two-level mapping of resource type to resource name to provider.
        config : AgentConfiguration | None
            Agent configuration passed to providers during resource creation.
        parent : ResourceCache | None
            Fallback cache for resources not declared in this scope. Resources
            resolved there remain owned by that cache, including their lifecycle.
        hook_bindings : list[HookBinding] | None
            Hook bindings declared in this scope.
        can_initialize_resources : Callable[[], bool] | None
            Whether a non-owner thread may initialize resources. Child scopes
            inherit the root cache's initialization policy.
        scope : str | None
            The owning sub-agent's scope, or None for the root agent.
        """
        self._resource_providers = resource_providers or {}
        self._config = (
            config
            if config is not None
            else parent.get_config()
            if parent is not None
            else AgentConfiguration()
        )
        self._parent = parent
        self._scope = scope
        self._owner = parent._owner if parent is not None else current_thread()
        self._can_initialize_resources = (
            parent._can_initialize_resources
            if parent is not None
            else can_initialize_resources
        )
        self._cache: Dict[ResourceType, Dict[str, Resource]] = {}
        self._subagent_executors: dict[int, SubagentExecutor] = {}
        self._j_resource_adapter: Any = None
        self._resource_context = ResourceContextImpl(self)
        self._tool_hook_resolver = ToolHookResolver(self, hook_bindings or [])
        self._chat_hook_resolver = ChatHookResolver(self, hook_bindings or [])

    def get_java_resource_adapter(self) -> Any:
        """Return this operator's Java bridge, or None in a standalone Python runner."""
        return self._j_resource_adapter

    def get_config(self) -> AgentConfiguration:
        """Return the agent configuration supplying the skill download limits.

        A scope without its own config uses its parent's, so one job uses one
        set of ``SkillOptions`` limits.
        """
        return self._config

    def get_resource_context(self) -> ResourceContextImpl:
        """Return the long-lived ResourceContext owned by this cache."""
        return self._resource_context

    def set_java_resource_adapter(self, j_resource_adapter: Any) -> None:
        """Set Java resource adapter for Java resource providers."""
        self._j_resource_adapter = (
            JavaResourceAdapterImpl(j_resource_adapter)
            if j_resource_adapter is not None
            else None
        )

    def get_resource_providers(self, type: ResourceType) -> Dict[str, ResourceProvider]:
        """Return the providers declared for ``type``, keyed by resource name."""
        return self._resource_providers.get(type, {})

    def has_resource(self, name: str, type: ResourceType) -> bool:
        """Check visible resources without opening one, matching ``get_resource``.

        Chat models and routers share a namespace: either local declaration
        shadows both types in parent scopes. Other resource types inherit by type.

        Resources discovered from MCP servers, Python-owned or Java-owned, are
        reported here once the operator start registers them, so this method
        answers for them without opening anything.
        """
        if type == ResourceType.TOOL and name.startswith(TOOL_NAME_PREFIX):
            return self.has_resource(
                name.removeprefix(TOOL_NAME_PREFIX), ResourceType.AGENT
            )
        return self._has_local_resource(name, type) or (
            self._parent is not None
            and self._can_inherit_resource(name, type)
            and self._parent.has_resource(name, type)
        )

    def _has_local_resource(self, name: str, type: ResourceType) -> bool:
        """Include declared providers and resources inserted through ``put``."""
        cached = self._cache.get(type, {})
        declared = self._resource_providers.get(type, {})
        return name in cached or name in declared

    def _can_inherit_resource(self, name: str, type: ResourceType) -> bool:
        model_types = (ResourceType.CHAT_MODEL, ResourceType.MODEL_ROUTER)
        return type not in model_types or not any(
            self._has_local_resource(name, kind) for kind in model_types
        )

    def put(self, name: str, type: ResourceType, resource: Resource) -> None:
        """Cache an already built resource, so ``close()`` releases it."""
        self._initialize_hook(resource)
        self._cache.setdefault(type, {})[name] = resource
        if type == ResourceType.TOOL:
            self._tool_hook_resolver.invalidate(name)
        elif type in (ResourceType.CHAT_MODEL, ResourceType.MODEL_ROUTER):
            self._chat_hook_resolver.invalidate(name)
        elif type == ResourceType.HOOK:
            self._chat_hook_resolver.clear()

    def _local_mcp_server_for_tool(self, name: str) -> str | None:
        tool = self._cache.get(ResourceType.TOOL, {}).get(name)
        return tool.mcp_server_name if isinstance(tool, MCPServerNameProvider) else None

    def _mcp_server_for_tool(self, name: str) -> str | None:
        if self._parent is not None and not self._has_local_resource(
            name, ResourceType.TOOL
        ):
            server_name = self._parent._mcp_server_for_tool(name)
            if server_name is not None and self._has_local_resource(
                server_name, ResourceType.MCP_SERVER
            ):
                return None
            return server_name
        return self._local_mcp_server_for_tool(name)

    def _initialize_hook(self, resource: Resource) -> None:
        if isinstance(resource, Hook):
            resource.set_java_resource_adapter(self._j_resource_adapter)

    def get_resource(self, name: str, type: ResourceType) -> Resource:
        """Return the resource with any applicable tool hooks."""
        if type == ResourceType.TOOL:
            return self._tool_hook_resolver.resolve(name)
        return self._get_resource(name, type)

    def validate_hook_bindings(self) -> None:
        """Validate hooks after MCP discovery without opening the bound resources."""
        self._tool_hook_resolver.validate_bindings()
        self._chat_hook_resolver.validate_bindings()

    def get_chat_tool_resolver(self) -> ChatToolResolver:
        """Capture the calling scope even when the model setup is inherited."""
        return ChatToolResolver(
            self._resource_context,
            lambda name: self.has_resource(name, ResourceType.TOOL),
            self._j_resource_adapter,
        )

    def get_chat_hooks(self, setup_name: str) -> ChatHookChain:
        """Resolve the hooks independently of the model setup."""
        return self._chat_hook_resolver.resolve(setup_name)

    def _get_resource(self, name: str, type: ResourceType) -> Resource:
        """Get resource by name and type, creating it from its provider if not cached.

        Local chat-model/router names shadow both model types in parent scopes,
        matching ``has_resource``. Other resource types fall back by type.

        Parameters
        ----------
        name : str
            The name of the resource.
        type : ResourceType
            The type of the resource.
        """
        if type == ResourceType.TOOL and name.startswith(TOOL_NAME_PREFIX):
            agent_name = name.removeprefix(TOOL_NAME_PREFIX)
            if self._parent is not None and not self._has_local_resource(
                agent_name, ResourceType.AGENT
            ):
                return self._parent.get_resource(name, type)
            return self._get_subagent_tool(agent_name)
        cached = self._cache.get(type, {}).get(name)
        if cached is not None:
            return cached
        providers = self._resource_providers.get(type)
        if providers is None or name not in providers:
            if self._parent is not None and self._can_inherit_resource(name, type):
                return self._parent.get_resource(name, type)
            msg = f"Resource not found: '{name}' of type {type}"
            raise KeyError(msg)
        if current_thread() is not self._owner and (
            self._can_initialize_resources is None
            or not self._can_initialize_resources()
        ):
            msg = (
                f"Cannot initialize resource '{name}' of type {type.name} in scope "
                f"'{self._scope or 'root'}' from an asynchronous thread. "
                "Initialize it on the action thread before submitting asynchronous work."
            )
            raise RuntimeError(msg)
        resource = providers[name].provide(
            resource_context=self._resource_context,
            config=self._config,
            java_resource_adapter=self._j_resource_adapter or _STANDALONE_ADAPTER,
        )
        if isinstance(resource, FunctionTool) and isinstance(
            resource.func, JavaFunction
        ):
            resource.set_java_resource_adapter(self._j_resource_adapter)
        self._initialize_hook(resource)
        try:
            resource.open()
            if isinstance(resource, SubagentSetup):
                self._subagent_executors[id(resource)] = SubagentExecutor.create(
                    resource, name
                )
        except Exception as failure:
            first_or_logged(failure_of(resource.close), failure, "resource startup")
            raise
        self._cache.setdefault(type, {})[name] = resource
        return resource

    def _get_subagent_tool(self, name: str) -> Tool:
        """Resolve model-facing tool metadata in the scope that owns the subagent."""
        from flink_agentic_streams.plan.subagent import is_internal
        from flink_agentic_streams.runtime.subagent_tool import SubagentTool

        provider = self.get_resource_providers(ResourceType.AGENT).get(name)
        if (
            isinstance(provider, JavaResourceProvider)
            and not is_internal(provider.descriptor)
            and self._j_resource_adapter is not None
        ):
            # External Java subagents execute in Java. Only their schema crosses.
            return self._j_resource_adapter.get_subagent_tool(name)
        return SubagentTool.of(name, self.get_resource(name, ResourceType.AGENT))

    def get_subagent_executor(self, setup: SubagentSetup) -> SubagentExecutor:
        """Find execution state for a setup owned by this scope or an ancestor."""
        executor = self._subagent_executors.get(id(setup))
        if executor is not None:
            return executor
        if self._parent is not None:
            return self._parent.get_subagent_executor(setup)
        msg = "Sub-agent setup must be registered in the current resource scope"
        raise ValueError(msg)

    def close(self) -> None:
        """Clean up all cached resources and close the injected ResourceContext.

        Cascades to ``ResourceContextImpl.close()`` which in turn closes the
        cached ``SkillManager`` (releasing materialized skill temp dirs). This
        is what releases skill resources on operator close, including Flink
        failover when the JVM stays up.

        Every resource is closed even when an earlier one fails, so a single bad
        resource cannot strand the ones behind it, the cache clear, or the
        resource context. The first failure is re-raised; later ones are logged.

        This mirrors the Java ``ResourceCache.close()`` contract. Two differences
        are deliberate. Java catches ``Throwable`` to keep a non-``Exception``
        failure from stopping the loop; the Python equivalent is ``Exception``,
        since it already covers what Java calls ``Error`` (``MemoryError`` and
        friends) while ``BaseException`` would also swallow ``KeyboardInterrupt``
        and ``SystemExit``, which cleanup must not do. And Java attaches later
        failures with ``addSuppressed``; ``ExceptionGroup`` needs 3.11 and this
        package supports 3.10, so later failures are logged instead of attached.
        """
        first_failure: Exception | None = None
        for typed in self._cache.values():
            for resource in typed.values():
                first_failure = first_or_logged(
                    failure_of(resource.close), first_failure, "resource"
                )
        self._tool_hook_resolver.clear()
        self._chat_hook_resolver.clear()
        self._cache.clear()
        self._subagent_executors.clear()
        first_failure = first_or_logged(
            failure_of(self._resource_context.close), first_failure, "resource context"
        )
        if first_failure is not None:
            raise first_failure
