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
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Resolves and caches chat hook chains for one resource scope. */
final class ChatHookResolver extends HookResolver {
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

    @Override
    protected Resource createView(String name, Resource resource) throws Exception {
        if (bindings.isEmpty()) {
            return resource;
        }
        List<HookBinding> matches = new ArrayList<>();
        for (HookBinding binding : bindings) {
            if (binding.getTarget().matches(name, null)) {
                matches.add(binding);
            }
        }
        if (matches.isEmpty()) {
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
        forEachHook(
                matches,
                (point, hook) ->
                        (ChatHookPoint.PRE_CHAT.equals(point) ? pre : post).add(hook.forChat()));
        return new HookedChatModelSetup(delegate, pre, post);
    }
}
