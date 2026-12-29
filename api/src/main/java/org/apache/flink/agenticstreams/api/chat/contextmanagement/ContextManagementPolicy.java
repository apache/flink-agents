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

package org.apache.flink.agenticstreams.api.chat.contextmanagement;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.flink.agenticstreams.api.annotation.Experimental;

import javax.annotation.Nullable;

import java.util.Objects;

/**
 * How the built-in chat action bounds the model input of one chat request.
 *
 * <p>A chat request and its tool-call loop send the request's whole conversation to the model on
 * every call, including every earlier tool result. A policy limits how much of one tool result is
 * sent ({@link #getToolResultMaxChars()}). Only the messages sent to the model change; the
 * conversation the framework keeps for the request stays complete.
 *
 * <p>The default policy of an agent comes from the {@link ContextManagementOptions}. A {@link
 * org.apache.flink.agenticstreams.api.event.ChatRequestEvent} can carry its own policy, which
 * replaces the default as a whole for that request; {@link #disabled()} switches context management
 * off for the request.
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

    private static final ContextManagementPolicy DISABLED = new ContextManagementPolicy(null);

    @Nullable private final Integer toolResultMaxChars;

    @JsonCreator(mode = JsonCreator.Mode.PROPERTIES)
    private ContextManagementPolicy(
            @JsonProperty(TOOL_RESULT_MAX_CHARS) @Nullable Integer toolResultMaxChars) {
        if (toolResultMaxChars != null && toolResultMaxChars < MIN_TOOL_RESULT_MAX_CHARS) {
            throw new IllegalArgumentException(
                    TOOL_RESULT_MAX_CHARS
                            + " must be at least "
                            + MIN_TOOL_RESULT_MAX_CHARS
                            + ", got "
                            + toolResultMaxChars);
        }
        this.toolResultMaxChars = toolResultMaxChars;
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

    @Override
    public boolean equals(Object o) {
        return o instanceof ContextManagementPolicy
                && Objects.equals(
                        toolResultMaxChars, ((ContextManagementPolicy) o).toolResultMaxChars);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(toolResultMaxChars);
    }

    @Override
    public String toString() {
        return "ContextManagementPolicy{toolResultMaxChars=" + toolResultMaxChars + "}";
    }

    /** Builder for {@link ContextManagementPolicy}. Every setting is off unless it is set. */
    public static final class Builder {
        @Nullable private Integer toolResultMaxChars;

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
         * @throws IllegalArgumentException if a value is out of range
         */
        public ContextManagementPolicy build() {
            return new ContextManagementPolicy(toolResultMaxChars);
        }
    }
}
