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

package org.apache.flink.agents.integrations.chatmodels.deploymentrouting;

import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.model.BaseChatModelConnection;
import org.apache.flink.agents.api.chat.model.NativeStructuredOutputSupport;
import org.apache.flink.agents.api.resource.Resource;
import org.apache.flink.agents.api.resource.ResourceContext;
import org.apache.flink.agents.api.resource.ResourceDescriptor;
import org.apache.flink.agents.api.resource.ResourceType;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.integrations.chatmodels.deploymentrouting.DeploymentRoutingConnectionConfiguration.Strategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.nio.channels.ClosedByInterruptException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

import static org.apache.flink.agents.integrations.chatmodels.deploymentrouting.DeploymentRoutingConnectionConfiguration.COOLDOWN;
import static org.apache.flink.agents.integrations.chatmodels.deploymentrouting.DeploymentRoutingConnectionConfiguration.MEMBERS;
import static org.apache.flink.agents.integrations.chatmodels.deploymentrouting.DeploymentRoutingConnectionConfiguration.MODELS;
import static org.apache.flink.agents.integrations.chatmodels.deploymentrouting.DeploymentRoutingConnectionConfiguration.STRATEGY;
import static org.apache.flink.agents.integrations.chatmodels.deploymentrouting.DeploymentRoutingConnectionConfiguration.WEIGHTS;

/**
 * A chat model connection that sends each call to one of several chat model connections (its
 * members) and fails over to the next one when a member fails.
 *
 * <p>The members are expected to be deployments of the same model, for example one model served
 * from several regions or accounts. A chat model setup names this connection like any other
 * connection. To choose between different models, use a model router instead.
 *
 * <p>For each call the strategy decides which member is tried first. When a member fails, the next
 * member is called with the same request. Each member is called at most once per call, and this
 * connection does not wait between members. When every member fails, the failure of the member that
 * was tried first is thrown, with the other failures attached as suppressed exceptions.
 *
 * <p>A member that failed while another member answered the same call starts a cooldown. During its
 * cooldown a member is tried after all other members, so a cooldown lowers a member's priority and
 * never excludes it. When the cooldown ends, the member is back in its usual place. Until it has
 * answered, only one call at a time tries it, and the other calls try it last; a call that has no
 * other member left calls it all the same. When every member fails, no cooldown starts. The
 * cooldown state is kept in memory for each parallel subtask and is not part of a checkpoint.
 *
 * <p>The result of a call has a {@code deployment_routing} entry in its metadata: a map with the
 * name of the member that answered ({@code member}) and the names of the members that failed before
 * it in the same call ({@code failed_members}).
 *
 * <p>Supported connection parameters, declared in {@link DeploymentRoutingConnectionConfiguration}.
 * Any other parameter is rejected:
 *
 * <ul>
 *   <li><b>members</b> (required): Names of the chat model connections to route to. The declared
 *       order is the order of the {@code priority} strategy.
 *   <li><b>strategy</b> (optional): {@code priority} (default) tries the members in the declared
 *       order. {@code round_robin} starts each call at the member after the one that was tried
 *       first in the call before. {@code weighted} spreads the calls in proportion to {@code
 *       weights}.
 *   <li><b>weights</b> (optional): Map from member name to a positive integer, for the {@code
 *       weighted} strategy. A member without an entry has weight 1.
 *   <li><b>models</b> (optional): Map from member name to the model name to send to that member. It
 *       replaces the {@code model} parameter of the request for that member.
 *   <li><b>cooldown</b> (optional): How long a failed member is tried last (default: 30 seconds);
 *       zero disables cooldowns. A {@code Duration}, a text such as {@code 30 s} or {@code PT30S},
 *       or an integer number of milliseconds.
 * </ul>
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * public class MyAgent extends Agent {
 *   @ChatModelConnection
 *   public static ResourceDescriptor deployments() {
 *     return ResourceDescriptor.Builder.newBuilder(
 *                     DeploymentRoutingChatModelConnection.class.getName())
 *             .addInitialArgument("members", List.of("eastus", "westus"))
 *             .addInitialArgument("cooldown", Duration.ofSeconds(30))
 *             .build();
 *   }
 * }
 * }</pre>
 */
@Experimental(inProgress = true)
public class DeploymentRoutingChatModelConnection extends BaseChatModelConnection {

