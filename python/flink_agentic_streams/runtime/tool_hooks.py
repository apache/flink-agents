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
"""Asynchronous tool hook execution."""

from typing import Any

from typing_extensions import override

from flink_agentic_streams.api.runner_context import AsyncFuture, Outcome, RunnerContext
from flink_agentic_streams.plan.tools.async_tool import AsyncTool, ToolCallContext
from flink_agentic_streams.plan.tools.hooked_tool import HookedTool
from flink_agentic_streams.runtime.async_future import SchedulableFuture, map_future


class AsyncHookedTool(HookedTool, AsyncTool):
    """Keep the delegate's scheduling and durability when applying hooks."""

    @override
    async def call_async(
        self, ctx: RunnerContext, call_context: ToolCallContext, /, **kwargs: Any
    ) -> AsyncFuture:
        context = self._before((), kwargs)
        snapshot = self._validate_and_snapshot(context.request)
        if context.result is not None:
            completed = SchedulableFuture(ctx)
            completed._complete(Outcome.success(self._after(snapshot, context.result)))
            return completed
        if context.request.args:
            msg = "Async tool calls require keyword arguments"
            raise ValueError(msg)
        future = await self.delegate.call_async(
            ctx, call_context, **context.request.kwargs
        )
        if snapshot is None:
            return future
        return map_future(future, lambda result: self._after(snapshot, result))
