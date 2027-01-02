/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.flink.agenticstreams.runtime;

import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.hooks.ChatHookPoint;
import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.plan.chat.HookedChatModelSetup;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain;
import org.apache.flink.agenticstreams.plan.hooks.ChatHookChain.NamedHook;
import org.apache.flink.agenticstreams.plan.hooks.Hook;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolves and caches hooked chat setups for one resource scope. */
final class ChatHookResolver extends HookResolver {
    private final Map<String, HookedChatModelSetup> views = new HashMap<>();

    ChatHookResolver(ResourceCache cache, List<HookBinding> hookBindings) {
        super(
                cache,
                hookBindings,
                ResourceType.CHAT_MODEL,
                Set.of(ChatHookPoint.PRE_CHAT, ChatHookPoint.POST_CHAT));
    }

    @Override
    protected void validateHook(Hook hook) {
        hook.validateForChat();
    }

    Resource resolve(String name) throws Exception {
        HookedChatModelSetup view = views.get(name);
        if (view != null) {
            return view;
        }
        Resource resource = cache.resolveResource(name, ResourceType.CHAT_MODEL);
        // An inherited setup still needs the calling scope's tool resolver.
        ChatHookChain inherited = ChatHookChain.EMPTY;
        if (resource instanceof HookedChatModelSetup) {
            HookedChatModelSetup parent = (HookedChatModelSetup) resource;
            inherited = parent.getHooks();
            resource = parent.getDelegate();
        } else if (bindings.isEmpty()) {
            return resource;
        }
        List<HookBinding> matches = new ArrayList<>();
        for (HookBinding binding : bindings) {
            if (binding.getTarget().matches(name, null)) {
                matches.add(binding);
            }
        }
        if (matches.isEmpty() && inherited.isEmpty()) {
            return resource;
        }
        List<NamedHook> pre = new ArrayList<>(inherited.getPreHooks());
        List<NamedHook> post = new ArrayList<>(inherited.getPostHooks());
        forEachHook(
                matches,
                (point, hookName, hook) ->
                        (ChatHookPoint.PRE_CHAT.equals(point) ? pre : post)
                                .add(new NamedHook(hookName, hook.forChat())));
        view =
                new HookedChatModelSetup(
                        name,
                        (BaseChatModelSetup) resource,
                        new ChatHookChain(pre, post),
                        cache.getChatToolResolver());
        views.put(name, view);
        return view;
    }

    void invalidate(String name) {
        views.remove(name);
    }

    void clear() {
        views.clear();
    }
}
