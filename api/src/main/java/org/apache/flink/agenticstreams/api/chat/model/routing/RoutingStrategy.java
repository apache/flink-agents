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

package org.apache.flink.agenticstreams.api.chat.model.routing;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Internal;

import javax.annotation.Nullable;

import java.io.Serializable;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The immutable, serializable <b>declaration</b> of a routing strategy: which kind of routing
 * behavior is configured ({@link RoutingStrategyType}) and its arguments. Declarations carry no
 * executable logic — execution lives in the plan layer, which resolves an executor for the declared
 * type (built-ins) or instantiates the referenced {@link CustomRoutingExecutor} ({@code CUSTOM}).
 *
 * <p>Built-ins are produced by the {@link Strategies} factories; the declaration serializes into
 * the agent plan as a language-neutral type tag plus arguments, so a non-Java runtime can execute
 * the same plan with its own executors.
 */
@Experimental(since = ApiVersions.V1_0_0)
public final class RoutingStrategy implements Serializable {

    private static final long serialVersionUID = 2L;

    /** Argument key: the judge chat-model name ({@code LLM_JUDGE}). */
    @Internal public static final String ARG_JUDGE_MODEL = "judge_model";

    /** Argument key: optional judge system-prompt template ({@code LLM_JUDGE}). */
    @Internal public static final String ARG_PROMPT_TEMPLATE = "prompt_template";

    /**
     * Argument key: optional cap (in characters) on the conversation context included in the judge
     * or decision-model input ({@code LLM_JUDGE}, {@code DECISION_MODEL}). Unset means the model
     * sees the complete message list.
     */
    @Internal public static final String ARG_MAX_CONTEXT_CHARS = "max_context_chars";

    /** Argument key: the decision-model setup name ({@code DECISION_MODEL}). */
    @Internal public static final String ARG_DECISION_MODEL = "decision_model";

    /**
     * Argument key: optional instructions for the decision model's choice question ({@code
     * DECISION_MODEL}). Unset means the built-in instruction is used.
     */
    @Internal public static final String ARG_INSTRUCTIONS = "instructions";

    /**
     * Argument key: optional minimum probability of the chosen candidate ({@code DECISION_MODEL}).
     * A choice whose probability is below it abstains to the router's default model.
     */
    @Internal public static final String ARG_MIN_PROBABILITY = "min_probability";

    /** Argument key: the candidate-to-regex rule map ({@code RULE_BASED}). */
    @Internal public static final String ARG_RULES = "rules";

    /**
     * The flags rule patterns are compiled with — shared by declaration validation (below) and the
     * plan-side execution compile, so the two sites cannot drift.
     */
    @Internal public static final int RULE_PATTERN_FLAGS = Pattern.CASE_INSENSITIVE;

    private final RoutingStrategyType type;
    private final Map<String, Object> arguments;

    /** Only present for {@link RoutingStrategyType#CUSTOM}. */
    @Nullable private final String executorClass;

    public RoutingStrategy(
            RoutingStrategyType type,
            Map<String, Object> arguments,
            @Nullable String executorClass) {
        this(type, arguments, executorClass, true);
    }

    private RoutingStrategy(
            RoutingStrategyType type,
            Map<String, Object> arguments,
            @Nullable String executorClass,
            boolean validate) {
        if (type == null) {
            throw new IllegalArgumentException("Routing strategy type must be non-null.");
        }
        this.type = type;
        this.arguments =
                arguments == null
                        ? Collections.emptyMap()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
        this.executorClass = executorClass;
        if (validate) {
            validate();
        }
    }

    /**
     * Decodes a declaration read back from a router's descriptor without applying the per-type
     * argument rules; {@link #validate()} applies them. The plan validates once when the agent plan
     * is built, and the router resource then only decodes. The fluent factories in {@link
     * Strategies} use the constructor, which validates as the declaration is written.
     */
    @Internal
    public static RoutingStrategy parse(
            RoutingStrategyType type,
            Map<String, Object> arguments,
            @Nullable String executorClass) {
        return new RoutingStrategy(type, arguments, executorClass, false);
    }

