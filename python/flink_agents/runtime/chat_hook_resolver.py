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
"""Resolve and cache chat hook chains for one resource scope."""

from __future__ import annotations

from typing import TYPE_CHECKING

from flink_agents.api.hooks import ChatHookPoint
from flink_agents.api.resource import ResourceType
from flink_agents.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agents.runtime.hook_resolver import HookResolver

if TYPE_CHECKING:
    from flink_agents.api.hooks import HookBinding
    from flink_agents.api.resource import Resource
    from flink_agents.plan.hook import Hook
    from flink_agents.runtime.resource_cache import ResourceCache


class ChatHookResolver(HookResolver):
    """Combine inherited and local hooks without taking ownership of models."""

    def __init__(self, cache: ResourceCache, hook_bindings: list[HookBinding]) -> None:
        """Select chat hooks for this scope."""
        super().__init__(
            cache,
            hook_bindings,
            ResourceType.CHAT_MODEL,
            {ChatHookPoint.PRE_CHAT, ChatHookPoint.POST_CHAT},
        )

    def _validate_hook(self, hook: Hook) -> None:
        hook.validate_for_chat()

    def _create_view(self, name: str, resource: Resource) -> Resource:
        if not self._bindings:
            return resource
        matches = [b for b in self._bindings if b.target._matches(name, None)]
        if not matches:
            return resource

        if isinstance(resource, HookedChatModelSetup):
            delegate = resource._delegate
            pre, post = list(resource._pre), list(resource._post)
        else:
            delegate = resource
            pre, post = [], []
        for point, hook in self._resolve_hooks(matches):
            chain = pre if point == ChatHookPoint.PRE_CHAT else post
            chain.append(hook.for_chat())

        return HookedChatModelSetup(delegate, tuple(pre), tuple(post))
