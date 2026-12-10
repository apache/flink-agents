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

if TYPE_CHECKING:
    from flink_agents.api.hooks import HookBinding
    from flink_agents.api.resource import Resource
    from flink_agents.runtime.resource_cache import ResourceCache


class ChatHookResolver:
    """Combine inherited and local hooks without taking ownership of models."""

    def __init__(self, cache: ResourceCache, hook_bindings: list[HookBinding]) -> None:
        """Keep local bindings in declaration order."""
        self._cache = cache
        self._chat_bindings: list[HookBinding] = []
        self._chat_views: dict[str, HookedChatModelSetup] = {}
        for binding in hook_bindings:
            if binding.target.resource_type != ResourceType.CHAT_MODEL:
                continue
            point = binding.hook_point
            if point not in (ChatHookPoint.PRE_CHAT, ChatHookPoint.POST_CHAT):
                msg = f"Unsupported chat hook point '{point}' for '{binding.target}'"
                raise ValueError(msg)
            self._chat_bindings.append(binding)

    def validate_bindings(self) -> None:
        """Check bindings without opening models."""
        names: list[str] = []
        for binding in self._chat_bindings:
            for target in binding.target.names or ():
                if not self._cache.has_resource(target, ResourceType.CHAT_MODEL):
                    msg = f"Unknown chat hook target: {target}"
                    raise ValueError(msg)
            names.extend(binding.hooks)
        for name in dict.fromkeys(names):
            self._cache.get_resource(name, ResourceType.HOOK).validate_for_chat()

    def resolve(self, name: str) -> Resource:
        """Return the model as seen from the calling scope."""
        if name in self._chat_views:
            return self._chat_views[name]
        model = self._cache._get_resource(name, ResourceType.CHAT_MODEL)
        bindings = [b for b in self._chat_bindings if b.target._matches(name, None)]
        if not bindings:
            return model

        if isinstance(model, HookedChatModelSetup):
            delegate = model._delegate
            pre, post = list(model._pre), list(model._post)
        else:
            delegate = model
            pre, post = [], []
        for binding in bindings:
            chain = pre if binding.hook_point == ChatHookPoint.PRE_CHAT else post
            for hook_name in binding.hooks:
                hook = self._cache.get_resource(hook_name, ResourceType.HOOK)
                chain.append(hook.for_chat())

        view = HookedChatModelSetup(delegate, tuple(pre), tuple(post))
        self._chat_views[name] = view
        return view

    def invalidate(self, name: str) -> None:
        """Discard the view when a model is replaced."""
        self._chat_views.pop(name, None)

    def clear(self) -> None:
        """Release references to all views in this scope."""
        self._chat_views.clear()