    /**
     * The declaration's argument rules — the single source of truth for per-type validation.
     *
     * @throws IllegalArgumentException when a rule is broken
     */
    @Internal
    public void validate() {
        switch (type) {
            case LLM_JUDGE:
                Object judge = arguments.get(ARG_JUDGE_MODEL);
                if (!(judge instanceof String) || ((String) judge).isEmpty()) {
                    throw new IllegalArgumentException(
                            "Strategies.llm requires a non-empty '" + ARG_JUDGE_MODEL + "'.");
                }
                Object template = arguments.get(ARG_PROMPT_TEMPLATE);
                if (template != null
                        && (!(template instanceof String) || ((String) template).isEmpty())) {
                    throw new IllegalArgumentException(
                            "'"
                                    + ARG_PROMPT_TEMPLATE
                                    + "' must be a non-empty String when provided.");
                }
                validateMaxContextChars(arguments.get(ARG_MAX_CONTEXT_CHARS));
                break;
            case DECISION_MODEL:
                Object decisionModel = arguments.get(ARG_DECISION_MODEL);
                if (!(decisionModel instanceof String) || ((String) decisionModel).isEmpty()) {
                    throw new IllegalArgumentException(
                            "Strategies.decision requires a non-empty '"
                                    + ARG_DECISION_MODEL
                                    + "'.");
                }
                Object instructions = arguments.get(ARG_INSTRUCTIONS);
                if (instructions != null
                        && (!(instructions instanceof String)
                                || ((String) instructions).isBlank())) {
                    throw new IllegalArgumentException(
                            "'" + ARG_INSTRUCTIONS + "' must be a non-empty String when provided.");
                }
                Object minProbability = arguments.get(ARG_MIN_PROBABILITY);
                if (minProbability != null
                        && (!(minProbability instanceof Number)
                                || !isProbability(((Number) minProbability).doubleValue()))) {
                    throw new IllegalArgumentException(
                            "'"
                                    + ARG_MIN_PROBABILITY
                                    + "' must be a number between 0 and 1 when provided.");
                }
                validateMaxContextChars(arguments.get(ARG_MAX_CONTEXT_CHARS));
                break;
            case CUSTOM:
                if (executorClass == null || executorClass.isEmpty()) {
                    throw new IllegalArgumentException(
                            "A CUSTOM routing strategy requires an executor class name.");
                }
                break;
            case RULE_BASED:
                // Declaration-level rule validation (shape, key/value types, regex syntax) lives
                // here so every path that validates the declaration — the fluent builder and
                // plan-time validation — fails identically. Key-vs-candidate checks happen where
                // the candidates are in hand: ModelRouter.Builder#build() for the fluent path,
                // AgentPlan#validateRuleKeys for descriptor-built plans.
                validateRules(arguments.get(ARG_RULES));
                break;
            default:
                // A new type must opt into validation explicitly (mirrors the executor
                // dispatch, which also throws on unhandled types).
                throw new IllegalStateException("Unvalidated routing strategy type: " + type);
        }
        if (type != RoutingStrategyType.CUSTOM && executorClass != null) {
            throw new IllegalArgumentException(
                    "Only CUSTOM strategies carry an executor class (got type " + type + ").");
        }
    }

    private static void validateMaxContextChars(@Nullable Object cap) {
        // Compare as long: intValue() would wrap an out-of-range Long into a tiny (or
        // negative) cap, and saturate a large Double to Integer.MAX_VALUE ("no cap").
        if (cap != null
                && (!(cap instanceof Number)
                        || ((Number) cap).longValue() <= 0
                        || ((Number) cap).longValue() > Integer.MAX_VALUE)) {
            throw new IllegalArgumentException(
                    "'"
                            + ARG_MAX_CONTEXT_CHARS
                            + "' must be a positive integer (at most "
                            + Integer.MAX_VALUE
                            + ") when provided.");
        }
    }

