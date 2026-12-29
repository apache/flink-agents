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

package org.apache.flink.agenticstreams.api.hooks;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.Internal;

import java.io.Serializable;
import java.util.List;

import static org.apache.flink.agenticstreams.api.utils.StringValidationUtils.requireNonBlank;
import static org.apache.flink.agenticstreams.api.utils.StringValidationUtils.requireNonBlankStrings;

/** One local binding declaration, in registration order. */
@Internal
public final class HookBinding implements Serializable {
    private static final String FIELD_TARGET = "target";
    private static final String FIELD_HOOK_POINT = "hook_point";
    private static final String FIELD_HOOKS = "hooks";

    @JsonProperty(FIELD_TARGET)
    private final HookTarget target;

    @JsonProperty(FIELD_HOOK_POINT)
    private final String hookPoint;

    @JsonProperty(FIELD_HOOKS)
    private final List<String> hooks;

    @JsonCreator
    public HookBinding(
            @JsonProperty(FIELD_TARGET) HookTarget target,
            @JsonProperty(FIELD_HOOK_POINT) String hookPoint,
            @JsonProperty(FIELD_HOOKS) List<String> hooks) {
        if (target == null) {
            throw new IllegalArgumentException("A hook binding requires a target");
        }
        this.target = target;
        this.hookPoint = requireNonBlank(hookPoint, FIELD_HOOK_POINT);
        this.hooks = requireNonBlankStrings(hooks, FIELD_HOOKS);
    }

    public HookTarget getTarget() {
        return target;
    }

    public String getHookPoint() {
        return hookPoint;
    }

    public List<String> getHooks() {
        return hooks;
    }
}
