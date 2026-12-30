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

import org.apache.flink.agenticstreams.api.hooks.HookBinding;
import org.apache.flink.agenticstreams.api.hooks.HookTarget;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.plan.hooks.Hook;
import org.apache.flink.util.function.TriConsumer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Validates and resolves hook bindings for one resource type and scope. */
abstract class HookResolver {
    protected final ResourceCache cache;
    private final ResourceType type;
    protected final List<HookBinding> bindings;

    HookResolver(
            ResourceCache cache,
            List<HookBinding> hookBindings,
            ResourceType type,
            Set<String> supportedPoints) {
        this.cache = cache;
        this.type = type;
        List<HookBinding> selected = new ArrayList<>();
        for (HookBinding binding : hookBindings) {
            if (binding.getTarget().targetType() != type) {
                continue;
            }
            if (!supportedPoints.contains(binding.getHookPoint())) {
                throw new IllegalArgumentException(
                        String.format(
                                "Unsupported %s hook point '%s' for '%s'",
                                typeName(), binding.getHookPoint(), binding.getTarget()));
            }
            selected.add(binding);
        }
        bindings = List.copyOf(selected);
    }

    private String typeName() {
        return type.getValue().replace('_', ' ');
    }

    final void validateBindings() {
        Set<String> hooks = new LinkedHashSet<>();
        for (HookBinding binding : bindings) {
            validateTarget(binding.getTarget());
            hooks.addAll(binding.getHooks());
        }
        for (String name : hooks) {
            try {
                validateHook((Hook) cache.getResource(name, ResourceType.HOOK));
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "Invalid " + typeName() + " hook '" + name + "': " + e.getMessage(), e);
            }
        }
    }

    protected void validateTarget(HookTarget target) {
        for (String name : target.getNames()) {
            if (!cache.hasResource(name, type)) {
                throw new IllegalArgumentException(
                        "Unknown " + typeName() + " hook target: " + name);
            }
        }
    }

    protected abstract void validateHook(Hook hook);

    /** Preserve declaration order and repeated hooks when assembling a chain. */
    protected final void forEachHook(
            List<HookBinding> matches, TriConsumer<String, String, Hook> add) throws Exception {
        for (HookBinding binding : matches) {
            for (String name : binding.getHooks()) {
                add.accept(
                        binding.getHookPoint(),
                        name,
                        (Hook) cache.getResource(name, ResourceType.HOOK));
            }
        }
    }
}
