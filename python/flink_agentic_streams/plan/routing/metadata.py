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
"""Build, keep and hand back a routed request's ``model_routing`` block."""

from typing import Any
from uuid import UUID

from flink_agentic_streams.api.memory_object import MemoryObject
from flink_agentic_streams.plan.routing.resolved_route import ResolvedModelRoute

# Sensory-memory key; checkpointed state, so the name must not change.
ROUTING_METADATA_CONTEXT = "_ROUTING_METADATA_CONTEXT"


ROUTER_KEY = "router"
ESCALATIONS_KEY = "escalations"
ESCALATED_TOKENS_KEY = "escalated_tokens"
ESCALATION_ATTEMPTED_KEY = "escalation_attempted"


def build(
    route: ResolvedModelRoute,
    final_model: str,
    tried: list[str],
    *,
    fallback_attempted: bool | None = None,
    escalation_history: list[dict[str, Any]] | None = None,
    escalated_tokens: int = 0,
) -> dict[str, Any]:
    """Build the Java-compatible ``model_routing`` block of a round.

    ``fallback_attempted`` is an actual fallback (a candidate answered after another
    failed); it defaults to the final model differing from the selected one.
    ``decision_source`` records the last step that changed the model.
    """
    history = list(escalation_history or [])
    escalated_to = [str(record["to"]) for record in history]
    if fallback_attempted is None:
        fallback_attempted = final_model != route.selected_model and not history
    source = route.decision_source
    if final_model in escalated_to:
        source = "escalation"
    elif fallback_attempted:
        source = "fallback"
    block = {
        ROUTER_KEY: route.requested_model,
        "selected_model": route.selected_model,
        "final_model": final_model,
        "candidates": list(route.candidates),
        "decision_source": source,
        "fallback_enabled": route.fallback_enabled,
        "fallback_attempted": fallback_attempted,
        "fallback_models_tried": [m for m in tried[1:] if m not in escalated_to],
        ESCALATION_ATTEMPTED_KEY: bool(history),
        ESCALATIONS_KEY: history,
        ESCALATED_TOKENS_KEY: escalated_tokens,
        "metadata": dict(route.metadata),
    }
    if route.reason is not None:
        block["reason"] = route.reason
    if route.score is not None:
        block["score"] = route.score
    return block


def merge_escalations(
    saved: dict[str, Any],
    final_model: str,
    escalation_history: list[dict[str, Any]],
    escalated_tokens: int,
) -> dict[str, Any]:
    """Fold a later round's hops into the block saved when the tool loop started."""
    block = dict(saved)
    block["final_model"] = final_model
    history = list(saved.get(ESCALATIONS_KEY) or []) + list(escalation_history)
    block[ESCALATIONS_KEY] = history
    block[ESCALATION_ATTEMPTED_KEY] = bool(history)
    tokens = saved.get(ESCALATED_TOKENS_KEY)
    total = tokens if isinstance(tokens, int) and not isinstance(tokens, bool) else 0
    block[ESCALATED_TOKENS_KEY] = total + escalated_tokens
    if escalation_history:
        block["decision_source"] = "escalation"
    return block


def router_of(saved: dict[str, Any] | None) -> str | None:
    """The router a saved block was produced by, or None."""
    router = None if saved is None else saved.get(ROUTER_KEY)
    return router if isinstance(router, str) else None


def attempted_models(saved: dict[str, Any] | None) -> set[str]:
    """Recover the models reached by selection, fallback or escalation."""
    if not saved:
        return set()
    tried = set(saved.get("fallback_models_tried") or [])
    if selected := saved.get("selected_model"):
        tried.add(selected)
    tried.update(hop["to"] for hop in saved.get(ESCALATIONS_KEY) or [])
    return tried


def recorded_escalations(saved: dict[str, Any] | None) -> int:
    """Hops already recorded in a saved block."""
    history = None if saved is None else saved.get(ESCALATIONS_KEY)
    return len(history) if isinstance(history, list) else 0


def peek(sensory_memory: MemoryObject, request_id: UUID) -> dict[str, Any] | None:
    """The request's saved block, left in place; None when there is none."""
    context = sensory_memory.get(ROUTING_METADATA_CONTEXT) or {}
    return context.get(str(request_id))


def save(sensory_memory: MemoryObject, request_id: UUID, block: dict[str, Any]) -> None:
    """Save the request's block; replaces the one saved by an earlier round."""
    context = dict(sensory_memory.get(ROUTING_METADATA_CONTEXT) or {})
    context[str(request_id)] = block
    sensory_memory.set(ROUTING_METADATA_CONTEXT, context)


def take(sensory_memory: MemoryObject, request_id: UUID) -> dict[str, Any] | None:
    """Remove and return the request's saved block; None when there is none."""
    context = dict(sensory_memory.get(ROUTING_METADATA_CONTEXT) or {})
    block = context.pop(str(request_id), None)
    if block is not None:
        sensory_memory.set(ROUTING_METADATA_CONTEXT, context)
    return block
