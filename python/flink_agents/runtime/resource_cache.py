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
from typing import Any, Dict

from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.subagent import SubagentSetup
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.plan.function import JavaFunction
from flink_agents.plan.resource_provider import JavaResourceProvider, ResourceProvider
from flink_agents.plan.tools.function_tool import FunctionTool
from flink_agents.runtime.close_utils import failure_of, first_or_logged
from flink_agents.runtime.resource_context import ResourceContextImpl
from flink_agents.runtime.subagent_executor import SubagentExecutor

# Resource types that fall back to the Java resource cache when neither this
# scope nor any parent scope can resolve them. The Java cache owns the tools and
# prompts a Java MCP server discovered at operator startup; Python wrappers
# delegate to those Java instances without owning their lifecycle.
_JAVA_BRIDGE_RESOURCE_TYPES = frozenset({ResourceType.TOOL, ResourceType.PROMPT})


class ResourceCache:
    """Lazily resolves and caches Resource instances from ResourceProviders.

    Resources are created on first access via their provider's ``provide()`` method
    and cached for subsequent lookups. Supports recursive dependency resolution — a
    resource can depend on other resources.

    This class is designed for single-threaded access within Flink's mailbox
    execution model.
    """

    def __init__(
        self,
        resource_providers: Dict[ResourceType, Dict[str, ResourceProvider]],
        config: AgentConfiguration | None = None,
        parent: "ResourceCache | None" = None,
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
        self._cache: Dict[ResourceType, Dict[str, Resource]] = {}
        self._subagent_executors: dict[int, SubagentExecutor] = {}
        self._j_resource_adapter: Any = None
        self._resource_context = ResourceContextImpl(self)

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
        from flink_agents.runtime.java_resource_adapter import JavaResourceAdapterImpl

        self._j_resource_adapter = JavaResourceAdapterImpl(j_resource_adapter)

    def get_resource_providers(self, type: ResourceType) -> Dict[str, ResourceProvider]:
        """Return the providers declared for ``type``, keyed by resource name."""
        return self._resource_providers.get(type, {})

    def has_resource(self, name: str, type: ResourceType) -> bool:
        """Check visible resources without opening one, matching ``get_resource``.

        Chat models and routers share a namespace: either local declaration
        shadows both types in parent scopes. Other resource types inherit by type.

        Resources only the Java cache owns, such as the tools and prompts a Java
        MCP server exposes, are not reported here: answering would require
        opening them through the bridge, and this method promises not to. A
        lookup for such a name still resolves through ``get_resource``.
        """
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
        self._cache.setdefault(type, {})[name] = resource

    def get_resource(self, name: str, type: ResourceType) -> Resource:
        """Get resource by name and type, creating it from its provider if not cached.

        Local chat-model/router names shadow both model types in parent scopes,
        matching ``has_resource``. Other resource types fall back by type.

        When no Python scope declares the resource and the Java bridge is set,
        tools and prompts additionally fall back to the Java resource cache,
        which owns the resources discovered from Java MCP servers.

        Parameters
        ----------
        name : str
            The name of the resource.
        type : ResourceType
            The type of the resource.
        """
        cached = self._cache.get(type, {}).get(name)
        if cached is not None:
            return cached
        providers = self._resource_providers.get(type)
        if providers is None or name not in providers:
            if self._parent is not None and self._can_inherit_resource(name, type):
                return self._parent.get_resource(name, type)
            return self._java_resource(name, type)
        resource_provider = providers[name]
        if isinstance(resource_provider, JavaResourceProvider):
            from flink_agents.runtime.java_resource_adapter import (
                JavaResourceAdapterImpl,
            )

            resource_provider.set_java_resource_adapter(
                self._j_resource_adapter or JavaResourceAdapterImpl(None)
            )
        resource = resource_provider.provide(
            resource_context=self._resource_context, config=self._config
        )
        if isinstance(resource, FunctionTool) and isinstance(
            resource.func, JavaFunction
        ):
            resource.set_java_resource_adapter(self._j_resource_adapter)
        resource.open()
        if isinstance(resource, SubagentSetup):
            self._subagent_executors[id(resource)] = SubagentExecutor.create(
                resource, name
            )
        self._cache.setdefault(type, {})[name] = resource
        return resource

    def get_subagent_executor(self, setup: SubagentSetup) -> SubagentExecutor:
        """Find execution state for a setup owned by this scope or an ancestor."""
        executor = self._subagent_executors.get(id(setup))
        if executor is not None:
            return executor
        if self._parent is not None:
            return self._parent.get_subagent_executor(setup)
        msg = "Sub-agent setup must be registered in the current resource scope"
        raise ValueError(msg)

    def _java_resource(self, name: str, type: ResourceType) -> Resource:
        """Resolve a tool or prompt through the Java resource cache.

        The Java cache owns MCP discovery results; the wrappers returned here
        delegate to the Java instances without caching or closing them, so the
        Java ``ResourceCache`` keeps the single ownership and lifecycle.

        A tool or prompt that no Python scope declares may still be Java-owned,
        which is why a missing bridge gets its own message: only the Java
        runtime can host what a Java MCP server discovered, so the plain
        "not found" wording would send the reader looking for a declaration
        that was never supposed to exist in Python.
        """
        missing = f"Resource not found: '{name}' of type {type}"
        if type not in _JAVA_BRIDGE_RESOURCE_TYPES:
            raise KeyError(missing)
        if self._j_resource_adapter is None:
            hint = (
                f"{missing}. Tools and prompts exposed by a Java MCP server are"
                " owned by the Java runtime and reached through its resource"
                " bridge, which a standalone Python runtime does not have."
                " Declare the resource in Python, or run the job on the Java"
                " runtime."
            )
            raise KeyError(hint)
        try:
            j_resource = self._j_resource_adapter.getResource(name, type.value)
        except Exception as exc:
            raise KeyError(missing) from exc
        if type == ResourceType.TOOL:
            from flink_agents.runtime.python_java_utils import from_java_tool

            return from_java_tool(j_resource, self._j_resource_adapter)
        from flink_agents.plan.resource.java.java_resource_wrapper import (
            JavaPrompt,
        )

        return JavaPrompt(
            j_prompt=j_resource, j_resource_adapter=self._j_resource_adapter
        )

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
        self._cache.clear()
        self._subagent_executors.clear()
        first_failure = first_or_logged(
            failure_of(self._resource_context.close), first_failure, "resource context"
        )
        if first_failure is not None:
            raise first_failure
