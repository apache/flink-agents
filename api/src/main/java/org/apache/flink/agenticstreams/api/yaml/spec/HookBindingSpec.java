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

package org.apache.flink.agenticstreams.api.yaml.spec;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.hooks.ChatHookPoint;
import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.hooks.ToolHookPoint;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import java.util.List;

/** An agent-scoped YAML binding of named hooks to a resource selection. */
@Internal
public final class HookBindingSpec {
    private final HookBinding binding;

    @JsonCreator
    public HookBindingSpec(
            @JsonProperty(value = "target", required = true) HookTargetSpec target,
            @JsonProperty(value = "hook_point", required = true) String hookPoint,
            @JsonProperty(value = "hooks", required = true) List<String> hooks) {
        binding = new HookBinding(target == null ? null : target.toHookTarget(), hookPoint, hooks);
        if (binding.getTarget().targetType() == ResourceType.CHAT_MODEL) {
            if (!ChatHookPoint.PRE_CHAT.equals(hookPoint)
                    && !ChatHookPoint.POST_CHAT.equals(hookPoint)) {
                throw new IllegalArgumentException(
                        "Expected hook_point to be pre_chat or post_chat");
            }
        } else if (!ToolHookPoint.PRE_CALL.equals(hookPoint)
                && !ToolHookPoint.POST_CALL.equals(hookPoint)) {
            throw new IllegalArgumentException("Expected hook_point to be pre_call or post_call");
        }
        if (binding.getHooks().isEmpty()) {
            throw new IllegalArgumentException("Expected at least one hook in a YAML binding");
        }
    }

    public HookBinding toHookBinding() {
        return binding;
    }
}
