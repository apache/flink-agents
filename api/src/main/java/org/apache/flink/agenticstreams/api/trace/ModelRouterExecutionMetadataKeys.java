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
package org.apache.flink.agenticstreams.api.trace;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;

/** Shared field names and decision-source values for metadata reported with a ModelRouter call. */
@Experimental(since = ApiVersions.V1_0_0)
public final class ModelRouterExecutionMetadataKeys {

    public static final String REQUEST_ID = "requestId";
    public static final String SELECTED_MODEL = "selectedModel";
    public static final String DECISION_SOURCE = "decisionSource";
    public static final String CANDIDATES = "candidates";
    public static final String FALLBACK_ENABLED = "fallbackEnabled";
    public static final String FALLBACK_FROM = "fallbackFrom";
    public static final String ESCALATED_FROM = "escalatedFrom";
    public static final String SIGNAL = "signal";
    public static final String REASON = "reason";
    public static final String SCORE = "score";
    public static final String DISCARDED_TOKENS = "discardedTokens";
    public static final String METADATA = "metadata";

    /** The decision came from a rule or custom routing strategy. */
    public static final String SOURCE_STRATEGY = "strategy";

    /** The decision came from a framework-managed LLM judge verdict. */
    public static final String SOURCE_LLM_JUDGE = "llm_judge";

    /** The decision came from a framework-managed decision model choice. */
    public static final String SOURCE_DECISION_MODEL = "decision_model";

    /** The strategy abstained or selected a non-candidate, deferring to the default model. */
    public static final String SOURCE_DEFAULT = "default";

    /** A candidate failed and the router selected the next fallback candidate. */
    public static final String SOURCE_FALLBACK = "fallback";

    /** A quality signal rejected a tier's answer and escalated to a higher tier. */
    public static final String SOURCE_ESCALATION = "escalation";

    private ModelRouterExecutionMetadataKeys() {}
}
