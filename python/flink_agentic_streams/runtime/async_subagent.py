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

from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.subagent import RunStatus, SubagentFuture, SubagentResult
from flink_agentic_streams.runtime.async_future import (
    SingleDurableFuture,
    WorkerCancelled,
)
from flink_agentic_streams.runtime.subagent_executor import SubagentExecutor
from flink_agentic_streams.runtime.subagent_handles import SubagentFutureImpl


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
        pool = ctx.executor
        stop = threading.Event()

        def wait_for_result() -> SubagentResult:
            with pool.interrupt_on_shutdown(stop):
                return self._await_until_terminal(
                    session_id, call_id, stop, pool.closing
                )

        delegate = ctx.durable_execute_async(
            wait_for_result, durable_id=f"{session_id}#{call_id}#await"
        )

        def cancel_remote() -> None:
            # Remote cancellation is optional and may leave the run RUNNING.
            stop.set()
            # During shutdown the remote run must survive for recovery.
            if not pool.closing.is_set():
                self.setup.call_cancel_request(session_id, call_id)

        return SubagentFutureImpl(
            session_id,
            call_id,
            delegate,
            self.pending_call_registry(),
            probe=lambda: self.setup.call_query_status(session_id, call_id).state
            in (RunStatus.State.COMPLETED, RunStatus.State.FAILED),
            remote_cancel=cancel_remote,
        )

    def _await_until_terminal(
        self,
        session_id: str,
        call_id: str,
        stop: threading.Event,
        closing: threading.Event,
    ) -> SubagentResult:
        while not stop.is_set():
            probe = self.setup.call_query_status(session_id, call_id)
            if stop.is_set():
                break
            if probe.state == RunStatus.State.COMPLETED:
                return self.setup.call_fetch_result(session_id, call_id)
            if probe.state == RunStatus.State.FAILED:
                return SubagentResult.error(probe.error or "run failed")
            stop.wait(self.setup.status_poll_interval.total_seconds())

        # An interrupt leaves the durable await pending for recovery.
        msg = f"Stopped waiting for sub-agent run {session_id}#{call_id}."
        if closing.is_set():
            raise InterruptedError(msg)
        raise WorkerCancelled(msg)
