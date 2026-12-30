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

import org.apache.flink.agenticstreams.api.hooks.ChatHookContext;
import org.apache.flink.agenticstreams.api.hooks.ChatHookPoint;
import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.plan.chat.ChatHookChain;
import org.apache.flink.agenticstreams.plan.hooks.Hook;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Resolves and caches chat hook chains for one resource scope. */
final class ChatHookResolver extends HookResolver {
    private final Map<String, ChatHookChain> chains = new HashMap<>();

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

    ChatHookChain resolve(String name) throws Exception {
        ChatHookChain existing = chains.get(name);
        if (existing != null) {
            return existing;
        }
        ResourceCache parent = cache.getParent();
        ChatHookChain inherited =
                parent != null && cache.canInheritResource(name, ResourceType.CHAT_MODEL)
                        ? parent.getChatHooks(name)
                        : ChatHookChain.EMPTY;
        if (bindings.isEmpty()) {
            return inherited;
        }
        List<HookBinding> matches = new ArrayList<>();
        for (HookBinding binding : bindings) {
            if (binding.getTarget().matches(name, null)) {
                matches.add(binding);
            }
        }
        if (matches.isEmpty()) {
            return inherited;
        }
        List<UnaryOperator<ChatHookContext>> pre = new ArrayList<>(inherited.getPreHooks());
        List<UnaryOperator<ChatHookContext>> post = new ArrayList<>(inherited.getPostHooks());
        forEachHook(
                matches,
                (point, hookName, hook) ->
                        (ChatHookPoint.PRE_CHAT.equals(point) ? pre : post)
                                .add(new ChatHookChain.NamedHook(hookName, hook.forChat())));
        ChatHookChain chain = new ChatHookChain(pre, post);
        chains.put(name, chain);
        return chain;
    }

    void invalidate(String name) {
        chains.remove(name);
    }

    void clear() {
        chains.clear();
    }
}
