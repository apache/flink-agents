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

import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.configuration.ReadableConfiguration;

import javax.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * How the built-in chat action bounds the model input of one chat request.
 *
 * <p>A chat request and its tool-call loop send the request's whole conversation to the model on
 * every call, including every earlier tool result. A policy limits how much of one tool result is
 * sent ({@link #getToolResultMaxChars()}). Only the messages sent to the model change; the
 * conversation the framework keeps for the request stays complete.
 *
 * <p>The default policy of an agent comes from the {@code context-management.*} execution options
 * ({@link #fromConfiguration}). A {@link org.apache.flink.agents.api.event.ChatRequestEvent} can
 * carry its own policy, which replaces the default as a whole for that request; {@link #disabled()}
 * switches context management off for the request.
 */
public final class ContextManagementPolicy {

    /** Map form key of {@link #getToolResultMaxChars()}. */
    public static final String TOOL_RESULT_MAX_CHARS = "tool_result_max_chars";

    /** The smallest accepted limit. It leaves room for the marker of a cut and text around it. */
    public static final int MIN_TOOL_RESULT_MAX_CHARS = 100;

    private static final ContextManagementPolicy DISABLED =
            new ContextManagementPolicy(null, TOOL_RESULT_MAX_CHARS);

    @Nullable private final Integer toolResultMaxChars;

    /**
     * @param name what an error calls the limit: its map form key or its configuration key
     */
    private ContextManagementPolicy(@Nullable Integer toolResultMaxChars, String name) {
        if (toolResultMaxChars != null && toolResultMaxChars < MIN_TOOL_RESULT_MAX_CHARS) {
            throw new IllegalArgumentException(
                    name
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
     * The policy declared by the {@code context-management.*} execution options, disabled when none
     * of them is set.
     *
     * @throws IllegalArgumentException if a configured value is not an integer or is out of range,
     *     named by its configuration key
     */
    public static ContextManagementPolicy fromConfiguration(ReadableConfiguration config) {
        String key = AgentExecutionOptions.CONTEXT_MANAGEMENT_TOOL_RESULTS_MAX_CHARS.getKey();
        Integer maxChars;
        try {
            maxChars = config.get(AgentExecutionOptions.CONTEXT_MANAGEMENT_TOOL_RESULTS_MAX_CHARS);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    key
                            + " must be an integer between "
                            + MIN_TOOL_RESULT_MAX_CHARS
                            + " and "
                            + Integer.MAX_VALUE
                            + ", got '"
                            + config.getStr(key, null)
                            + "'",
                    e);
        }
        return new ContextManagementPolicy(maxChars, key);
    }

    /**
     * Reads the map form written by {@link #toMap()}, which is how a chat request carries its
     * policy. An entry with a null value is ignored.
     *
     * @throws IllegalArgumentException if the map has a key that is not a policy field, a value
     *     that is not an integer, or a value out of range
     */
    public static ContextManagementPolicy fromMap(Map<String, ?> map) {
        Integer maxChars = null;
        for (Map.Entry<String, ?> entry : map.entrySet()) {
            if (!TOOL_RESULT_MAX_CHARS.equals(entry.getKey())) {
                throw new IllegalArgumentException(
                        "Unknown context management policy field '"
                                + entry.getKey()
                                + "'; the only field is "
                                + TOOL_RESULT_MAX_CHARS);
            }
            if (entry.getValue() != null) {
                maxChars = integer(entry.getValue());
            }
        }
        return new ContextManagementPolicy(maxChars, TOOL_RESULT_MAX_CHARS);
    }

    private static int integer(Object value) {
        if (value instanceof Integer || value instanceof Long) {
            long number = ((Number) value).longValue();
            if (number == (int) number) {
                return (int) number;
            }
        }
        throw new IllegalArgumentException(
                TOOL_RESULT_MAX_CHARS
                        + " must be an integer between "
                        + MIN_TOOL_RESULT_MAX_CHARS
                        + " and "
                        + Integer.MAX_VALUE
                        + ", got "
                        + value
                        + " ("
                        + value.getClass().getSimpleName()
                        + ")");
    }

    /** The fields that were set, by their map form keys. Empty for {@link #disabled()}. */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        if (toolResultMaxChars != null) {
            map.put(TOOL_RESULT_MAX_CHARS, toolResultMaxChars);
        }
        return map;
    }

    /**
     * The most characters (Unicode code points) of one tool result that are sent to the model, or
     * {@code null} when tool results are sent in full. A longer result is cut in the middle.
     */
    @Nullable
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
        return "ContextManagementPolicy" + toMap();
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
            return new ContextManagementPolicy(toolResultMaxChars, TOOL_RESULT_MAX_CHARS);
        }
    }
}