    /** Key of the entry this connection adds to {@link ChatResult#getMetadata()}. */
    static final String METADATA_KEY = "deployment_routing";

    private static final Logger LOG =
            LoggerFactory.getLogger(DeploymentRoutingChatModelConnection.class);

    /** Keeps the cooldown arithmetic on the nanosecond clock free of overflow. */
    private static final Duration MAX_COOLDOWN = Duration.ofDays(36500);

    private static final int MAX_CAUSE_DEPTH = 64;

    private static final String NESTING_MESSAGE =
            "a deployment routing connection cannot be a member of a deployment routing connection";

    /**
     * The interface of the plan module that a resource implemented in Python carries. This module
     * depends on the API module only, so the interface is named here.
     */
    private static final String PYTHON_RESOURCE_WRAPPER =
            "org.apache.flink.agents.plan.resource.python.PythonResourceWrapper";

    /**
     * The names of the members that deployment routing connections are resolving on this thread. A
     * resource is cached only after its {@code open()} returns, so connections that list
     * themselves, directly or through each other, would otherwise be created and opened again
     * without end.
     */
    private static final ThreadLocal<Set<String>> RESOLVING_MEMBERS =
            ThreadLocal.withInitial(HashSet::new);

    private final List<Member> members;
    private final Strategy strategy;
    private final Duration cooldown;
    private final long cooldownNanos;
    private final LongSupplier nanoClock;

    /** Guards the selection state and the cooldown state of the members. */
    private final Object lock = new Object();

    /** Index of the member the round robin strategy tried first in the call before. */
    private int lastPicked;

    private boolean opened;

    /**
     * Creates a new deployment routing connection.
     *
     * @param descriptor a resource descriptor contains the initial parameters
     * @param resourceContext the resource context
     * @throws IllegalArgumentException if a parameter is missing or invalid
     */
    public DeploymentRoutingChatModelConnection(
            ResourceDescriptor descriptor, ResourceContext resourceContext) {
        this(descriptor, resourceContext, System::nanoTime);
    }

    // Package-visible so tests can control the clock the cooldowns are measured with.
    DeploymentRoutingChatModelConnection(
            ResourceDescriptor descriptor,
            ResourceContext resourceContext,
            LongSupplier nanoClock) {
        super(descriptor, resourceContext);
        DeploymentRoutingConnectionConfiguration config =
                DeploymentRoutingConnectionConfiguration.fromArguments(
                        descriptor.getInitialArguments());
        List<String> names = parseMembers(config.get(MEMBERS));
        this.strategy = config.get(STRATEGY);
        Map<String, Integer> weights = parseWeights(config.get(WEIGHTS), names, strategy);
        Map<String, String> models = parseModels(config.get(MODELS), names);
        this.cooldown = config.get(COOLDOWN);
        if (cooldown.isNegative()) {
            throw new IllegalArgumentException("cooldown must not be negative, got: " + cooldown);
        }
        this.cooldownNanos =
                (cooldown.compareTo(MAX_COOLDOWN) > 0 ? MAX_COOLDOWN : cooldown).toNanos();
        this.nanoClock = nanoClock;

        this.members = new ArrayList<>(names.size());
        for (String name : names) {
            members.add(
                    new Member(
                            members.size(), name, weights.getOrDefault(name, 1), models.get(name)));
        }
        this.lastPicked = members.size() - 1;
    }

    /**
     * Resolves the members. A name that is not a Java chat model connection of the agent, or that
     * names a deployment routing connection, is rejected here, when the connection is first used.
     * An interruption or a cancellation while a member is created is passed on as it is, like in a
     * call.
     */
    @Override
    public void open() throws Exception {
        Set<String> resolving = RESOLVING_MEMBERS.get();
        try {
            for (Member member : members) {
                if (!resolving.add(member.name)) {
                    // This connection is being created to resolve that name: the connections
                    // list each other.
                    throw new IllegalArgumentException(NESTING_MESSAGE);
                }
                Resource resource;
                try {
                    resource =
                            resourceContext.getResource(
                                    member.name, ResourceType.CHAT_MODEL_CONNECTION);
                } catch (Exception e) {
                    if (Thread.currentThread().isInterrupted() || isCancellation(e)) {
                        // The task is stopping, which says nothing about the member.
                        throw e;
                    }
                    throw new IllegalArgumentException(invalidMember(member.name, reasonOf(e)), e);
                } finally {
                    resolving.remove(member.name);
                }
                if (resource instanceof DeploymentRoutingChatModelConnection) {
                    throw new IllegalArgumentException(invalidMember(member.name, NESTING_MESSAGE));
                }
                if (isPythonResource(resource)) {
                    throw new IllegalArgumentException(
                            invalidMember(
                                    member.name,
                                    "it is a Python connection, and the members have to be Java"
                                            + " chat model connections"));
                }
                if (!(resource instanceof BaseChatModelConnection)) {
                    throw new IllegalArgumentException(
                            invalidMember(
                                    member.name,
                                    "it is not a chat model connection, but "
                                            + (resource == null
                                                    ? "null"
                                                    : resource.getClass().getName())));
                }
                member.connection = (BaseChatModelConnection) resource;
            }
        } finally {
            if (resolving.isEmpty()) {
                RESOLVING_MEMBERS.remove();
            }
        }
        opened = true;
    }

