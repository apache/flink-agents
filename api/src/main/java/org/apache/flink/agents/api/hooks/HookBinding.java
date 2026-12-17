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

package org.apache.flink.agents.api.hooks;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agents.api.annotation.Internal;
import org.apache.flink.agents.api.resource.ResourceType;

import java.io.Serializable;
import java.util.List;

/** One local binding declaration, in registration order. */
@Internal
public final class HookBinding implements Serializable {
    @JsonProperty("resource_type")
    private final String resourceType;

    @JsonProperty("target_name")
    private final String targetName;

    @JsonProperty("hook_point")
    private final String hookPoint;

    @JsonProperty("hooks")
    private final List<String> hooks;

    @JsonCreator
    public HookBinding(
            @JsonProperty("resource_type") String resourceType,
            @JsonProperty("target_name") String targetName,
            @JsonProperty("hook_point") String hookPoint,
            @JsonProperty("hooks") List<String> hooks) {
        ResourceType.fromValue(resourceType);
        if (targetName == null
                || targetName.isBlank()
                || hookPoint == null
                || hookPoint.isBlank()
                || hooks == null
                || hooks.stream().anyMatch(name -> name == null || name.isBlank())) {
            throw new IllegalArgumentException(
                    "Hook bindings require a target, hook point and non-blank hook names");
        }
        this.resourceType = resourceType;
        this.targetName = targetName;
        this.hookPoint = hookPoint;
        this.hooks = List.copyOf(hooks);
    }

    public String getResourceType() {
        return resourceType;
    }

    public String getTargetName() {
        return targetName;
    }

    public String getHookPoint() {
        return hookPoint;
    }

    public List<String> getHooks() {
        return hooks;
    }
}
