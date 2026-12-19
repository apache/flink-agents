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

import org.apache.flink.agents.api.annotation.Experimental;
import org.apache.flink.agents.api.configuration.ConfigOption;

/** Options that declare the default {@link ContextManagementPolicy} of an agent. */
@Experimental(inProgress = true)
public final class ContextManagementOptions {
    private ContextManagementOptions() {}

    /**
     * The most characters of one tool result that the built-in chat action sends to the model; a
     * longer result is cut in the middle. At least 100. Unset by default: results are sent in full.
     */
    public static final ConfigOption<Integer> TOOL_RESULTS_MAX_CHARS =
            new ConfigOption<>("context-management.tool-results.max-chars", Integer.class, null);

    /**
     * How many of the last tool-call rounds of a chat request keep their tool results in what the
     * built-in chat action sends to the model; a result of an older round is sent as a one line
     * placeholder. At least 1. Unset by default: no result is masked.
     */
    public static final ConfigOption<Integer> TOOL_RESULTS_KEEP_LAST_ROUNDS =
            new ConfigOption<>(
                    "context-management.tool-results.keep-last-rounds", Integer.class, null);

    /**
     * How many rounds are masked at a time. Until that many more rounds are older than the kept
     * ones, a model call starts with the messages of the call before it, unchanged. At least 1; one
     * round at a time when unset. Only with {@link #TOOL_RESULTS_KEEP_LAST_ROUNDS}.
     */
    public static final ConfigOption<Integer> TOOL_RESULTS_MASK_STEP_ROUNDS =
            new ConfigOption<>(
                    "context-management.tool-results.mask-step-rounds", Integer.class, null);
}
