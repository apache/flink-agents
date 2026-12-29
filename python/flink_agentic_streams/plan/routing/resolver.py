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
"""Durable route decisions and strategy execution."""

import copy
import re
from concurrent.futures import CancelledError
from datetime import datetime, timezone
from typing import Any
from uuid import UUID

from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_models.routing import (
    RULE_PATTERN_FLAGS,
    RoutingCandidate,
    RoutingContext,
    RoutingDecision,
    RoutingStrategyType,
)
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.trace import (
    ExecutionEntityTypes,
    ExecutionProblemCategories,
    ExecutionReporters,
    ModelRouterExecutionMetadataKeys,
)
from flink_agentic_streams.plan.routing.model_router import ModelRouter
from flink_agentic_streams.plan.routing.resolved_route import ResolvedModelRoute
from flink_agentic_streams.plan.routing.validation import custom_executor_class


class RoutingFailure(Exception):
    """A strategy failed; this is a request failure, never an abstention."""


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def _require_decision(decision: RoutingDecision) -> None:
    if not isinstance(decision, RoutingDecision):
        msg = "Routing executor must return RoutingDecision."
        raise TypeError(msg)


def _route_once(
    router: ModelRouter, context: RoutingContext, executor: Any
) -> tuple[RoutingDecision | None, str | None]:
    try:
        strategy = router.strategy
        if strategy is None:
            # Tiers without a strategy: abstain, so the default model (the first
            # tier unless declared) starts the request.
            decision = RoutingDecision.abstain()
        elif strategy.type == RoutingStrategyType.RULE_BASED:
            decision = RoutingDecision.abstain()
            text = context.last_user_message()
            if text:
                for name, pattern in (strategy.arguments.get("rules") or {}).items():
                    if re.search(pattern, text, RULE_PATTERN_FLAGS):
                        decision = RoutingDecision(
                            name, reason=f"matched rule: {pattern}"
                        )
                        break
        else:
            decision = executor.route(strategy, context)
        _require_decision(decision)
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        return None, f"{type(error).__name__}: {error}"
    else:
        return decision, None


def _unwrap_route_outcome(
    decision: RoutingDecision | None, error: str | None
) -> RoutingDecision:
    if error is not None:
        raise RoutingFailure(error)
    return decision


async def resolve(
    request_id: UUID,
    model: str,
    messages: list[ChatMessage],
    prompt_args: dict | None,
    ctx: RunnerContext,
) -> ResolvedModelRoute:
    """Select once and persist the strategy outcome before invoking candidates."""
    try:
        is_router = ctx.has_resource(model, ResourceType.MODEL_ROUTER)
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        msg = f"{type(error).__name__}: {error}"
        raise RoutingFailure(msg) from error
    if not is_router:
        return ResolvedModelRoute.direct(model)

    start_metadata: dict[str, Any] = {
        ModelRouterExecutionMetadataKeys.REQUEST_ID: str(request_id),
    }
    execution_id: str | None = None
    try:
        try:
            router = ctx.get_resource(model, ResourceType.MODEL_ROUTER)
            start_metadata[ModelRouterExecutionMetadataKeys.CANDIDATES] = list(
                router.candidates
            )
            start_metadata[ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED] = (
                router.fallback
            )
            execution_id = ExecutionReporters.started(
                ctx,
                ExecutionEntityTypes.MODEL_ROUTER,
                model,
                dict(start_metadata),
            )
            strategy = router.strategy
            executor = None
            if strategy is not None and strategy.type == RoutingStrategyType.CUSTOM:
                # The resource owns the prepared custom executor.
                executor = router._routing_executor
                if executor is None:
                    cls, with_args = custom_executor_class(strategy.executor_class)
                    executor = (
                        cls(copy.deepcopy(dict(strategy.arguments)))
                        if with_args
                        else cls()
                    )
                    router._routing_executor = executor
        except (CancelledError, InterruptedError):
            raise
        except Exception as error:
            msg = f"{type(error).__name__}: {error}"
            raise RoutingFailure(msg) from error

        context = RoutingContext(
            request_id,
            model,
            messages,
            prompt_args or {},
            [
                RoutingCandidate(name, router.candidate_descriptions.get(name))
                for name in router.candidates
            ],
            router.default_model,
        )
        # Storage errors propagate outside the strategy/request failure boundary.
        decision, error = ctx.durable_execute(
            _route_once, router, context, executor, durable_id=f"route:{model}"
        )
        decision = _unwrap_route_outcome(decision, error)
        if not decision.is_abstain and decision.selected_model not in router.candidates:
            metadata = dict(decision.metadata, rejected_model=decision.selected_model)
            if decision.reason is not None:
                metadata["rejected_reason"] = decision.reason
            decision = RoutingDecision(
                reason=f"selected model '{decision.selected_model}' is not a candidate",
                metadata=metadata,
            )
        selected = (
            (router.default_model or router.candidates[0])
            if decision.is_abstain
            else decision.selected_model
        )
        source = (
            ModelRouterExecutionMetadataKeys.SOURCE_DEFAULT
            if decision.is_abstain
            else ModelRouterExecutionMetadataKeys.SOURCE_STRATEGY
        )
        succeeded_metadata: dict[str, Any] = {
            ModelRouterExecutionMetadataKeys.REQUEST_ID: str(request_id),
            ModelRouterExecutionMetadataKeys.CANDIDATES: list(router.candidates),
            ModelRouterExecutionMetadataKeys.SELECTED_MODEL: selected,
            ModelRouterExecutionMetadataKeys.DECISION_SOURCE: source,
            ModelRouterExecutionMetadataKeys.FALLBACK_ENABLED: router.fallback,
        }
        if decision.reason is not None:
            succeeded_metadata[ModelRouterExecutionMetadataKeys.REASON] = (
                decision.reason
            )
        if decision.score is not None:
            succeeded_metadata[ModelRouterExecutionMetadataKeys.SCORE] = decision.score
        if decision.metadata:
            succeeded_metadata[ModelRouterExecutionMetadataKeys.METADATA] = dict(
                decision.metadata
            )
        ExecutionReporters.succeeded(
            ctx,
            execution_id,
            ExecutionEntityTypes.MODEL_ROUTER,
            model,
            succeeded_metadata,
        )
        return ResolvedModelRoute(
            model,
            selected,
            list(router.candidates),
            True,
            router.fallback,
            source,
            decision.reason,
            decision.score,
            dict(decision.metadata),
            escalation=router.escalation,
        )
    except BaseException as exc:
        if execution_id is None:
            now = _utc_now_iso()
            execution_id = ExecutionReporters.started_at(
                ctx,
                ExecutionEntityTypes.MODEL_ROUTER,
                model,
                dict(start_metadata),
                now,
            )
            ExecutionReporters.failed_at(
                ctx,
                execution_id,
                ExecutionEntityTypes.MODEL_ROUTER,
                model,
                dict(start_metadata),
                exc,
                ExecutionProblemCategories.MODEL_ROUTING_FAILED,
                now,
            )
        else:
            ExecutionReporters.failed(
                ctx,
                execution_id,
                ExecutionEntityTypes.MODEL_ROUTER,
                model,
                dict(start_metadata),
                exc,
                ExecutionProblemCategories.MODEL_ROUTING_FAILED,
            )
        raise
