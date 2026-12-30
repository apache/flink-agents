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
"""Declarations for quality-triggered escalation in model routing.

This mirrors ``org.apache.flink.agenticstreams.api.chat.model.routing.Escalation``
and writes the same descriptor arguments, so a router declared in either language
reads the same in the agent plan.
"""

import copy
import math
from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from types import MappingProxyType
from typing import Annotated, Any, Mapping, Sequence
from uuid import UUID

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.stability import Internal, experimental, internal

TIERS_KEY: Annotated[str, Internal()] = "escalation_tiers"
# Java stores the cap as an int and treats Integer.MAX_VALUE as "no cap".
_UNCAPPED = 2**31 - 1
SIGNALS_KEY: Annotated[str, Internal()] = "escalation_signals"
MAX_ESCALATIONS_KEY: Annotated[str, Internal()] = "escalation_max"

SIGNAL_TYPE_KEY: Annotated[str, Internal()] = "type"
SIGNAL_TYPE_DECISION_MODEL: Annotated[str, Internal()] = "decision_model"
SIGNAL_TYPE_CUSTOM: Annotated[str, Internal()] = "custom"
DECISION_MODEL_KEY: Annotated[str, Internal()] = "decision_model"
MIN_PROBABILITY_KEY: Annotated[str, Internal()] = "min_probability"
INSTRUCTIONS_KEY: Annotated[str, Internal()] = "instructions"
SIGNAL_CLASS_KEY: Annotated[str, Internal()] = "signal_class"
ARGS_KEY: Annotated[str, Internal()] = "args"


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class QualityVerdict:
    """A quality signal's judgment of one model round."""

    escalate: bool
    reason: str | None = None
    score: float | None = None

    @classmethod
    def accept(cls) -> "QualityVerdict":
        """Keep the answer; the loop continues on the current tier."""
        return cls(escalate=False)

    @classmethod
    def escalate_with(cls, reason: str, score: float | None = None) -> "QualityVerdict":
        """Reject the answer; the request moves to the next tier."""
        if not isinstance(reason, str):
            msg = "An escalating verdict requires a reason."
            raise TypeError(msg)
        return cls(escalate=True, reason=reason, score=score)


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class QualityContext:
    """The request, one candidate's answer and the tiers available to a quality signal.

    Messages capture the rendered application prompt and conversation before
    pre-hooks run. They include prior tool results and exclude framework
    instructions for the output schema, skill discovery and forced final answers.

    The response includes any changes made by post-hooks. Tools reflect additions,
    removals and reordering by pre-hooks for this round. For a Java setup without
    chat hooks, the selection is unavailable and the tool list is empty.
    """

    request_id: UUID
    router: str
    candidate: str
    tier_index: int
    tiers: Sequence[str]
    messages: Sequence[ChatMessage]
    prompt_args: Mapping[str, Any]
    response: ChatResult
    tools: Sequence[Any] = ()

    def __post_init__(self) -> None:
        object.__setattr__(self, "tiers", tuple(self.tiers))
        object.__setattr__(self, "messages", tuple(copy.deepcopy(self.messages)))
        object.__setattr__(
            self,
            "prompt_args",
            MappingProxyType(copy.deepcopy(dict(self.prompt_args or {}))),
        )
        object.__setattr__(self, "tools", tuple(self.tools or ()))


@experimental(since=V1_0_0)
class QualitySignal(ABC):
    """A user-defined check that accepts an answer or asks to escalate it.

    For a final answer with an output schema, signals see the response after
    any native conversion and successful validation. Invalid answers escalate
    without running signals.
    """

    @abstractmethod
    def evaluate(self, context: QualityContext) -> QualityVerdict:
        """Judge one model round; raising fails the request."""


