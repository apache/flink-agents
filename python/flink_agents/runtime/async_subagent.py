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
"""Runtime scheduling and durable recovery for remote asynchronous runs."""

import threading
from typing import Any

from flink_agents.api.runner_context import RunnerContext
from flink_agents.api.subagent import RunStatus, SubagentFuture, SubagentResult
from flink_agents.runtime.async_future import SingleDurableFuture
from flink_agents.runtime.subagent_executor import SubagentExecutor
from flink_agents.runtime.subagent_handles import SubagentFutureImpl


class AsyncSubagentExecutor(SubagentExecutor):
    """Compose the setup's service operations into durable invocations."""

    async def execute(
        self, ctx: RunnerContext, prompt: Any, session_id: str, call_id: str
    ) -> SubagentFuture:
        """Persist submission before returning the handle that waits for the result."""
        await SingleDurableFuture(
            ctx,
            f"{session_id}#{call_id}",
            lambda: (
                lambda: self.setup.call_submit_request(session_id, call_id, prompt),
                lambda: self.setup.reconcile_submit_request(
                    session_id, call_id, prompt
                ),
            ),
        )
        delegate = ctx.durable_execute_async(
            self._await_until_terminal,
            session_id,
            call_id,
            ctx.executor.closing,
            durable_id=f"{session_id}#{call_id}#await",
        )
        return SubagentFutureImpl(
            session_id,
            call_id,
            delegate,
            self.pending_call_registry(),
            probe=lambda: self.setup.call_query_status(session_id, call_id).state
            in (RunStatus.State.COMPLETED, RunStatus.State.FAILED),
            remote_cancel=lambda: self.setup.call_cancel_request(session_id, call_id),
        )

    def _await_until_terminal(
        self, session_id: str, call_id: str, closing: threading.Event
    ) -> SubagentResult:
        while True:
            probe = self.setup.call_query_status(session_id, call_id)
            if probe.state == RunStatus.State.COMPLETED:
                return self.setup.call_fetch_result(session_id, call_id)
            if probe.state == RunStatus.State.FAILED:
                return SubagentResult.error(probe.error or "run failed")
            # The run may outlive the job. Closing interrupts the wait, like the
            # Java worker interrupt, so the attempt records no outcome and recovery
            # resumes waiting for the same remote run.
            if closing.wait(self.setup.status_poll_interval.total_seconds()):
                msg = f"Stopped waiting for sub-agent run {session_id}#{call_id}."
                raise InterruptedError(msg)