    private static boolean isPythonResource(Resource resource) {
        if (resource == null) {
            return false;
        }
        try {
            // A resource that implements the interface was loaded by a loader that has it.
            return Class.forName(
                            PYTHON_RESOURCE_WRAPPER, false, resource.getClass().getClassLoader())
                    .isInstance(resource);
        } catch (ClassNotFoundException | LinkageError e) {
            // The plan module is not on the class path, so there is no Python resource.
            return false;
        }
    }

    /**
     * The message of the first failure in the cause chain that has one. A resource is created by
     * reflection, so the failure of a member's constructor arrives inside a wrapper without a
     * message. The message of a reflection failure itself, such as a class that is not found, is
     * only a name, so its type is part of the reason.
     */
    private static String reasonOf(Throwable failure) {
        Throwable last = failure;
        int depth = 0;
        for (Throwable current = failure;
                current != null && depth < MAX_CAUSE_DEPTH;
                current = current.getCause(), depth++) {
            if (current.getMessage() != null) {
                return current instanceof ReflectiveOperationException
                        ? current.toString()
                        : current.getMessage();
            }
            last = current;
        }
        return last.toString();
    }

    private static String invalidMember(String name, String reason) {
        return "Cannot use '"
                + name
                + "' as a member of a deployment routing connection: "
                + reason;
    }

    /**
     * Answers with the weakest support among the members, each asked about the request it would
     * receive. The caller decides how to send the schema before a member is chosen, so the answer
     * has to hold for every member.
     */
    @Override
    public NativeStructuredOutputSupport supportsNativeStructuredOutput(
            Object outputSchema, List<Tool> tools, Map<String, Object> modelParams) {
        checkOpened();
        NativeStructuredOutputSupport weakest = NativeStructuredOutputSupport.NATIVE_RECOMMENDED;
        for (Member member : members) {
            NativeStructuredOutputSupport support =
                    Objects.requireNonNull(
                            member.connection.supportsNativeStructuredOutput(
                                    outputSchema,
                                    tools,
                                    member.model == null && modelParams == null
                                            ? null
                                            : member.parameters(modelParams)),
                            () ->
                                    "Member '"
                                            + member.name
                                            + "' returned no native structured output support.");
            if (support == NativeStructuredOutputSupport.INFEASIBLE) {
                LOG.debug("Member '{}' cannot carry the output schema natively.", member.name);
                return NativeStructuredOutputSupport.INFEASIBLE;
            }
            if (support == NativeStructuredOutputSupport.FEASIBLE) {
                weakest = NativeStructuredOutputSupport.FEASIBLE;
            }
        }
        return weakest;
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages, List<Tool> tools, Map<String, Object> modelParams) {
        return route(messages, tools, modelParams, null);
    }

    @Override
    public ChatResult chat(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        return route(messages, tools, modelParams, outputSchema);
    }

    private ChatResult route(
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        checkOpened();
        // Stands for this call at the members whose turn it takes.
        Object call = new Object();
        try {
            return callInOrder(selectOrder(), call, messages, tools, modelParams, outputSchema);
        } finally {
            synchronized (lock) {
                for (Member member : members) {
                    if (member.triedAgainBy == call) {
                        member.triedAgainBy = null;
                    }
                }
            }
        }
    }