    private static boolean isProbability(double value) {
        return !Double.isNaN(value) && value >= 0.0 && value <= 1.0;
    }

    /**
     * Returns a copy of this {@code LLM_JUDGE} or {@code DECISION_MODEL} declaration with a cap (in
     * characters) on the conversation context included in the judge or decision-model input. Purely
     * opt-in: without it the model receives the complete message list. When set, SYSTEM messages
     * and the newest message are always kept. Remaining messages fill newest-first before the
     * anchor adds its prompt and skill-discovery messages. Truncation is flagged in the decision
     * metadata ({@code judge_context_truncated} or {@code decision_context_truncated}).
     */
    @Experimental(inProgress = true)
    public RoutingStrategy withMaxContextChars(int maxContextChars) {
        if (type != RoutingStrategyType.LLM_JUDGE && type != RoutingStrategyType.DECISION_MODEL) {
            throw new IllegalStateException(
                    "withMaxContextChars applies to Strategies.llm(...) and"
                            + " Strategies.decision(...) declarations only.");
        }
        Map<String, Object> withCap = new LinkedHashMap<>(arguments);
        withCap.put(ARG_MAX_CONTEXT_CHARS, maxContextChars);
        return new RoutingStrategy(type, withCap, null);
    }

    /**
     * Returns a copy of this {@code DECISION_MODEL} declaration with a minimum probability for the
     * chosen candidate. When the decision model's probability for its choice is below this value,
     * the strategy abstains and the router's default model answers; the choice and the full
     * probability map stay in the decision metadata. The probability is the provider's reported
     * value for the chosen candidate; the framework does not normalize the distribution.
     */
    @Experimental(inProgress = true)
    public RoutingStrategy withMinProbability(double minProbability) {
        if (type != RoutingStrategyType.DECISION_MODEL) {
            throw new IllegalStateException(
                    "withMinProbability applies to Strategies.decision(...) declarations only.");
        }
        Map<String, Object> withMin = new LinkedHashMap<>(arguments);
        withMin.put(ARG_MIN_PROBABILITY, minProbability);
        return new RoutingStrategy(type, withMin, null);
    }

    /**
     * A mis-shaped 'rules' value must fail loudly at declaration time: silently compiling zero
     * rules would disable routing (every request abstains to the default) with no diagnostic. A
     * {@code null} value is a rule-less declaration (always-abstain), which is legal.
     */
    private static void validateRules(@Nullable Object raw) {
        if (raw == null) {
            return;
        }
        if (!(raw instanceof Map)) {
            throw new IllegalArgumentException(
                    String.format(
                            "Routing rules must be a map of candidate name to regex, got %s.",
                            raw.getClass().getSimpleName()));
        }
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) raw).entrySet()) {
            Object key = entry.getKey();
            Object value = entry.getValue();
            if (!(key instanceof String) || ((String) key).isEmpty()) {
                throw new IllegalArgumentException(
                        "Routing rule has a null or empty candidate key.");
            }
            // String.valueOf(null) would silently become the literal pattern "null" (and
            // non-String values would coerce); reject both instead.
            if (!(value instanceof String)) {
                throw new IllegalArgumentException(
                        String.format(
                                "Routing rule for candidate '%s' must be a regex String, got %s.",
                                key, value == null ? "null" : value.getClass().getSimpleName()));
            }
            try {
                Pattern.compile((String) value, RULE_PATTERN_FLAGS);
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException(
                        String.format(
                                "Routing rule pattern '%s' for candidate '%s' is not a valid"
                                        + " regex.",
                                value, key),
                        e);
            }
        }
    }

    public RoutingStrategyType getType() {
        return type;
    }

    public Map<String, Object> getArguments() {
        return arguments;
    }

    @Nullable
    public String getExecutorClass() {
        return executorClass;
    }
}
