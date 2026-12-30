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
"""Run a resolved route's candidates and hand back the round's routing metadata."""

import logging
from collections import deque
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import TYPE_CHECKING, Any, Awaitable, Callable, Generic, TypeVar
from uuid import UUID

from flink_agentic_streams.api.memory_object import MemoryObject
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.trace import (
    ExecutionEntityTypes,
    ExecutionProblemCategories,
    ExecutionReporters,
    ModelRouterExecutionMetadataKeys,
)
from flink_agentic_streams.plan.routing import escalation_evaluator
from flink_agentic_streams.plan.routing import metadata as routing_metadata
from flink_agentic_streams.plan.routing.resolved_route import ResolvedModelRoute

if TYPE_CHECKING:
    from flink_agentic_streams.plan.routing.escalation_evaluator import (
        EscalationDecision,
    )

_logger = logging.getLogger(__name__)

T = TypeVar("T")


class CandidateAttemptFailed(Exception):
    """A candidate exhausted its retry budget or could not be prepared."""

    def __init__(self, error: Exception) -> None:
        """Wrap the candidate's final error."""
        super().__init__(str(error))
        self.error = error


class ModelRoutingExecutionException(Exception):
    """Every candidate in the attempt order failed."""

    def __init__(self, tried: list[str], errors: list[Exception]) -> None:
        """Keep each candidate's cause, in attempt order."""
        super().__init__(f"all {len(tried)} candidates failed")
        self.tried = tried
        self.errors = errors


@dataclass
class ExecutionResult(Generic[T]):
    """What a round produced: the accepted candidate's answer and its routing block.

    ``routing_metadata`` is None when the round has no block of its own: a request
    that never went through a router, or a tool round of a request whose router
    declares no tiers, for which the block saved by the initial round stands.
    """

    request_id: UUID
    model: str
    attempt: T
    routing_metadata: dict[str, Any] | None


# judge(candidate, attempt, next_tier) -> (decision or None, attempt,
# tokens of a discarded finalizing call). Raises SignalFailure when a signal cannot
# judge the round.
Judge = Callable[[str, T, str], Awaitable[tuple["EscalationDecision | None", T, int]]]


async def execute(
    initial_request_id: UUID,
    selection: ResolvedModelRoute,
    attempt: Callable[..., Awaitable[T]],
    ctx: RunnerContext,
    *,
    judge: Judge | None = None,
    discarded_tokens: Callable[[T], int] | None = None,
) -> ExecutionResult[T]:
    """Try the route's candidates in order and return the first accepted answer.

    ``attempt(candidate, durable_id, gated=...)`` raises ``CandidateAttemptFailed`` to
    move on to the next candidate; ``gated`` is True on a tier whose answer can
    still be rejected, where the caller leaves the output schema to ``judge``.
    For a tiered route, ``judge`` decides whether the answer escalates: a rejected
    answer is discarded before any of its tool calls runs, and the request moves to
    the next untried higher tier. Fallback selections and escalations are
    reported as ``model_router`` executions. The round's block is returned, not
    stored: the caller saves it for a tool loop or attaches it to the response.
    """
    policy = selection.escalation if judge is not None else None
    escalations = selection.escalations_so_far
    tried: list[str] = []
    failed: list[str] = []
    errors: list[Exception] = []
    saved = (
        routing_metadata.peek(ctx.sensory_memory, initial_request_id)
        if not selection.is_router and policy is not None
        else None
    )
    attempted = routing_metadata.attempted_models(saved)
    # A tool round resumes on the accepted model, even though it answered before.
    attempted.discard(selection.selected_model)
    history: list[dict[str, Any]] = []
    escalated_tokens = 0
    via_fallback = False
    fallback_attempted = False
    pending = deque(selection.attempt_order())
    while pending:
        candidate = pending.popleft()
        if candidate in attempted:
            continue
        attempted.add(candidate)
        tried.append(candidate)
        if selection.is_router and via_fallback:
            _report_fallback(initial_request_id, selection, candidate, failed[-1], ctx)
        next_tier = (
            escalation_evaluator.next_untried_tier(
                policy, candidate, escalations, attempted
            )
            if policy is not None
            else None
        )
        try:
            result = await attempt(
                candidate,
                selection.durable_chat_call_id(candidate),
                gated=next_tier is not None,
            )
            if next_tier is not None and judge is not None:
                eval_start = _utc_now_iso()
                try:
                    decision, judged, schema_discarded = await judge(
                        candidate, result, next_tier
                    )
                except escalation_evaluator.SignalFailure as error:
                    _report_escalation_failure(
                        initial_request_id, selection, candidate, eval_start, error, ctx
                    )
                    # A signal that cannot judge the round fails the logical request.
                    raise ModelRoutingExecutionException(
                        [candidate], [error]
                    ) from error
        except CandidateAttemptFailed as failure:
            failed.append(candidate)
            errors.append(failure.error)
            via_fallback = True
            fallback_attempted = True
            continue
        if next_tier is not None and judge is not None:
            if decision is not None:
                escalations += 1
                discarded = schema_discarded + (
                    discarded_tokens(result) if discarded_tokens is not None else 0
                )
                escalated_tokens += discarded
                history.append(_escalation_record(decision, discarded))
                esc_end = _utc_now_iso()
                esc_start = esc_end if decision.from_output_schema else eval_start
                _report_escalation(
                    initial_request_id,
                    selection,
                    decision,
                    discarded,
                    esc_start,
                    esc_end,
                    ctx,
                )
                _logger.info(
                    "Chat request %s escalated from '%s' to '%s' on router '%s' "
                    "(%s: %s)",
                    initial_request_id,
                    decision.from_tier,
                    decision.to_tier,
                    selection.requested_model,
                    decision.signal,
                    decision.reason,
                )
                if decision.to_tier in pending:
                    pending.remove(decision.to_tier)
                pending.appendleft(decision.to_tier)
                via_fallback = False
                continue
            result = judged
        block = None
        if selection.is_router:
            block = routing_metadata.build(
                selection,
                candidate,
                tried,
                fallback_attempted=fallback_attempted,
                escalation_history=history,
                escalated_tokens=escalated_tokens,
            )
        elif saved is not None:
            block = routing_metadata.merge_escalations(
                saved, candidate, history, escalated_tokens
            )
        return ExecutionResult(initial_request_id, candidate, result, block)
    if not errors:
        errors.append(
            RuntimeError(
                f"Every escalation tier of router '{selection.requested_model}' "
                "answered and was rejected by the quality policy, and no candidate "
                "is left to answer."
            )
        )
        failed.append(selection.requested_model)
    raise ModelRoutingExecutionException(failed, errors)