    /**
     * Calls the members in {@code order} until one answers.
     *
     * <p>A member that failed and has not answered since is tried by one call at a time: the call
     * that gets to it first takes the turn and keeps it until the member answers, a new cooldown of
     * the member starts, or the call is over. A call that gets to the member in the meantime tries
     * the members it has left before it, and calls the member when none is left: a member is never
     * excluded. So a member that still hangs holds up one call, also after its cooldown has ended,
     * as long as another member answers the other calls.
     */
    private ChatResult callInOrder(
            List<Member> order,
            Object call,
            List<ChatMessage> messages,
            List<Tool> tools,
            Map<String, Object> modelParams,
            Object outputSchema) {
        List<Attempt> failed = new ArrayList<>();
        Deque<Member> remaining = new ArrayDeque<>(order);
        Set<Member> movedBehind = new HashSet<>();
        while (!remaining.isEmpty()) {
            Member member = remaining.poll();
            ChatResult result;
            long startedAt = nanoClock.getAsLong();
            synchronized (lock) {
                if (member.cooling && member.triedAgainBy != null) {
                    // Another call has the turn: the members that are left come first, once.
                    if (!remaining.isEmpty() && movedBehind.add(member)) {
                        remaining.add(member);
                        continue;
                    }
                } else if (member.cooling) {
                    member.triedAgainBy = call;
                }
            }
            try {
                // Every member gets its own copy: a connection may remove entries it consumes.
                Map<String, Object> params = member.parameters(modelParams);
                result =
                        outputSchema == null
                                ? member.connection.chat(messages, tools, params)
                                : member.connection.chat(messages, tools, params, outputSchema);
                if (result == null) {
                    throw new IllegalStateException(
                            "Member '" + member.name + "' returned a null response.");
                }
            } catch (Exception failure) {
                // chat declares no checked exception, but a connection that is written in another
                // JVM language can throw one, and it is a failure of the member like any other.
                if (Thread.currentThread().isInterrupted() || isCancellation(failure)) {
                    // The task is stopping: no other member is tried and nothing is counted.
                    throw failure;
                }
                LOG.debug("Member '{}' failed.", member.name, failure);
                failed.add(new Attempt(member, failure, startedAt));
                continue;
            }
            recordAnswer(member, startedAt, failed);
            return withRoutingMetadata(result, member, failed);
        }
        // Every member failed, which says nothing about a single member: the request itself may
        // be the cause. No cooldown starts, so the next call tries every member again. The
        // failure of the member that was tried first is thrown: members that are known to fail
        // are tried last. Each failure was logged at debug level, like a provider failure that the
        // framework reports through the chat response: a call that fails is no reason for a line
        // in the log at every call.
        Exception first = failed.get(0).failure;
        for (Attempt other : failed.subList(1, failed.size())) {
            if (other.failure != first) {
                first.addSuppressed(other.failure);
            }
        }
        if (first instanceof RuntimeException) {
            throw (RuntimeException) first;
        }
        // A checked exception cannot be thrown from here as it is.
        throw new RuntimeException(first);
    }

