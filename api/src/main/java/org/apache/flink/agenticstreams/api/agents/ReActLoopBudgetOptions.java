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

package org.apache.flink.agenticstreams.api.agents;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.ConfigOption;

import java.time.Duration;

/** Job-level defaults for per-chat loop budgets. */
@Experimental(since = ApiVersions.V1_0_0)
public final class ReActLoopBudgetOptions {
    private ReActLoopBudgetOptions() {}

    public static final ConfigOption<Integer> LOOP_MAX_TURNS =
            ConfigOption.builder("react-loop.budget.max-turns", Integer.class)
                    .description(
                            "Maximum turns per chat request. Must be positive. Unlimited if unset.")
                    .build();
    public static final ConfigOption<Long> LOOP_MAX_TOKENS =
            ConfigOption.builder("react-loop.budget.max-tokens", Long.class)
                    .description(
                            "Cumulative reported input and output tokens of the loop. "
                                    + "Must be positive. Unlimited if unset.")
                    .build();
    public static final ConfigOption<Duration> LOOP_MAX_TIME =
            ConfigOption.builder("react-loop.budget.max-time", Duration.class)
                    .description(
                            "Elapsed time since loop start, including recovery downtime (e.g. 60 "
                                    + "s). Must be a positive whole number of milliseconds. Unlimited if "
                                    + "unset.")
                    .build();
    public static final ConfigOption<ReActLoopBudget.BudgetMode> LOOP_BUDGET_MODE =
            ConfigOption.builder("react-loop.budget.mode", ReActLoopBudget.BudgetMode.class)
                    .defaultValue(ReActLoopBudget.BudgetMode.SOFT)
                    .description(
                            "The soft mode allows one extra turn with tools disabled. The hard mode "
                                    + "returns a failed chat response.")
                    .build();
}