def _require_text(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip())


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class EscalationSignal:
    """One declared quality signal: its type tag and arguments."""

    type: str
    arguments: Mapping[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        object.__setattr__(
            self, "arguments", MappingProxyType(copy.deepcopy(dict(self.arguments)))
        )

    @internal
    def to_map(self) -> dict[str, Any]:
        """Return the descriptor form, the type tag first."""
        return {SIGNAL_TYPE_KEY: self.type, **copy.deepcopy(dict(self.arguments))}

    @classmethod
    @internal
    def from_map(cls, subject: str, declared: Mapping[Any, Any]) -> "EscalationSignal":
        """Decode a descriptor entry without validating its arguments."""
        signal_type = declared.get(SIGNAL_TYPE_KEY)
        if not isinstance(signal_type, str):
            msg = f"{subject} has an escalation signal without a '{SIGNAL_TYPE_KEY}'."
            raise ValueError(msg)  # noqa: TRY004 - Java's IllegalArgumentException
        arguments = {}
        for key, value in declared.items():
            if not isinstance(key, str):
                msg = f"{subject} has an escalation signal with a non-string key."
                raise ValueError(msg)  # noqa: TRY004 - Java's IllegalArgumentException
            if key != SIGNAL_TYPE_KEY:
                arguments[key] = value
        return cls(signal_type, arguments)

    @internal
    def validate(self, subject: str) -> None:
        """Check the arguments the signal type requires."""
        args = self.arguments
        if self.type == SIGNAL_TYPE_DECISION_MODEL:
            if not _require_text(args.get(DECISION_MODEL_KEY)):
                msg = (
                    f"{subject} decision-model signal requires a non-empty "
                    f"'{DECISION_MODEL_KEY}'."
                )
                raise ValueError(msg)
            bound = args.get(MIN_PROBABILITY_KEY)
            if (
                isinstance(bound, bool)
                or not isinstance(bound, int | float)
                or math.isnan(bound)
                or not 0.0 <= bound <= 1.0
            ):
                msg = (
                    f"{subject} decision-model signal requires "
                    f"'{MIN_PROBABILITY_KEY}' in [0, 1]."
                )
                raise ValueError(msg)
            instructions = args.get(INSTRUCTIONS_KEY)
            if instructions is not None and not _require_text(instructions):
                msg = (
                    f"{subject} decision-model signal '{INSTRUCTIONS_KEY}' must be "
                    "a non-empty string when provided."
                )
                raise ValueError(msg)
        elif self.type == SIGNAL_TYPE_CUSTOM:
            if not _require_text(args.get(SIGNAL_CLASS_KEY)):
                msg = f"{subject} custom signal requires a non-empty '{SIGNAL_CLASS_KEY}'."
                raise ValueError(msg)
            signal_args = args.get(ARGS_KEY)
            if signal_args is not None and not isinstance(signal_args, Mapping):
                msg = f"{subject} custom signal '{ARGS_KEY}' must be a map."
                raise ValueError(msg)
        else:
            msg = f"{subject} has an escalation signal of unknown type '{self.type}'."
            raise ValueError(msg)


def _require_declaration(tiers: Sequence[str], max_escalations: int | None) -> None:
    if len(tiers) < 2:
        msg = (
            f"Escalation needs at least two tiers, cheapest first (got {list(tiers)})."
        )
        raise ValueError(msg)
    seen = set()
    for tier in tiers:
        if not _require_text(tier):
            msg = "Escalation tiers must be non-blank names."
            raise ValueError(msg)
        if tier in seen:
            msg = f"Escalation tier '{tier}' is declared more than once."
            raise ValueError(msg)
        seen.add(tier)
    if max_escalations is not None and max_escalations < 1:
        msg = "max_escalations must be at least 1."
        raise ValueError(msg)


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class Escalation:
    """Ordered tiers, cheapest first, the signals that judge answers, and a cap.

    An answer that arrives but fails a signal is discarded before its tool calls run,
    and the request moves to the next tier. Fallback keeps handling invocation
    failures. The builder methods follow Java's names in snake case.

    Fields, with their Java counterparts:

    - ``tier_names``: ``getTiers()``, written as ``escalation_tiers``.
    - ``signals``: ``getSignals()``, written as ``escalation_signals``.
    - ``max``: the declared cap, written as ``escalation_max``; ``None`` when
      undeclared, where Java holds ``Integer.MAX_VALUE``. It is not Java's effective
      ``getMaxEscalations()``, which is ``min(max, len(tiers) - 1)``.

    Only the declaration is available in Python so far: a router that declares tiers
    is rejected until the Python engine executes them.
    """

    tier_names: tuple[str, ...]
    signals: tuple[EscalationSignal, ...] = ()
    max: int | None = None

    @classmethod
    def tiers(cls, *tiers: str) -> "Escalation":
        """Declare the tiers, cheapest first."""
        return cls._declared(tuple(tiers), (), None)

    def when(self, signal: EscalationSignal) -> "Escalation":
        """Add a quality signal; signals run in declaration order."""
        if not isinstance(signal, EscalationSignal):
            msg = "Escalation.when(...) takes a signal from QualitySignals."
            raise TypeError(msg)
        return self._declared(self.tier_names, (*self.signals, signal), self.max)

    def max_escalations(self, max_escalations: int) -> "Escalation":
        """Cap how many times one request may escalate."""
        if isinstance(max_escalations, bool) or not isinstance(max_escalations, int):
            msg = "max_escalations must be an integer."
            raise TypeError(msg)
        if max_escalations > _UNCAPPED:
            # Java takes an int; Integer.MAX_VALUE already means no cap.
            msg = f"max_escalations must fit a Java int (at most {_UNCAPPED})."
            raise ValueError(msg)
        return self._declared(self.tier_names, self.signals, max_escalations)

    @classmethod
    def _declared(
        cls,
        tiers: tuple[str, ...],
        signals: tuple[EscalationSignal, ...],
        max_escalations: int | None,
    ) -> "Escalation":
        _require_declaration(tiers, max_escalations)
        return cls(tiers, signals, max_escalations)

    @property
    def effective_max_escalations(self) -> int:
        """The cap, bounded by the number of tiers above the first."""
        limit = len(self.tier_names) - 1
        return limit if self.max is None else min(self.max, limit)

    @internal
    def next_tier(self, candidate: str) -> str | None:
        """Return the tier after ``candidate``, or None at the top or off the list."""
        if candidate not in self.tier_names:
            return None
        index = self.tier_names.index(candidate)
        return self.tier_names[index + 1] if index + 1 < len(self.tier_names) else None

    @internal
    def to_arguments(self, arguments: dict[str, Any]) -> None:
        """Write the descriptor arguments Java reads."""
        arguments[TIERS_KEY] = list(self.tier_names)
        if self.signals:
            arguments[SIGNALS_KEY] = [signal.to_map() for signal in self.signals]
        if self.max is not None and self.max < _UNCAPPED:
            arguments[MAX_ESCALATIONS_KEY] = self.max

    @classmethod
    @internal
    def from_arguments(
        cls, subject: str, arguments: Mapping[str, Any]
    ) -> "Escalation | None":
        """Decode descriptor arguments; None when no tiers are declared.

        Decoding checks shapes only; call ``validate`` for the declaration rules.
        """
        raw_tiers = arguments.get(TIERS_KEY)
        # Unlike Java's containsKey, a null signal list or cap counts as absent:
        # RouterDeclaration serializes unset fields as null in its JSON round trip.
        if raw_tiers is None:
            if (
                arguments.get(SIGNALS_KEY) is not None
                or arguments.get(MAX_ESCALATIONS_KEY) is not None
            ):
                msg = (
                    f"{subject} declares escalation signals or a cap without "
                    f"'{TIERS_KEY}'."
                )
                raise ValueError(msg)
            return None
        if not isinstance(raw_tiers, list | tuple):
            msg = (
                f"{subject} declares '{TIERS_KEY}' as {type(raw_tiers).__name__}; "
                "expected a list of names."
            )
            raise ValueError(msg)  # noqa: TRY004 - Java's IllegalArgumentException
        for tier in raw_tiers:
            if not isinstance(tier, str):
                msg = f"{subject} has a non-string escalation tier: {tier!r}"
                raise ValueError(msg)  # noqa: TRY004 - Java's IllegalArgumentException
        raw_signals = arguments.get(SIGNALS_KEY)
        signals = []
        if raw_signals is not None:
            if not isinstance(raw_signals, list | tuple):
                msg = (
                    f"{subject} declares '{SIGNALS_KEY}' as "
                    f"{type(raw_signals).__name__}; expected a list."
                )
                raise ValueError(msg)
            for declared in raw_signals:
                if not isinstance(declared, Mapping):
                    msg = (
                        f"{subject} has an escalation signal that is not a map: "
                        f"{declared!r}"
                    )
                    raise ValueError(msg)  # noqa: TRY004 - Java's IllegalArgumentException
                signals.append(EscalationSignal.from_map(subject, declared))
        raw_max = arguments.get(MAX_ESCALATIONS_KEY)
        if isinstance(raw_max, float) and math.isfinite(raw_max):
            # Java reads the cap through Number.longValue(), which truncates.
            raw_max = int(raw_max)
        if raw_max is not None and (
            isinstance(raw_max, bool) or not isinstance(raw_max, int) or raw_max < 1
        ):
            msg = (
                f"{subject} declares '{MAX_ESCALATIONS_KEY}' as {raw_max!r}; "
                "expected a positive integer."
            )
            raise ValueError(msg)
        if raw_max is not None and raw_max >= _UNCAPPED:
            raw_max = None
        return cls(tuple(raw_tiers), tuple(signals), raw_max)

    @internal
    def validate(self, subject: str) -> None:
        """Check the tiers, the cap and every signal."""
        try:
            _require_declaration(self.tier_names, self.max)
        except ValueError as error:
            rule = str(error)
            if rule.startswith("Escalation "):
                rule = "e" + rule[1:]
            msg = f"{subject} {rule}"
            raise ValueError(msg) from error
        for signal in self.signals:
            signal.validate(subject)

    @internal
    def require_tiers_are_candidates(
        self, subject: str, candidates: Sequence[str]
    ) -> None:
        """Every tier must be one of the router's candidates."""
        for tier in self.tier_names:
            if tier not in candidates:
                msg = (
                    f"{subject} escalation tier '{tier}' is not one of the "
                    f"candidates {list(candidates)}."
                )
                raise ValueError(msg)


@experimental(since=V1_0_0)
class QualitySignals:
    """Factories for the quality signals an escalation can declare."""

    @staticmethod
    def decision(
        decision_model: str, min_probability: float, instructions: str | None = None
    ) -> EscalationSignal:
        """A registered decision model judges the answer; below the bound escalates.

        A round made only of tool calls is not judged by this signal.
        """
        arguments: dict[str, Any] = {
            DECISION_MODEL_KEY: decision_model,
            MIN_PROBABILITY_KEY: min_probability,
        }
        if instructions is not None:
            arguments[INSTRUCTIONS_KEY] = instructions
        signal = EscalationSignal(SIGNAL_TYPE_DECISION_MODEL, arguments)
        signal.validate("QualitySignals.decision")
        return signal

    @staticmethod
    def custom(
        signal: type | str, args: Mapping[str, Any] | None = None
    ) -> EscalationSignal:
        """A user-defined signal, named by class or ``module.ClassName``."""
        path = (
            signal
            if isinstance(signal, str)
            else f"{signal.__module__}.{signal.__qualname__}"
        )
        arguments: dict[str, Any] = {SIGNAL_CLASS_KEY: path}
        if args:
            arguments[ARGS_KEY] = dict(args)
        declared = EscalationSignal(SIGNAL_TYPE_CUSTOM, arguments)
        declared.validate("QualitySignals.custom")
        return declared