    /**
     * The members in the order to try them for one call: first the members in the order of the
     * strategy, then the members that are tried last, the one whose cooldown ends first in front.
     *
     * <p>A member whose cooldown has ended is back in its usual place, unless another call has the
     * turn to try it at this moment (see {@link #callInOrder}).
     */
    private List<Member> selectOrder() {
        long now = nanoClock.getAsLong();
        synchronized (lock) {
            int size = members.size();
            int start = strategy == Strategy.ROUND_ROBIN ? (lastPicked + 1) % size : 0;
            List<Member> order = new ArrayList<>(size);
            List<Member> last = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                Member member = members.get((start + i) % size);
                (member.isTriedLast(now) ? last : order).add(member);
            }
            if (strategy == Strategy.WEIGHTED && !order.isEmpty()) {
                Member picked = pickByWeight(order);
                order.remove(picked);
                order.sort(Comparator.comparingInt((Member member) -> member.weight).reversed());
                order.add(0, picked);
            }
            last.sort(Comparator.comparingLong(member -> member.coolingUntilNanos - now));
            order.addAll(last);
            if (strategy == Strategy.ROUND_ROBIN) {
                lastPicked = order.get(0).index;
            }
            return order;
        }
    }

    /** Smooth weighted round robin: deterministic, and it does not send a run to one member. */
    private static Member pickByWeight(List<Member> candidates) {
        long total = 0;
        Member picked = null;
        for (Member member : candidates) {
            member.currentWeight += member.weight;
            total += member.weight;
            if (picked == null || member.currentWeight > picked.currentWeight) {
                picked = member;
            }
        }
        picked.currentWeight -= total;
        return picked;
    }

    /**
     * {@code answered} proved that the request can be served, so the failures of this call count
     * against the members that failed, and their cooldowns start now.
     *
     * <p>Calls return in any order, and an answer or a failure can come long after its call
     * started. So an outcome changes the state of a member only when it is newer than what the
     * state is based on, and what counts is when the call to the member started. An answer ends a
     * cooldown only when its call started after the newest failed call the cooldown counts. A
     * failure starts a cooldown only when the member has not answered a call that started after the
     * failed one, and when the failed call started after the current cooldown was recorded: an
     * earlier one belongs to what that cooldown counts already, and it does not make the cooldown
     * longer.
     */
    private void recordAnswer(Member answered, long startedAtNanos, List<Attempt> failed) {
        long now = nanoClock.getAsLong();
        List<Attempt> started = new ArrayList<>();
        synchronized (lock) {
            if (!answered.hasAnswered || startedAtNanos - answered.answerStartedAtNanos > 0) {
                answered.hasAnswered = true;
                answered.answerStartedAtNanos = startedAtNanos;
            }
            if (answered.cooling && startedAtNanos - answered.coolingFailureStartedAtNanos > 0) {
                answered.cooling = false;
            }
            if (cooldownNanos > 0) {
                for (Attempt attempt : failed) {
                    Member member = attempt.member;
                    if (member.hasAnswered
                            && member.answerStartedAtNanos - attempt.startedAtNanos > 0) {
                        continue;
                    }
                    if (member.cooling
                            && attempt.startedAtNanos - member.coolingRecordedAtNanos <= 0) {
                        if (attempt.startedAtNanos - member.coolingFailureStartedAtNanos > 0) {
                            member.coolingFailureStartedAtNanos = attempt.startedAtNanos;
                        }
                        continue;
                    }
                    if (!member.isCooling(now)) {
                        started.add(attempt);
                    }
                    member.cooling = true;
                    // A turn that a call still has with the member belongs to the cooldown before.
                    member.triedAgainBy = null;
                    member.coolingFailureStartedAtNanos = attempt.startedAtNanos;
                    member.coolingRecordedAtNanos = now;
                    member.coolingUntilNanos = now + cooldownNanos;
                }
            }
        }
        for (Attempt attempt : started) {
            LOG.warn(
                    "Member '{}' failed while member '{}' answered the same call. It is tried"
                            + " after the other members for {}.",
                    attempt.member.name,
                    answered.name,
                    cooldown,
                    attempt.failure);
        }
    }

    private static ChatResult withRoutingMetadata(
            ChatResult result, Member answered, List<Attempt> failed) {
        List<String> failedMembers = new ArrayList<>(failed.size());
        for (Attempt attempt : failed) {
            failedMembers.add(attempt.member.name);
        }
        Map<String, Object> routing = new HashMap<>();
        routing.put("member", answered.name);
        routing.put("failed_members", failedMembers);
        Map<String, Object> metadata = new HashMap<>(result.getMetadata());
        metadata.put(METADATA_KEY, routing);
        return new ChatResult(
                result.getMessage(),
                result.getModel(),
                result.getResponseId(),
                result.getUsage(),
                result.getFinishReason(),
                metadata);
    }

    /**
     * Whether the cause chain holds an interruption or a cancellation. A timeout is an ordinary
     * failure.
     */
    private static boolean isCancellation(Throwable failure) {
        int depth = 0;
        for (Throwable current = failure;
                current != null && depth < MAX_CAUSE_DEPTH;
                current = current.getCause(), depth++) {
            if (current instanceof InterruptedException
                    || current instanceof ClosedByInterruptException
                    || current instanceof CancellationException) {
                return true;
            }
        }
        return false;
    }

    private void checkOpened() {
        if (!opened) {
            throw new IllegalStateException(
                    "The members are not resolved. Ensure open() is called before chat().");
        }
    }

    private static List<String> parseMembers(List<?> value) {
        if (value.isEmpty()) {
            throw new IllegalArgumentException(
                    "members must be a non-empty list of chat model connection names, got: "
                            + value);
        }
        Set<String> names = new LinkedHashSet<>();
        for (Object element : value) {
            if (!(element instanceof String) || ((String) element).isBlank()) {
                throw new IllegalArgumentException(
                        "members must contain non-blank chat model connection names, got: "
                                + value);
            }
            if (!names.add((String) element)) {
                throw new IllegalArgumentException(
                        "members must not list a connection more than once, got: " + value);
            }
        }
        return new ArrayList<>(names);
    }

    private static Map<String, Integer> parseWeights(
            Map<?, ?> value, List<String> members, Strategy strategy) {
        Map<String, Integer> weights = new HashMap<>();
        if (value == null) {
            return weights;
        }
        if (strategy != Strategy.WEIGHTED) {
            throw new IllegalArgumentException(
                    "weights is only used by the weighted strategy, but the strategy is "
                            + strategy.name().toLowerCase(Locale.ROOT));
        }
        for (Map.Entry<?, ?> entry : memberMap("weights", value, members).entrySet()) {
            weights.put((String) entry.getKey(), parseWeight(entry.getKey(), entry.getValue()));
        }
        return weights;
    }

    private static int parseWeight(Object member, Object value) {
        if (value instanceof Number) {
            try {
                int weight = new BigDecimal(value.toString()).intValueExact();
                if (weight > 0) {
                    return weight;
                }
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Report invalid numeric values with the parameter name below.
            }
        }
        throw new IllegalArgumentException(
                "weights must map a member to a positive integer no greater than "
                        + Integer.MAX_VALUE
                        + ", got "
                        + value
                        + " for '"
                        + member
                        + "'");
    }

    private static Map<String, String> parseModels(Map<?, ?> value, List<String> members) {
        Map<String, String> models = new HashMap<>();
        if (value == null) {
            return models;
        }
        for (Map.Entry<?, ?> entry : memberMap("models", value, members).entrySet()) {
            Object model = entry.getValue();
            if (!(model instanceof String) || ((String) model).isBlank()) {
                throw new IllegalArgumentException(
                        "models must map a member to a non-blank model name, got "
                                + model
                                + " for '"
                                + entry.getKey()
                                + "'");
            }
            models.put((String) entry.getKey(), (String) model);
        }
        return models;
    }

    private static Map<?, ?> memberMap(String parameter, Map<?, ?> value, List<String> members) {
        for (Object key : value.keySet()) {
            if (!(key instanceof String) || !members.contains(key)) {
                throw new IllegalArgumentException(
                        parameter
                                + " names '"
                                + key
                                + "', which is not one of the members "
                                + members);
            }
        }
        return value;
    }

    /** A call to a member that failed, and when that call started. */
    private static final class Attempt {
        private final Member member;
        private final Exception failure;
        private final long startedAtNanos;

        private Attempt(Member member, Exception failure, long startedAtNanos) {
            this.member = member;
            this.failure = failure;
            this.startedAtNanos = startedAtNanos;
        }
    }

    /** One member and its selection state, which is guarded by the connection's lock. */
    private static final class Member {
        private final int index;
        private final String name;
        private final int weight;
        private final String model;
        private BaseChatModelConnection connection;

        private boolean cooling;

        /**
         * When the newest failed call that the cooldown counts started, and when the cooldown
         * started.
         */
        private long coolingFailureStartedAtNanos;

        private long coolingRecordedAtNanos;
        private long coolingUntilNanos;

        /** The call that has the turn to try this member while it has not answered, if any. */
        private Object triedAgainBy;

        /** The start of the newest call to this member that was answered, if there was one. */
        private boolean hasAnswered;

        private long answerStartedAtNanos;

        private long currentWeight;

        private Member(int index, String name, int weight, String model) {
            this.index = index;
            this.name = name;
            this.weight = weight;
            this.model = model;
        }

        /** Whether the cooldown of this member is running. */
        private boolean isCooling(long now) {
            return cooling && coolingUntilNanos - now > 0;
        }

        /**
         * Whether this member is tried after the others: during its cooldown, and after it for as
         * long as a call has the turn to try it again.
         */
        private boolean isTriedLast(long now) {
            return cooling && (triedAgainBy != null || coolingUntilNanos - now > 0);
        }

        /** A copy of the request parameters, with this member's model name when it has one. */
        private Map<String, Object> parameters(Map<String, Object> modelParams) {
            Map<String, Object> params =
                    modelParams == null ? new HashMap<>() : new HashMap<>(modelParams);
            if (model != null) {
                params.put("model", model);
            }
            return params;
        }
    }
}
