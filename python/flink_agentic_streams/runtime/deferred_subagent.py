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
################################################################################
"""Deferred subagents share the ordinary durable-future execution path."""

from typing import Any

from typing_extensions import override

from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.subagent import SubagentFuture
from flink_agentic_streams.runtime.async_future import SingleDurableFuture
from flink_agentic_streams.runtime.subagent_executor import SubagentExecutor
from flink_agentic_streams.runtime.subagent_handles import SubagentFutureImpl


class DeferredSubagentExecutor(SubagentExecutor):
    """Prepare on the mailbox, then execute or reconcile on the async pool."""

    @override
    async def execute(
        self, ctx: RunnerContext, prompt: Any, session_id: str, call_id: str
    ) -> SubagentFuture:
        def preparation() -> tuple:
            prepared = self.setup.prepare(ctx, prompt, session_id, call_id)
            return prepared.call, prepared.reconciler

        delegate = SingleDurableFuture(ctx, f"{session_id}#{call_id}", preparation)
        return SubagentFutureImpl(
            session_id, call_id, delegate, self.pending_call_registry()
        )
