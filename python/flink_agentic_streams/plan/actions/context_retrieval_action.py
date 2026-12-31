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
import logging
from typing import cast

from flink_agentic_streams.api.core_options import AgentExecutionOptions
from flink_agentic_streams.api.events.context_retrieval_event import (
    ContextRetrievalRequestEvent,
    ContextRetrievalResponseEvent,
)
from flink_agentic_streams.api.events.event import Event
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.vector_stores.vector_store import VectorStoreQuery
from flink_agentic_streams.plan.actions.action import Action
from flink_agentic_streams.plan.actions.utils import support_async
from flink_agentic_streams.plan.function import PythonFunction
from flink_agentic_streams.plan.resource.java.java_vector_store import JavaVectorStore

_logger = logging.getLogger(__name__)

# Java and Python use this ID for both synchronous and asynchronous queries.
# Each retrieval Action issues one query for its request.
_RAG_DURABLE_ID = "rag-async"


async def process_context_retrieval_request(event: Event, ctx: RunnerContext) -> None:
    """Built-in action for processing context retrieval requests."""
    # Built-in events reach an action as their concrete subclass (restored at the
    # JSON boundary), so the dispatched ContextRetrievalRequestEvent is used directly.
    event = cast("ContextRetrievalRequestEvent", event)
    vector_store = ctx.get_resource(event.vector_store, ResourceType.VECTOR_STORE)

    query = VectorStoreQuery(query_text=event.query, limit=event.max_results)

    rag_async = ctx.config.get(AgentExecutionOptions.RAG_ASYNC)

    if isinstance(vector_store, JavaVectorStore) and not support_async():
        rag_async = False

    if rag_async:
        # To avoid https://github.com/alibaba/pemja/issues/88,
        # we log a message here.
        _logger.debug("Processing context retrieval asynchronously.")
        result = await ctx.durable_execute_async(
            vector_store.query, query, durable_id=_RAG_DURABLE_ID
        )
    else:
        result = ctx.durable_execute(
            vector_store.query, query, durable_id=_RAG_DURABLE_ID
        )

    ctx.send_event(
        ContextRetrievalResponseEvent(
            request_id=event.id,
            query=event.query,
            documents=result.documents,
            user_context=event.user_context,
        )
    )


CONTEXT_RETRIEVAL_ACTION = Action(
    name="context_retrieval_action",
    exec=PythonFunction.from_callable(process_context_retrieval_request),
    trigger_conditions=[ContextRetrievalRequestEvent.EVENT_TYPE],
)
