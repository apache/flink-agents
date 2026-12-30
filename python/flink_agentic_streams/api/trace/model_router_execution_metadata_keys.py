################################################################################
#  Licensed to the Apache Software Foundation (ASF) under one
#  or more contributor license agreements.  See the NOTICE file
#  distributed with this work for additional information
#  regarding copyright ownership.  The ASF licenses this file
#  to you under the Apache License, Version 2.0 (the
#  "License"); you may not use this file except in compliance
#  with the License.  You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
#  Unless required by applicable law or agreed to in writing, software
#  distributed under the License is distributed on an "AS IS" BASIS,
#  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#  See the License for the specific language governing permissions and
# limitations under the License.
#################################################################################

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.stability import experimental


@experimental(since=V1_0_0)
class ModelRouterExecutionMetadataKeys:
    """Shared field names and decision sources for ModelRouter execution metadata."""

    REQUEST_ID = "requestId"
    SELECTED_MODEL = "selectedModel"
    DECISION_SOURCE = "decisionSource"
    CANDIDATES = "candidates"
    FALLBACK_ENABLED = "fallbackEnabled"
    FALLBACK_FROM = "fallbackFrom"
    ESCALATED_FROM = "escalatedFrom"
    SIGNAL = "signal"
    REASON = "reason"
    SCORE = "score"
    DISCARDED_TOKENS = "discardedTokens"
    METADATA = "metadata"

    SOURCE_STRATEGY = "strategy"
    SOURCE_LLM_JUDGE = "llm_judge"
    SOURCE_DECISION_MODEL = "decision_model"
    SOURCE_DEFAULT = "default"
    SOURCE_FALLBACK = "fallback"
    SOURCE_ESCALATION = "escalation"
