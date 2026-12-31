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
"""Built-in invocation, retry and reporting for decision model requests."""

import time
from concurrent.futures import CancelledError
from dataclasses import dataclass
from datetime import timedelta
from functools import wraps
from typing import TYPE_CHECKING, Any, Mapping, cast
from uuid import UUID

from flink_agentic_streams.api.core_options import AgentExecutionOptions
from flink_agentic_streams.api.decision_models import DecisionRequest, DecisionResult
from flink_agentic_streams.api.events.decision_event import (
    DecisionRequestEvent,
    DecisionResponseEvent,
)
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.trace import (
    ExecutionEntityTypes,
    ExecutionProblemCategories,
    ExecutionReporters,
)
from flink_agentic_streams.plan.actions import react_loop_budget_utils as budget_utils
from flink_agentic_streams.plan.actions.action import Action
from flink_agentic_streams.plan.function import PythonFunction

if TYPE_CHECKING:
    from flink_agentic_streams.api.decision_models import BaseDecisionModelSetup
    from flink_agentic_streams.api.metric_group import MetricGroup


def _record_retry_metrics(
    metric_group: "MetricGroup | None",
    model_resource: str,
    retry_count: int,
    total_retry_wait_ms: int,
) -> None:
    if metric_group is None or retry_count == 0:
        return
    resource_group = metric_group.get_sub_group("model_resource", model_resource)
    resource_group.get_counter("retryCount").inc(retry_count)
    resource_group.get_counter("retryWaitMs").inc(total_retry_wait_ms)


def _record_token_metrics(
    metric_group: "MetricGroup | None",
    model_resource: str,
    response: DecisionResult,
) -> None:
    if metric_group is None or response.usage is None:
        return
    resource_group = metric_group.get_sub_group("model_resource", model_resource)
    usage_group = (
        resource_group.get_sub_group("model", response.model)
        if response.model
        else resource_group
    )
    for count, name in (
        (response.usage.input_tokens, "promptTokens"),
        (response.usage.output_tokens, "completionTokens"),
        (response.usage.total_tokens, "totalTokens"),
    ):
        if count is not None:
            usage_group.get_counter(name).inc(count)


@dataclass
class DecisionAttemptResult:
    """One decision with its retries: the result, or the last error's text."""

    response: DecisionResult | None
    error: str | None
    retry_count: int
    total_wait_ms: int


async def decide_with_retries(
    ctx: RunnerContext,
    model: str,
    decision_model: "BaseDecisionModelSetup",
    request: DecisionRequest,
    *,
    durable_id: str,
    request_params: Mapping[str, Any] | None = None,
    record_retry_metrics: bool = True,
    request_id: UUID | None = None,
) -> DecisionAttemptResult:
    """Run ``decision_model.decide`` under ``durable_id`` with the retry budget.

    Only the provider callback converts failures into a retryable outcome;
    persistence and recovery errors escape, and cancellation propagates. Token
    metrics land on ``model_resource/<model>``; the retry counters too when
    ``record_retry_metrics`` is set. With ``request_id``, the reported tokens
    count against that chat request's loop budget.
    """

    @wraps(decision_model.decide)
    def invoke(request: DecisionRequest) -> tuple[DecisionResult | None, str | None]:
        try:
            response = decision_model.decide(request, request_params=request_params)
        except (CancelledError, InterruptedError):
            raise
        except Exception as error:
            return None, f"{type(error).__name__}: {error}"
        if not isinstance(response, DecisionResult):
            return None, "TypeError: DecisionModel must return a DecisionResult."
        return response, None

    decision_async = ctx.config.get(AgentExecutionOptions.DECISION_ASYNC)
    max_retries = max(0, ctx.config.get(AgentExecutionOptions.MODEL_MAX_RETRIES))
    interval = ctx.config.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL)
    retry_wait_millis = max(0, interval // timedelta(milliseconds=1))
    retry_count = 0
    total_retry_wait_ms = 0
    response = None
    failure = None

    try:
        for attempt in range(max_retries + 1):
            execution_id = ExecutionReporters.started(
                ctx, ExecutionEntityTypes.LLM, model, {}
            )
            # Durable-state failures propagate without being attributed to the model.
            if decision_async:
                response, failure = await ctx.durable_execute_async(
                    invoke, request, durable_id=durable_id
                )
            else:
                response, failure = ctx.durable_execute(
                    invoke, request, durable_id=durable_id
                )
            if request_id is not None and response is not None:
                budget_utils.update_decision_token_budget_state(
                    ctx.sensory_memory, request_id, response.usage
                )
            if failure is None:
                ExecutionReporters.succeeded(
                    ctx, execution_id, ExecutionEntityTypes.LLM, model, {}
                )
                _record_token_metrics(ctx.action_metric_group, model, response)
                break
            ExecutionReporters.failed(
                ctx,
                execution_id,
                ExecutionEntityTypes.LLM,
                model,
                {},
                RuntimeError(failure),
                ExecutionProblemCategories.MODEL_CALL_FAILED,
            )
            if attempt < max_retries:
                retry_count += 1
                wait_millis = retry_wait_millis * (1 << attempt)
                if wait_millis > 0:
                    time.sleep(wait_millis / 1000)
                    total_retry_wait_ms += wait_millis
    finally:
        if record_retry_metrics:
            _record_retry_metrics(
                ctx.action_metric_group,
                model,
                retry_count,
                total_retry_wait_ms,
            )
    return DecisionAttemptResult(
        None if failure is not None else response,
        failure,
        retry_count,
        total_retry_wait_ms,
    )


async def process_decision_request(
    event: DecisionRequestEvent, ctx: RunnerContext
) -> None:
    """Return one correlated result after retrying ordinary provider failures.

    Refusals are successful results. Resource lookup failures, cancellation, durable
    execution failures and response-delivery failures propagate to the Action runtime.
    """
    decision_model = cast(
        "BaseDecisionModelSetup",
        ctx.get_resource(event.model, ResourceType.DECISION_MODEL),
    )
    result = await decide_with_retries(
        ctx,
        event.model,
        decision_model,
        event.request,
        durable_id="decide",
        request_params=event.request_params,
    )
    if result.error is not None:
        ctx.send_event(
            DecisionResponseEvent.failed(
                event.id,
                result.error,
                result.retry_count,
                result.total_wait_ms,
                user_context=event.user_context,
            )
        )
    else:
        ctx.send_event(
            DecisionResponseEvent.success(
                event.id,
                result.response,
                result.retry_count,
                result.total_wait_ms,
                user_context=event.user_context,
            )
        )


DECISION_MODEL_ACTION = Action(
    name="decision_model_action",
    exec=PythonFunction.from_callable(process_decision_request),
    trigger_conditions=[DecisionRequestEvent.EVENT_TYPE],
)
