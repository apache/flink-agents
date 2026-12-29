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
"""Resolved selection and fallback order."""

from dataclasses import dataclass, field
from typing import Any

from flink_agentic_streams.api.chat_models.escalation import Escalation


@dataclass
class ResolvedModelRoute:
    """Facts about one initial request's model selection."""

    requested_model: str
    selected_model: str
    candidates: list[str]
    is_router: bool = False
    fallback_enabled: bool = False
    decision_source: str = "direct"
    reason: str | None = None
    score: float | None = None
    metadata: dict[str, Any] = field(default_factory=dict)
    # The router's escalation policy when the request is tiered.
    escalation: Escalation | None = None
    # Hops already taken by this request in earlier rounds (continuation routes).
    escalations_so_far: int = 0

    @classmethod
    def continued(
        cls,
        router: str,
        model: str,
        candidates: list[str],
        *,
        fallback_enabled: bool,
        escalation: Escalation,
        escalations_so_far: int,
    ) -> "ResolvedModelRoute":
        """A tool round of a tiered request.

        No routing decision and no candidate fallback, as for any tool round, but
        the escalation policy stays in force so a weak round can still move the
        request up a tier. ``model`` is the tier the request currently sits on.
        """
        return cls(
            router,
            model,
            list(candidates),
            fallback_enabled=fallback_enabled,
            escalation=escalation,
            escalations_so_far=escalations_so_far,
        )

    @classmethod
    def direct(cls, model: str) -> "ResolvedModelRoute":
        """Resolve a concrete model without routing."""
        return cls(model, model, [model])

    def attempt_order(self) -> list[str]:
        """Selected model first, then remaining candidates in declared order."""
        return [self.selected_model] + (
            [name for name in self.candidates if name != self.selected_model]
            if self.is_router and self.fallback_enabled
            else []
        )

    def durable_chat_call_id(self, candidate: str) -> str:
        """Stable call identity, scoped by the durable action's sequence."""
        if self.is_router or (
            self.escalation is not None and candidate != self.selected_model
        ):
            # A tool round escalated to another tier: the current tier's attempt
            # keeps the plain "chat" id; the escalated attempt gets its own.
            return f"chat:{self.requested_model}:{candidate}"
        return "chat"