def _escalation_record(
    decision: "EscalationDecision", discarded_tokens: int
) -> dict[str, Any]:
    record: dict[str, Any] = {
        "from": decision.from_tier,
        "to": decision.to_tier,
        "signal": decision.signal,
        "reason": decision.reason,
    }
    if decision.score is not None:
        record["score"] = decision.score
    record["discarded_tokens"] = discarded_tokens
    return record


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def _report_fallback(
    request_id: UUID,
    selection: ResolvedModelRoute,
    candidate: str,
    failed_model: str,
    ctx: RunnerContext,
) -> None:
    now = _utc_now_iso()
    metadata: dict[str, Any] = {
        ModelRouterExecutionMetadataKeys.REQUEST_ID: str(request_id),
        ModelRouterExecutionMetadataKeys.CANDIDATES: list(selection.candidates),
        ModelRouterExecutionMetadataKeys.SELECTED_MODEL: candidate,
        ModelRouterExecutionMetadataKeys.DECISION_SOURCE: (
            ModelRouterExecutionMetadataKeys.SOURCE_FALLBACK
        ),
        ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED: selection.fallback_enabled,
        ModelRouterExecutionMetadataKeys.FALLBACK_FROM: failed_model,
        ModelRouterExecutionMetadataKeys.REASON: (
            f"fallback after model '{failed_model}' failed"
        ),
    }
    if selection.metadata:
        metadata[ModelRouterExecutionMetadataKeys.METADATA] = dict(selection.metadata)
    execution_id = ExecutionReporters.started_at(
        ctx,
        ExecutionEntityTypes.MODEL_ROUTER,
        selection.requested_model,
        metadata,
        now,
    )
    ExecutionReporters.succeeded_at(
        ctx,
        execution_id,
        ExecutionEntityTypes.MODEL_ROUTER,
        selection.requested_model,
        metadata,
        now,
    )


