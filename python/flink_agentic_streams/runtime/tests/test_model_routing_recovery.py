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
from uuid import uuid4

import pytest

from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_models.routing import Strategies
from flink_agentic_streams.plan.actions import react_loop_budget_utils as budget_utils
from flink_agentic_streams.plan.actions.chat_model_action import chat
from flink_agentic_streams.plan.tests.actions.test_model_routing import Select, setup
from flink_agentic_streams.runtime.tests.test_flink_runner_context_reconcilable import (
    _close_runner_context,
    _create_runner_context,
    _FakeJavaRunnerContext,
    _run_async,
)


@pytest.mark.parametrize("asynchronous", [False, True])
@pytest.mark.parametrize("custom", [False, True])
def test_route_and_fallback_replay_through_runtime_journal(asynchronous, custom):
    Select.calls = 0
    strategy = (
        Strategies.custom(Select, {"model": "big"})
        if custom
        else Strategies.rules({"big": "code"})
    )
    ctx, events, models, _ = setup(strategy, fallback=True, chat_async=asynchronous)
    models["big"].chat.side_effect = ValueError("selected candidate unavailable")
    journal = _FakeJavaRunnerContext()
    for _ in range(2):
        journal.current_call_index = 0
        runner = _create_runner_context(journal)
        ctx.durable_execute = runner.durable_execute
        ctx.durable_execute_async = runner.durable_execute_async
        try:
            _run_async(
                chat(uuid4(), "router", [ChatMessage.user("code")], None, None, ctx)
            )
        finally:
            _close_runner_context(runner)
    assert len(journal.call_results) == 3
    assert journal.current_call_index == 3
    assert all(record.status == "SUCCEEDED" for record in journal.call_results)
    models["big"].chat.assert_called_once()
    models["small"].chat.assert_called_once()
    assert Select.calls == (1 if custom else 0)
    assert events[-1].attributes["model_routing"]["final_model"] == "small"


@pytest.mark.parametrize("asynchronous", [False, True])
@pytest.mark.parametrize("fallback", [False, True])
@pytest.mark.parametrize("recovery_render", ["raises", "differs"])
@pytest.mark.parametrize("closing", [False, True])
def test_gated_attempt_replays_without_rendering_again(
    recovery_render, fallback, asynchronous, closing
):
    # A journaled gated attempt must replay its saved response on recovery, even if
    # the bound prompt cannot be rendered then (an MCP prompt server is down) or
    # renders differently.
    from flink_agentic_streams.api.chat_models.escalation import (
        Escalation,
        QualitySignals,
    )
    from flink_agentic_streams.api.events.chat_event import ChatResponseEvent
    from flink_agentic_streams.plan.tests.actions.test_model_routing_escalation import (
        SeesMessages,
    )
    from flink_agentic_streams.plan.tests.actions.test_model_routing_escalation import (
        setup as escalation_setup,
    )

    ctx, events, models, memory = escalation_setup(
        Escalation.tiers("small", "big").when(QualitySignals.custom(SeesMessages)),
        fallback=fallback,
        chat_async=asynchronous,
    )
    small = models["small"]
    recovering = False
    renders = []

    def render(messages: list, args: dict | None) -> list:
        renders.append(recovering)
        if recovering and recovery_render == "raises":
            msg = "prompt server unavailable"
            raise ConnectionError(msg)
        return [ChatMessage.system("B" if recovering else "A"), *messages]

    SeesMessages.seen.clear()
    small.render_prompt.side_effect = render
    journal = _FakeJavaRunnerContext()
    request_id = uuid4()
    for run in range(3):
        recovering = run > 0
        if run == 1:
            # Recover after the candidate, then replay the completed verdict too.
            verdict = journal.call_results.pop()
            assert verdict.function_id == "escalate:router:small:0"
            SeesMessages.seen.clear()
        if closing:
            budget_utils.save_budget_state(
                memory, request_id, {"turns_left": 0, "mode": "SOFT"}
            )
        journal.current_call_index = 0
        runner = _create_runner_context(journal)
        ctx.durable_execute = runner.durable_execute
        ctx.durable_execute_async = runner.durable_execute_async
        try:
            _run_async(
                chat(request_id, "router", [ChatMessage.user("q")], None, None, ctx)
            )
        finally:
            _close_runner_context(runner)
    assert renders == [False]
    assert SeesMessages.seen == [["A", "q"]]
    small.chat.assert_called_once()
    models["big"].chat.assert_not_called()
    assert events[-1].status == ChatResponseEvent.SUCCESS, events[-1]
    assert len(journal.call_results) == journal.current_call_index
