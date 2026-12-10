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

package org.apache.flink.agents.runtime;

import org.apache.flink.agents.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agents.api.hooks.ChatHookContext;
import org.apache.flink.agents.api.hooks.ChatHookPoint;
import org.apache.flink.agents.api.hooks.HookBinding;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.plan.chat.HookedChatModelSetup;
import org.apache.flink.agents.plan.hooks.Hook;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Resolves and caches chat hook chains for one resource scope. */
final class ChatHookResolver {
    private final ResourceCache cache;
    private final List<HookBinding> chatBindings = new ArrayList<>();
    private final Map<String, BaseChatModelSetup> chatViews = new HashMap<>();

    ChatHookResolver(ResourceCache cache, List<HookBinding> hookBindings) {
        this.cache = cache;
        for (HookBinding binding : hookBindings) {
            if (binding.getTarget().targetType() != ResourceType.CHAT_MODEL) {
                continue;
            }
            String point = binding.getHookPoint();
            if (!ChatHookPoint.PRE_CHAT.equals(point) && !ChatHookPoint.POST_CHAT.equals(point)) {
                throw new IllegalArgumentException(
                        String.format(
                                "Unsupported chat hook point '%s' for '%s'",
                                point, binding.getTarget()));
            }
            chatBindings.add(binding);
        }
    }

    void validateBindings() {
        Set<String> hooks = new LinkedHashSet<>();
        for (HookBinding binding : chatBindings) {
            for (String name : binding.getTarget().getNames()) {
                if (!cache.hasResource(name, ResourceType.CHAT_MODEL)) {
                    throw new IllegalArgumentException("Unknown chat hook target: " + name);
                }
            }
            hooks.addAll(binding.getHooks());
        }
        for (String hook : hooks) {
            try {
                ((Hook) cache.getResource(hook, ResourceType.HOOK)).validateForChat();
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "Invalid chat hook '" + hook + "': " + e.getMessage(), e);
            }
        }
    }

    Resource resolve(String name) throws Exception {
        BaseChatModelSetup view = chatViews.get(name);
        if (view != null) {
            return view;
        }
        Resource resource = cache.resolveResource(name, ResourceType.CHAT_MODEL);
        List<HookBinding> bindings = new ArrayList<>();
        for (HookBinding binding : chatBindings) {
            if (binding.getTarget().matches(name, null)) {
                bindings.add(binding);
            }
        }
        if (bindings.isEmpty()) {
            return resource;
        }
        BaseChatModelSetup delegate = (BaseChatModelSetup) resource;
        List<UnaryOperator<ChatHookContext>> pre = new ArrayList<>();
        List<UnaryOperator<ChatHookContext>> post = new ArrayList<>();
        if (delegate instanceof HookedChatModelSetup) {
            HookedChatModelSetup inherited = (HookedChatModelSetup) delegate;
            pre.addAll(inherited.getPreHooks());
            post.addAll(inherited.getPostHooks());
            delegate = inherited.getDelegate();
        }
        for (HookBinding binding : bindings) {
            for (String hook : binding.getHooks()) {
                Hook hookResource = (Hook) cache.getResource(hook, ResourceType.HOOK);
                (ChatHookPoint.PRE_CHAT.equals(binding.getHookPoint()) ? pre : post)
                        .add(hookResource.forChat());
            }
        }
        view = new HookedChatModelSetup(delegate, pre, post);
        chatViews.put(name, view);
        return view;
    }

    void invalidate(String name) {
        chatViews.remove(name);
    }

    void clear() {
        chatViews.clear();
    }
}
