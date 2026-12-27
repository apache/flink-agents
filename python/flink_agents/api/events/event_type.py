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
"""Built-in event-type constants shared by event classes and YAML aliases.

Usage: ``@action(EventType.InputEvent)``, or in a trigger condition:
``type == EventType.InputEvent``.
"""

from __future__ import annotations

from typing import Annotated

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.stability import Experimental, stable


@stable(since=V1_0_0)
class EventType:
    """Namespace of built-in event-type constants.

    Usage: ``@action(EventType.InputEvent)``.
    """

    InputEvent: str = "_input_event"
    OutputEvent: str = "_output_event"
    ChatRequestEvent: str = "_chat_request_event"
    ChatResponseEvent: str = "_chat_response_event"
    ModelRoutingEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_model_routing_event"
    )
    DecisionRequestEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_decision_request_event"
    )
    DecisionResponseEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_decision_response_event"
    )
    ToolRequestEvent: str = "_tool_request_event"
    ToolResponseEvent: str = "_tool_response_event"
    ContextRetrievalRequestEvent: str = "_context_retrieval_request_event"
    ContextRetrievalResponseEvent: str = "_context_retrieval_response_event"
    ShortTermWriteEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_short_term_write_event"
    )
    ShortTermReadEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_short_term_read_event"
    )
    SensoryWriteEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_sensory_write_event"
    )
    SensoryReadEvent: Annotated[str, Experimental(since=V1_0_0)] = "_sensory_read_event"
    LongTermUpdateEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_long_term_update_event"
    )
    LongTermGetEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_long_term_get_event"
    )
    LongTermSearchEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_long_term_search_event"
    )
    AgentRunBeginEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        "_agent_run_begin_event"
    )
