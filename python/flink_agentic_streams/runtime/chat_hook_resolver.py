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
"""Resolve and cache hooked chat setups for one resource scope."""

from __future__ import annotations

from typing import TYPE_CHECKING

from flink_agentic_streams.api.hooks import ChatHookPoint
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.plan.chat.chat_hook_chain import (
    EMPTY_CHAT_HOOKS,
    ChatHookChain,
    NamedChatHook,
)
from flink_agentic_streams.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agentic_streams.runtime.hook_resolver import HookResolver

if TYPE_CHECKING:
    from flink_agentic_streams.api.hooks import HookBinding
    from flink_agentic_streams.api.resource import Resource
    from flink_agentic_streams.plan.hook import Hook
    from flink_agentic_streams.runtime.resource_cache import ResourceCache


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

        self._views: dict[str, HookedChatModelSetup] = {}

    def _validate_hook(self, hook: Hook) -> None:
        hook.validate_for_chat()

    def resolve(self, name: str) -> Resource:
        """Use the caller's tool scope even when all hooks are inherited."""
        if name in self._views:
            return self._views[name]
        setup = self._cache._get_resource(name, ResourceType.CHAT_MODEL)
        inherited = EMPTY_CHAT_HOOKS
        if isinstance(setup, HookedChatModelSetup):
            inherited = setup._hooks
            setup = setup._delegate
        elif not self._bindings:
            return setup
        matches = [b for b in self._bindings if b.target._matches(name, None)]
        if not matches and not (inherited.pre or inherited.post):
            return setup
        pre, post = list(inherited.pre), list(inherited.post)
        for point, hook_name, hook in self._resolve_hooks(matches):
            chain = pre if point == ChatHookPoint.PRE_CHAT else post
            chain.append(NamedChatHook(hook_name, hook.for_chat()))
        resolved = HookedChatModelSetup(
            name,
            setup,
            ChatHookChain(tuple(pre), tuple(post)),
            self._cache.get_chat_tool_resolver(),
        )
        self._views[name] = resolved
        return resolved

    def invalidate(self, name: str) -> None:
        """A local setup or router can shadow an inherited setup."""
        self._views.pop(name, None)

    def clear(self) -> None:
        """Release references to resolved hooks."""
        self._views.clear()
