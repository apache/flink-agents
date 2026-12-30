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

package org.apache.flink.agenticstreams.plan.chat;

import org.apache.flink.agenticstreams.api.annotation.Internal;
import org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetup;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.hooks.HookExecutionException;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.tools.Tool;
import org.apache.flink.agenticstreams.plan.resource.python.PythonChatModelSetup;
import org.apache.flink.agenticstreams.plan.resource.python.PythonResourceAdapter;

import javax.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static org.apache.flink.util.Preconditions.checkState;

/** Resolve the ordered resource names of one attempt without modifying the setup. */
@Internal
public final class ChatToolResolver {
    private final ResourceContext context;
    private final Predicate<String> hasTool;
    @Nullable private final PythonResourceAdapter pythonAdapter;

    public ChatToolResolver(
            ResourceContext context,
            Predicate<String> hasTool,
            @Nullable PythonResourceAdapter pythonAdapter) {
        this.context = context;
        this.hasTool = hasTool;
        this.pythonAdapter = pythonAdapter;
    }

    public PythonResourceAdapter getPythonAdapter() {
        checkState(pythonAdapter != null, "No Python bridge for the calling scope");
        return pythonAdapter;
    }

    /** Check additions without opening tools. Initialization failures remain retryable. */
    public void validateAdditions(List<String> configured, List<String> selected) {
        if (configured.equals(selected)) {
            return;
        }
        Set<String> available = new HashSet<>(configured);
        for (String name : selected) {
            if (!available.contains(name) && !hasTool.test(name)) {
                throw new HookExecutionException(
                        "Unknown tool selected by chat hook: " + name, null);
            }
        }
    }

    /** Open selected resources on the action thread, including the caller's peer cache. */
    public List<Tool> prepare(BaseChatModelSetup setup, List<String> names) throws Exception {
        if (names.isEmpty()) {
            return List.of();
        }
        if (setup instanceof PythonChatModelSetup) {
            ((PythonChatModelSetup) setup).prepareChatTools(names, getPythonAdapter());
            return List.of();
        }
        return resolve(setup, names);
    }

    public List<Tool> resolve(BaseChatModelSetup setup, List<String> names) throws Exception {
        return resolve(setup, names, context);
    }

    /** The bridge exposes names only. Obtain metadata from the calling scope for validation. */
    public static List<Tool> selected(
            BaseChatModelSetup setup, List<String> names, RunnerContext ctx) throws Exception {
        if (!(setup instanceof PythonChatModelSetup)) {
            return ((ChatRuntimeContext) ctx).getChatToolResolver().resolve(setup, names);
        }
        List<Tool> selected = new ArrayList<>();
        for (String name : names) {
            selected.add((Tool) ctx.getResource(name, ResourceType.TOOL));
        }
        return selected;
    }

    public static List<Tool> resolve(
            BaseChatModelSetup setup, List<String> names, ResourceContext scope) throws Exception {
        List<String> configured = setup.getToolNames();
        List<Tool> bound = setup.getTools();
        List<Tool> selected = new ArrayList<>();
        Set<String> visible = new HashSet<>();
        for (String name : names) {
            int index = scope == setup.getResourceContext() ? configured.indexOf(name) : -1;
            Tool tool =
                    index >= 0 && index < bound.size()
                            ? bound.get(index)
                            : (Tool) scope.getResource(name, ResourceType.TOOL);
            if (!visible.add(tool.getName())) {
                throw new IllegalArgumentException("Duplicate callable name: " + tool.getName());
            }
            selected.add(tool);
        }
        return selected;
    }
}
