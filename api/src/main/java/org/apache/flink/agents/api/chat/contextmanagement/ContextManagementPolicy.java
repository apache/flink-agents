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

package org.apache.flink.agents.api.chat.contextmanagement;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agents.api.annotation.Experimental;

import javax.annotation.Nullable;

import java.util.Objects;

/**
 * How the built-in chat action bounds the model input of one chat request.
 *
 * <p>A chat request and its tool-call loop send the request's whole conversation to the model on
 * every call, including every earlier tool result. A policy limits how much of one tool result is
 * sent ({@link #getToolResultMaxChars()}), and which tool-call rounds are sent their results at all
 * ({@link #getToolResultKeepLastRounds()}). Only the messages sent to the model change; the
 * conversation the framework keeps for the request stays complete.
 *
 * <p>The default policy of an agent comes from the {@link ContextManagementOptions}. A {@link
 * org.apache.flink.agents.api.event.ChatRequestEvent} can carry its own policy, which replaces the
 * default as a whole for that request; {@link #disabled()} switches context management off for the
 * request.
 *
 * <p>As JSON a policy is an object of the fields that were set: {@code {"tool_result_max_chars":
 * 8000}}, and {@code {}} for {@link #disabled()}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Experimental(inProgress = true)
public final class ContextManagementPolicy {

    /** The smallest accepted limit. It leaves room for the marker of a cut and text around it. */
    public static final int MIN_TOOL_RESULT_MAX_CHARS = 100;

    private static final String TOOL_RESULT_MAX_CHARS = "tool_result_max_chars";
    private static final String TOOL_RESULT_KEEP_LAST_ROUNDS = "tool_result_keep_last_rounds";
    private static final String TOOL_RESULT_MASK_STEP_ROUNDS = "tool_result_mask_step_rounds";

    private static final ContextManagementPolicy DISABLED =
            new ContextManagementPolicy(null, null, null);

    @Nullable private final Integer toolResultMaxChars;
    @Nullable private final Integer toolResultKeepLastRounds;
    @Nullable private final Integer toolResultMaskStepRounds;

    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    private ContextManagementPolicy(
            @JsonProperty(TOOL_RESULT_MAX_CHARS) @Nullable Integer toolResultMaxChars,
            @JsonProperty(TOOL_RESULT_KEEP_LAST_ROUNDS) @Nullable Integer toolResultKeepLastRounds,
            @JsonProperty(TOOL_RESULT_MASK_STEP_ROUNDS) @Nullable
                    Integer toolResultMaskStepRounds) {
        checkAtLeast(TOOL_RESULT_MAX_CHARS, toolResultMaxChars, MIN_TOOL_RESULT_MAX_CHARS);
        checkAtLeast(TOOL_RESULT_KEEP_LAST_ROUNDS, toolResultKeepLastRounds, 1);
        checkAtLeast(TOOL_RESULT_MASK_STEP_ROUNDS, toolResultMaskStepRounds, 1);
        if (toolResultMaskStepRounds != null && toolResultKeepLastRounds == null) {
            throw new IllegalArgumentException(
                    TOOL_RESULT_MASK_STEP_ROUNDS
                            + " is set without "
                            + TOOL_RESULT_KEEP_LAST_ROUNDS
                            + ", which switches masking on");
        }
        this.toolResultMaxChars = toolResultMaxChars;
        this.toolResultKeepLastRounds = toolResultKeepLastRounds;
        this.toolResultMaskStepRounds = toolResultMaskStepRounds;
    }

    private static void checkAtLeast(String field, @Nullable Integer value, int min) {
        if (value != null && value < min) {
            throw new IllegalArgumentException(
                    field + " must be at least " + min + ", got " + value);
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /** A policy with nothing set. On a chat request it switches context management off. */
    public static ContextManagementPolicy disabled() {
        return DISABLED;
    }

    /**
     * The most characters (Unicode code points) of one tool result that are sent to the model, or
     * {@code null} when tool results are sent in full. A longer result is cut in the middle.
     */
    @Nullable
    @JsonProperty(TOOL_RESULT_MAX_CHARS)
    public Integer getToolResultMaxChars() {
        return toolResultMaxChars;
    }

    /**
     * How many of the last tool-call rounds are sent their tool results, or {@code null} when every
     * round is. A round is one message that calls tools, with the results of those calls. A result
     * of an older round is sent as a one line placeholder.
     */
    @Nullable
    @JsonProperty(TOOL_RESULT_KEEP_LAST_ROUNDS)
    public Integer getToolResultKeepLastRounds() {
        return toolResultKeepLastRounds;
    }

    /**
     * How many rounds are masked at a time, or {@code null} for one round at a time. With a larger
     * step a model call starts with the messages of the call before it, unchanged, until that many
     * more rounds are masked.
     */
    @Nullable
    @JsonProperty(TOOL_RESULT_MASK_STEP_ROUNDS)
    public Integer getToolResultMaskStepRounds() {
        return toolResultMaskStepRounds;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof ContextManagementPolicy)) {
            return false;
        }
        ContextManagementPolicy other = (ContextManagementPolicy) o;
        return Objects.equals(toolResultMaxChars, other.toolResultMaxChars)
                && Objects.equals(toolResultKeepLastRounds, other.toolResultKeepLastRounds)
                && Objects.equals(toolResultMaskStepRounds, other.toolResultMaskStepRounds);
    }

    @Override
    public int hashCode() {
        return Objects.hash(toolResultMaxChars, toolResultKeepLastRounds, toolResultMaskStepRounds);
    }

    @Override
    public String toString() {
        return "ContextManagementPolicy{toolResultMaxChars="
                + toolResultMaxChars
                + ", toolResultKeepLastRounds="
                + toolResultKeepLastRounds
                + ", toolResultMaskStepRounds="
                + toolResultMaskStepRounds
                + "}";
    }

    /** Builder for {@link ContextManagementPolicy}. Every setting is off unless it is set. */
    public static final class Builder {
        @Nullable private Integer toolResultMaxChars;
        @Nullable private Integer toolResultKeepLastRounds;
        @Nullable private Integer toolResultMaskStepRounds;

        private Builder() {}

        /**
         * Limits how many characters of one tool result are sent to the model. At least {@link
         * #MIN_TOOL_RESULT_MAX_CHARS}.
         */
        public Builder toolResultMaxChars(int maxChars) {
            this.toolResultMaxChars = maxChars;
            return this;
        }

        /**
         * Sends the tool results of that many last tool-call rounds, and a placeholder for each
         * result of an older round. At least 1.
         */
        public Builder toolResultKeepLastRounds(int rounds) {
            this.toolResultKeepLastRounds = rounds;
            return this;
        }

        /**
         * Masks that many rounds at a time. At least 1, and only with {@link
         * #toolResultKeepLastRounds(int)}.
         */
        public Builder toolResultMaskStepRounds(int rounds) {
            this.toolResultMaskStepRounds = rounds;
            return this;
        }

        /**
         * @throws IllegalArgumentException if a value is out of range, or the step of masking is
         *     set without masking
         */
        public ContextManagementPolicy build() {
            return new ContextManagementPolicy(
                    toolResultMaxChars, toolResultKeepLastRounds, toolResultMaskStepRounds);
        }
    }
}