def _report_escalation(
    request_id: UUID,
    selection: ResolvedModelRoute,
    decision: "EscalationDecision",
    discarded_tokens: int,
    started_at: str,
    finished_at: str,
    ctx: RunnerContext,
) -> None:
    metadata: dict[str, Any] = {
        ModelRouterExecutionMetadataKeys.REQUEST_ID: str(request_id),
        ModelRouterExecutionMetadataKeys.CANDIDATES: list(selection.candidates),
        ModelRouterExecutionMetadataKeys.SELECTED_MODEL: decision.to_tier,
        ModelRouterExecutionMetadataKeys.DECISION_SOURCE: (
            ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION
        ),
        ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED: selection.fallback_enabled,
        ModelRouterExecutionMetadataKeys.ESCALATED_FROM: decision.from_tier,
        ModelRouterExecutionMetadataKeys.SIGNAL: decision.signal,
        ModelRouterExecutionMetadataKeys.DISCARDED_TOKENS: discarded_tokens,
    }
    if decision.reason is not None:
        metadata[ModelRouterExecutionMetadataKeys.REASON] = decision.reason
    if decision.score is not None:
        metadata[ModelRouterExecutionMetadataKeys.SCORE] = decision.score
    execution_id = ExecutionReporters.started_at(
        ctx,
        ExecutionEntityTypes.MODEL_ROUTER,
        selection.requested_model,
        metadata,
        started_at,
    )
    ExecutionReporters.succeeded_at(
        ctx,
        execution_id,
        ExecutionEntityTypes.MODEL_ROUTER,
        selection.requested_model,
        metadata,
        finished_at,
    )


def _report_escalation_failure(
    request_id: UUID,
    selection: ResolvedModelRoute,
    candidate: str,
    started_at: str,
    error: BaseException,
    ctx: RunnerContext,
) -> None:
    finished_at = _utc_now_iso()
    metadata: dict[str, Any] = {
        ModelRouterExecutionMetadataKeys.REQUEST_ID: str(request_id),
        ModelRouterExecutionMetadataKeys.CANDIDATES: list(selection.candidates),
        ModelRouterExecutionMetadataKeys.DECISION_SOURCE: (
            ModelRouterExecutionMetadataKeys.SOURCE_ESCALATION
        ),
        ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED: selection.fallback_enabled,
        ModelRouterExecutionMetadataKeys.ESCALATED_FROM: candidate,
    }
    execution_id = ExecutionReporters.started_at(
        ctx,
        ExecutionEntityTypes.MODEL_ROUTER,
        selection.requested_model,
        metadata,
        started_at,
    )
    ExecutionReporters.failed_at(
        ctx,
        execution_id,
        ExecutionEntityTypes.MODEL_ROUTER,
        selection.requested_model,
        metadata,
        error,
        ExecutionProblemCategories.MODEL_ROUTING_FAILED,
        finished_at,
    )


def resolve_route_after_tool_calls(
    sensory_memory: MemoryObject, request_id: UUID, model: str, ctx: RunnerContext
) -> ResolvedModelRoute:
    """The route of a tool round.

    The already-selected model, with the router's escalation policy still in force
    when the initial request went through a tiered router. Tool rounds never
    re-route and never fall back; the policy is the one thing that can still move
    the request. A request with no saved block continues as a direct one.
    """
    saved = routing_metadata.peek(sensory_memory, request_id)
    router = routing_metadata.router_of(saved)
    if router is None or not ctx.has_resource(router, ResourceType.MODEL_ROUTER):
        return ResolvedModelRoute.direct(model)
    resolved = ctx.get_resource(router, ResourceType.MODEL_ROUTER)
    escalation = resolved.escalation
    if escalation is None:
        return ResolvedModelRoute.direct(model)
    return ResolvedModelRoute.continued(
        router,
        model,
        list(resolved.candidates),
        fallback_enabled=resolved.fallback,
        escalation=escalation,
        escalations_so_far=routing_metadata.recorded_escalations(saved),
    )


def save_routing_metadata(
    sensory_memory: MemoryObject, result: ExecutionResult
) -> None:
    """Keep the round's block while the request continues in a tool loop.

    A round without a block of its own leaves the saved one in place.
    """
    if result.routing_metadata is not None:
        routing_metadata.save(
            sensory_memory, result.request_id, result.routing_metadata
        )


def get_and_clear_routing_metadata(
    sensory_memory: MemoryObject, result: ExecutionResult
) -> dict[str, Any] | None:
    """Return the block to attach to the final response and remove the saved one.

    None when the request never went through a router.
    """
    saved = routing_metadata.take(sensory_memory, result.request_id)
    return result.routing_metadata if result.routing_metadata is not None else saved


def clear_routing_metadata(sensory_memory: MemoryObject, request_id: UUID) -> None:
    """Remove the request's saved block when the request fails."""
    routing_metadata.take(sensory_memory, request_id)
