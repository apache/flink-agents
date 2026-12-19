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

package org.apache.flink.agents.plan.subagent;

import org.apache.flink.agents.api.agents.Agent;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.skills.SkillSourceSpec;
import org.apache.flink.agents.plan.AgentPlan;

import javax.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Thread-local cycle detection, ancestor-frame tracking, and binding-aware plan reuse for sub-agent
 * compilation.
 *
 * <p>Completed plans with zero ancestor dependencies are memoized per {@link Agent} instance, so
 * the same instance registered under several names (or reachable through several parents) shares
 * one compiled plan. Ancestor-dependent plans are memoized per {@code (agent, dependencies)} and
 * re-evaluated against the active ancestor stack. Cycles are rejected consistently — whether or not
 * they run through the root agent — by tracking the agents currently being compiled; encountering
 * one again reports the resource-name path of the cycle. The root caller owns the state: {@link
 * #begin} returns {@code true} for it and it must call {@link #end} in a finally block.
 */
public final class InternalSubagentCompilationHelper {

    /** Immutable snapshot of an enclosing agent's unaugmented resources. */
    public static final class AncestorFrame {
        private final int depth;
        private final Map<String, ResourceDescriptor> unaugmentedChatModels;
        private final Set<String> modelRouterNames;
        private final List<SkillSourceSpec> ownSkillSources;
        private final List<SkillSourceSpec> effectiveSkillSources;

        public AncestorFrame(
                int depth,
                Map<String, ResourceDescriptor> unaugmentedChatModels,
                Set<String> modelRouterNames,
                List<SkillSourceSpec> ownSkillSources,
                List<SkillSourceSpec> effectiveSkillSources) {
            this.depth = depth;
            this.unaugmentedChatModels =
                    Collections.unmodifiableMap(new LinkedHashMap<>(unaugmentedChatModels));
            this.modelRouterNames =
                    Collections.unmodifiableSet(new LinkedHashSet<>(modelRouterNames));
            this.ownSkillSources = Collections.unmodifiableList(new ArrayList<>(ownSkillSources));
            this.effectiveSkillSources =
                    Collections.unmodifiableList(new ArrayList<>(effectiveSkillSources));
        }

        public int getDepth() {
            return depth;
        }

        public Map<String, ResourceDescriptor> getUnaugmentedChatModels() {
            return unaugmentedChatModels;
        }

        public Set<String> getModelRouterNames() {
            return modelRouterNames;
        }

        public List<SkillSourceSpec> getOwnSkillSources() {
            return ownSkillSources;
        }

        public List<SkillSourceSpec> getEffectiveSkillSources() {
            return effectiveSkillSources;
        }
    }

    /** Result of a root-only candidate lookup from an ancestor frame. */
    public static final class CandidateLookupResult {
        @Nullable private final AncestorFrame ownerFrame;
        @Nullable private final ResourceDescriptor descriptor;

        public CandidateLookupResult(
                @Nullable AncestorFrame ownerFrame, @Nullable ResourceDescriptor descriptor) {
            this.ownerFrame = ownerFrame;
            this.descriptor = descriptor;
        }

        @Nullable
        public AncestorFrame getOwnerFrame() {
            return ownerFrame;
        }

        @Nullable
        public ResourceDescriptor getDescriptor() {
            return descriptor;
        }

        public boolean isFound() {
            return ownerFrame != null && descriptor != null;
        }
    }

    private enum DependencyKind {
        CANDIDATE_LOOKUP,
        NEAREST_INHERITED_SKILLS
    }

    private static final class BindingDependency {
        private final DependencyKind kind;
        @Nullable private final String name;
        private final int resolvedDepth;
        @Nullable private final ResourceDescriptor descriptor;
        @Nullable private final List<SkillSourceSpec> skillSources;

        private BindingDependency(
                DependencyKind kind,
                @Nullable String name,
                int resolvedDepth,
                @Nullable ResourceDescriptor descriptor,
                @Nullable List<SkillSourceSpec> skillSources) {
            this.kind = kind;
            this.name = name;
            this.resolvedDepth = resolvedDepth;
            this.descriptor = descriptor;
            this.skillSources = skillSources;
        }
    }

    private static final class CachedDependentPlan {
        private final List<BindingDependency> dependencies;
        private final AgentPlan plan;

        private CachedDependentPlan(List<BindingDependency> dependencies, AgentPlan plan) {
            this.dependencies = dependencies;
            this.plan = plan;
        }
    }

    private static final class DependencyFrame {
        private final int childDepth;
        private final List<BindingDependency> dependencies = new ArrayList<>();

        private DependencyFrame(int childDepth) {
            this.childDepth = childDepth;
        }
    }

    /**
     * Memoized plans, the agents currently being compiled, ancestor stack, and dependency stack.
     */
    private static final class State {
        private final Map<Agent, AgentPlan> compiledIndependent = new IdentityHashMap<>();
        private final Map<Agent, List<CachedDependentPlan>> compiledDependent =
                new IdentityHashMap<>();
        private final Map<Agent, String> compiling = new IdentityHashMap<>();
        private final Deque<String> path = new ArrayDeque<>();
        private final List<AncestorFrame> ancestorStack = new ArrayList<>();
        private final Deque<DependencyFrame> depFrames = new ArrayDeque<>();
    }

    private static final ThreadLocal<State> STATE = new ThreadLocal<>();

    private InternalSubagentCompilationHelper() {}

    /**
     * Marks the start of a compilation walk. Call once from the root {@code AgentPlan} constructor;
     * the root is registered as being compiled, so a cycle running through it is detected like any
     * other.
     *
     * @return {@code true} if this call created the state (i.e. this is the root); the caller must
     *     call {@link #end()} in its {@code finally} block.
     */
    public static boolean begin(Agent root) {
        boolean owner = STATE.get() == null;
        if (owner) {
            STATE.set(new State());
            // Nested plans call begin too; only the owner registers the root (a cycle through it
            // must be reported like any other).
            STATE.get().compiling.put(root, "<root>");
            STATE.get().path.addLast("<root>");
        }
        return owner;
    }

    /** Cleans up the thread-local state. Only call when {@link #begin} returned true. */
    public static void end() {
        STATE.remove();
    }

    public static int currentDepth() {
        State state = STATE.get();
        return state == null ? 0 : state.ancestorStack.size();
    }

    public static boolean hasAncestors() {
        State state = STATE.get();
        return state != null && !state.ancestorStack.isEmpty();
    }

    @Nullable
    public static AncestorFrame rootFrame() {
        State state = STATE.get();
        if (state == null || state.ancestorStack.isEmpty()) {
            return null;
        }
        return state.ancestorStack.get(0);
    }

    public static void pushFrame(AncestorFrame frame) {
        STATE.get().ancestorStack.add(frame);
    }

    public static void popFrame() {
        List<AncestorFrame> stack = STATE.get().ancestorStack;
        stack.remove(stack.size() - 1);
    }

    private static void recordDependency(BindingDependency dep) {
        State state = STATE.get();
        if (state == null || state.depFrames.isEmpty()) {
            return;
        }
        DependencyFrame frame = state.depFrames.peekLast();
        if (dep.resolvedDepth < frame.childDepth) {
            frame.dependencies.add(dep);
        }
    }

    private static void propagateDependencies(State state, List<BindingDependency> deps) {
        if (state.depFrames.isEmpty()) {
            return;
        }
        DependencyFrame callerFrame = state.depFrames.peekLast();
        for (BindingDependency dep : deps) {
            if (dep.resolvedDepth < callerFrame.childDepth) {
                callerFrame.dependencies.add(dep);
            }
        }
    }

    private static CandidateLookupResult lookupRootCandidateRaw(String candidateName) {
        AncestorFrame root = rootFrame();
        if (root == null) {
            return new CandidateLookupResult(null, null);
        }
        if (root.getModelRouterNames().contains(candidateName)) {
            return new CandidateLookupResult(null, null);
        }
        ResourceDescriptor desc = root.getUnaugmentedChatModels().get(candidateName);
        if (desc == null) {
            return new CandidateLookupResult(null, null);
        }
        return new CandidateLookupResult(root, desc);
    }

    /**
     * Looks up an unaugmented candidate {@code CHAT_MODEL} in {@code <root>} and records the
     * dependency on the active sub-agent frame, matching runtime root-only {@code ResourceCache}
     * fallback inheritance and {@code MODEL_ROUTER} shadowing.
     */
    public static CandidateLookupResult lookupRootCandidate(String candidateName) {
        CandidateLookupResult result = lookupRootCandidateRaw(candidateName);
        List<SkillSourceSpec> ownerSkills =
                result.isFound() ? result.getOwnerFrame().getEffectiveSkillSources() : null;
        recordDependency(
                new BindingDependency(
                        DependencyKind.CANDIDATE_LOOKUP,
                        candidateName,
                        0,
                        result.getDescriptor(),
                        ownerSkills));
        return result;
    }

    /** Records a dependency on {@code <root>}'s effective skill sources and returns them. */
    public static List<SkillSourceSpec> recordInheritedSkillsDependency() {
        AncestorFrame root = rootFrame();
        List<SkillSourceSpec> effective =
                root == null ? Collections.emptyList() : root.getEffectiveSkillSources();
        if (root != null) {
            recordDependency(
                    new BindingDependency(
                            DependencyKind.NEAREST_INHERITED_SKILLS, null, 0, null, effective));
        }
        return effective;
    }

    private static boolean dependencyMatches(BindingDependency dep) {
        if (dep.kind == DependencyKind.CANDIDATE_LOOKUP) {
            CandidateLookupResult current = lookupRootCandidateRaw(dep.name);
            List<SkillSourceSpec> currentOwnerSkills =
                    current.isFound() ? current.getOwnerFrame().getEffectiveSkillSources() : null;
            return Objects.equals(current.getDescriptor(), dep.descriptor)
                    && Objects.equals(currentOwnerSkills, dep.skillSources);
        }
        if (dep.kind == DependencyKind.NEAREST_INHERITED_SKILLS) {
            AncestorFrame root = rootFrame();
            List<SkillSourceSpec> currentEffective =
                    root == null ? Collections.emptyList() : root.getEffectiveSkillSources();
            return Objects.equals(currentEffective, dep.skillSources);
        }
        return false;
    }

    /**
     * Returns the previously compiled plan for {@code child}, compiling it once per compatible
     * ancestor binding context.
     *
     * @param child the agent to resolve a plan for.
     * @param name the resource name {@code child} is registered under; used for the cycle report.
     * @param compiler compiles the agent on first encounter.
     * @throws IllegalStateException when {@code child} is already being compiled higher up the
     *     stack, reporting the resource-name path of the cycle.
     */
    public static AgentPlan getOrCompile(Agent child, String name, Compiler compiler)
            throws Exception {
        State state = STATE.get();
        AgentPlan independent = state.compiledIndependent.get(child);
        if (independent != null) {
            return independent;
        }
        List<CachedDependentPlan> dependentEntries = state.compiledDependent.get(child);
        if (dependentEntries != null) {
            for (CachedDependentPlan entry : dependentEntries) {
                boolean allMatch = true;
                for (BindingDependency dep : entry.dependencies) {
                    if (!dependencyMatches(dep)) {
                        allMatch = false;
                        break;
                    }
                }
                if (allMatch) {
                    propagateDependencies(state, entry.dependencies);
                    return entry.plan;
                }
            }
        }
        if (state.compiling.containsKey(child)) {
            throw new IllegalStateException(
                    "Cyclic sub-agent definition detected: " + cyclePath(state, child, name));
        }
        state.compiling.put(child, name);
        state.path.addLast(name);
        DependencyFrame depFrame = new DependencyFrame(currentDepth());
        state.depFrames.addLast(depFrame);
        try {
            AgentPlan plan = compiler.compile(child);
            state.depFrames.removeLast();
            if (depFrame.dependencies.isEmpty()) {
                state.compiledIndependent.put(child, plan);
            } else {
                state.compiledDependent
                        .computeIfAbsent(child, ignored -> new ArrayList<>())
                        .add(new CachedDependentPlan(depFrame.dependencies, plan));
                propagateDependencies(state, depFrame.dependencies);
            }
            return plan;
        } catch (Throwable t) {
            if (state.depFrames.peekLast() == depFrame) {
                state.depFrames.removeLast();
            }
            throw t;
        } finally {
            state.compiling.remove(child);
            state.path.removeLast();
        }
    }

    /** The resource-name path from the first occurrence of {@code child} back to itself. */
    private static String cyclePath(State state, Agent child, String name) {
        List<String> names = new ArrayList<>(state.path);
        int start = 0;
        for (int i = 0; i < names.size(); i++) {
            if (names.get(i).equals(state.compiling.get(child))) {
                start = i;
                break;
            }
        }
        StringBuilder builder = new StringBuilder();
        for (int i = start; i < names.size(); i++) {
            if (builder.length() > 0) {
                builder.append(" -> ");
            }
            builder.append(names.get(i));
        }
        builder.append(" -> ").append(name);
        return builder.toString();
    }

    /** Compilation callback that may throw checked exceptions. */
    @FunctionalInterface
    public interface Compiler {
        AgentPlan compile(Agent agent) throws Exception;
    }
}
