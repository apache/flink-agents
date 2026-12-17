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
"""Built-in event-type constants, sourced from each ``XxxEvent.EVENT_TYPE``.

Usage: ``@action(EventType.InputEvent)``, or in a trigger condition:
``type == EventType.InputEvent``.
"""

from __future__ import annotations

from typing import Annotated

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.events.chat_event import (
    ChatRequestEvent as _ChatRequestEvent,
)
from flink_agents.api.events.chat_event import (
    ChatResponseEvent as _ChatResponseEvent,
)
from flink_agents.api.events.context_retrieval_event import (
    ContextRetrievalRequestEvent as _ContextRetrievalRequestEvent,
)
from flink_agents.api.events.context_retrieval_event import (
    ContextRetrievalResponseEvent as _ContextRetrievalResponseEvent,
)
from flink_agents.api.events.decision_event import (
    DecisionRequestEvent as _DecisionRequestEvent,
)
from flink_agents.api.events.decision_event import (
    DecisionResponseEvent as _DecisionResponseEvent,
)
from flink_agents.api.events.event import (
    InputEvent as _InputEvent,
)
from flink_agents.api.events.event import (
    OutputEvent as _OutputEvent,
)
from flink_agents.api.events.memory_event import (
    LongTermGetEvent as _LongTermGetEvent,
)
from flink_agents.api.events.memory_event import (
    LongTermSearchEvent as _LongTermSearchEvent,
)
from flink_agents.api.events.memory_event import (
    LongTermUpdateEvent as _LongTermUpdateEvent,
)
from flink_agents.api.events.memory_event import (
    SensoryReadEvent as _SensoryReadEvent,
)
from flink_agents.api.events.memory_event import (
    SensoryWriteEvent as _SensoryWriteEvent,
)
from flink_agents.api.events.memory_event import (
    ShortTermReadEvent as _ShortTermReadEvent,
)
from flink_agents.api.events.memory_event import (
    ShortTermWriteEvent as _ShortTermWriteEvent,
)
from flink_agents.api.events.model_routing_event import (
    ModelRoutingEvent as _ModelRoutingEvent,
)
from flink_agents.api.events.run_event import (
    AgentRunBeginEvent as _AgentRunBeginEvent,
)
from flink_agents.api.events.tool_event import (
    ToolRequestEvent as _ToolRequestEvent,
)
from flink_agents.api.events.tool_event import (
    ToolResponseEvent as _ToolResponseEvent,
)
from flink_agents.api.stability import Experimental, stable


@stable(since=V1_0_0)
class EventType:
    """Namespace of built-in event-type constants.

    Usage: ``@action(EventType.InputEvent)``.
    """

    InputEvent: str = _InputEvent.EVENT_TYPE
    OutputEvent: str = _OutputEvent.EVENT_TYPE
    ChatRequestEvent: str = _ChatRequestEvent.EVENT_TYPE
    ChatResponseEvent: str = _ChatResponseEvent.EVENT_TYPE
    ModelRoutingEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _ModelRoutingEvent.EVENT_TYPE
    )
    DecisionRequestEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _DecisionRequestEvent.EVENT_TYPE
    )
    DecisionResponseEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _DecisionResponseEvent.EVENT_TYPE
    )
    ToolRequestEvent: str = _ToolRequestEvent.EVENT_TYPE
    ToolResponseEvent: str = _ToolResponseEvent.EVENT_TYPE
    ContextRetrievalRequestEvent: str = _ContextRetrievalRequestEvent.EVENT_TYPE
    ContextRetrievalResponseEvent: str = _ContextRetrievalResponseEvent.EVENT_TYPE
    ShortTermWriteEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _ShortTermWriteEvent.EVENT_TYPE
    )
    ShortTermReadEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _ShortTermReadEvent.EVENT_TYPE
    )
    SensoryWriteEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _SensoryWriteEvent.EVENT_TYPE
    )
    SensoryReadEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _SensoryReadEvent.EVENT_TYPE
    )
    LongTermUpdateEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _LongTermUpdateEvent.EVENT_TYPE
    )
    LongTermGetEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _LongTermGetEvent.EVENT_TYPE
    )
    LongTermSearchEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _LongTermSearchEvent.EVENT_TYPE
    )
    AgentRunBeginEvent: Annotated[str, Experimental(since=V1_0_0)] = (
        _AgentRunBeginEvent.EVENT_TYPE
    )
