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
    void validateAdditions(List<String> configured, List<String> selected) {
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

    List<Tool> resolve(BaseChatModelSetup setup, List<String> names) throws Exception {
        if (!(setup instanceof PythonChatModelSetup)) {
            return resolve(setup, names, context);
        }
        // The bridge exposes names only. Look up metadata in the captured calling scope.
        List<Tool> selected = new ArrayList<>();
        for (String name : names) {
            selected.add((Tool) context.getResource(name, ResourceType.TOOL));
        }
        return selected;
    }

    public static List<Tool> resolve(
            BaseChatModelSetup setup, List<String> names, ResourceContext scope) throws Exception {
        List<String> configured = setup.getToolNames();
        List<Tool> bound = setup.getTools();
        return resolve(
                names, scope, scope == setup.getResourceContext() ? configured : List.of(), bound);
    }

    List<Tool> resolveExplicit(List<String> names, List<Tool> supplied, List<String> selected)
            throws Exception {
        return resolve(selected, context, names, supplied);
    }

    private static List<Tool> resolve(
            List<String> names, ResourceContext scope, List<String> configured, List<Tool> bound)
            throws Exception {
        List<Tool> selected = new ArrayList<>();
        Set<String> visible = new HashSet<>();
        for (String name : names) {
            int index = configured.indexOf(name);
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
