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
"""Validate and resolve hook bindings for one resource type and scope."""

from __future__ import annotations

from abc import ABC, abstractmethod
from typing import TYPE_CHECKING

from flink_agentic_streams.api.resource import ResourceType

if TYPE_CHECKING:
    from collections.abc import Iterator

    from flink_agentic_streams.api.hooks import HookBinding, HookTarget
    from flink_agentic_streams.plan.hook import Hook
    from flink_agentic_streams.runtime.resource_cache import ResourceCache


class HookResolver(ABC):
    """Share binding validation and hook lookup across resource types."""

    def __init__(
        self,
        cache: ResourceCache,
        hook_bindings: list[HookBinding],
        resource_type: ResourceType,
        supported_points: set[str],
    ) -> None:
        """Select bindings for this resource type in declaration order."""
        self._cache = cache
        self._resource_type = resource_type
        self._bindings = tuple(
            b for b in hook_bindings if b.target.resource_type == resource_type
        )
        for binding in self._bindings:
            point = binding.hook_point
            if point not in supported_points:
                msg = (
                    f"Unsupported {self._type_name} hook point '{point}' "
                    f"for '{binding.target}'"
                )
                raise ValueError(msg)

    @property
    def _type_name(self) -> str:
        return self._resource_type.value.replace("_", " ")

    def validate_bindings(self) -> None:
        """Validate bound hooks without opening their targets."""
        names: list[str] = []
        for binding in self._bindings:
            self._validate_target(binding.target)
            names.extend(binding.hooks)
        for name in dict.fromkeys(names):
            self._validate_hook(self._cache.get_resource(name, ResourceType.HOOK))

    def _validate_target(self, target: HookTarget) -> None:
        for name in target.names or ():
            if not self._cache.has_resource(name, self._resource_type):
                msg = f"Unknown {self._type_name} hook target: {name}"
                raise ValueError(msg)

    @abstractmethod
    def _validate_hook(self, hook: Hook) -> None: ...

    def _resolve_hooks(
        self, matches: list[HookBinding]
    ) -> Iterator[tuple[str, str, Hook]]:
        """Yield hooks in declaration order, including repeated bindings."""
        for binding in matches:
            for name in binding.hooks:
                hook = self._cache.get_resource(name, ResourceType.HOOK)
                yield binding.hook_point, name, hook
