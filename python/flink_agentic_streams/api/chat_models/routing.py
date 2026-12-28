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
"""Python declarations for select-not-delegate model routing."""

import copy
import re
from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from enum import Enum
from types import MappingProxyType
from typing import TYPE_CHECKING, Annotated, Any, Mapping, Sequence
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, model_validator

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole
from flink_agentic_streams.api.chat_models.escalation import Escalation
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceName
from flink_agentic_streams.api.stability import (
    Experimental,
    Internal,
    experimental,
    internal,
)

RULE_PATTERN_FLAGS: Annotated[re.RegexFlag, Internal()] = re.IGNORECASE | re.ASCII


@experimental(since=V1_0_0)
class RoutingStrategyType(str, Enum):
    """Language-neutral strategy tags shared with Java."""

    RULE_BASED = "rule_based"
    CUSTOM = "custom"
    LLM_JUDGE = "llm_judge"
    DECISION_MODEL = "decision_model"

    # Keep enum assignments unannotated so type checkers infer their literal values.
    if not TYPE_CHECKING:
        LLM_JUDGE: Annotated[str, Experimental(in_progress=True)]
        DECISION_MODEL: Annotated[str, Experimental(in_progress=True)]


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class RoutingStrategy:
    """A strategy declaration; execution is owned by the plan layer."""

    type: RoutingStrategyType
    arguments: Mapping[str, Any] = field(default_factory=dict)
    executor_class: str | None = None

    def __post_init__(self) -> None:
        object.__setattr__(self, "type", RoutingStrategyType(self.type))
        object.__setattr__(
            self, "arguments", MappingProxyType(copy.deepcopy(dict(self.arguments)))
        )
        if self.type == RoutingStrategyType.DECISION_MODEL:
            msg = "Decision-model routing is not supported in Python yet."
            raise ValueError(msg)
        if self.type == RoutingStrategyType.LLM_JUDGE:
            msg = "LLM-judge routing is not supported in Python yet."
            raise ValueError(msg)
        if self.type == RoutingStrategyType.CUSTOM:
            if not isinstance(self.executor_class, str) or not self.executor_class:
                msg = "A CUSTOM routing strategy requires an executor class name."
                raise ValueError(msg)
        elif self.executor_class is not None:
            msg = "Only CUSTOM strategies carry an executor class."
            raise ValueError(msg)
        if self.type == RoutingStrategyType.RULE_BASED:
            rules = self.arguments.get("rules")
            if rules is not None:
                if not isinstance(rules, dict):
                    msg = "'rules' must be a map of candidate names to regex strings."
                    raise ValueError(msg)
                for name, pattern in rules.items():
                    if (
                        not isinstance(name, str)
                        or not name
                        or not isinstance(pattern, str)
                    ):
                        msg = (
                            "Rules require non-empty candidate names and regex strings."
                        )
                        raise ValueError(msg)
                    try:
                        re.compile(pattern, RULE_PATTERN_FLAGS)
                    except re.error as error:
                        msg = f"Invalid routing rule for '{name}': {error}"
                        raise ValueError(msg) from error


@experimental(since=V1_0_0)
class Strategies:
    """Factories for serializable routing strategies."""

    @staticmethod
    def rules(rules: Mapping[str, str] | None) -> RoutingStrategy:
        """Select the first rule matching the latest user message."""
        return RoutingStrategy(
            RoutingStrategyType.RULE_BASED,
            {"rules": dict(rules) if rules is not None else None},
        )

    @staticmethod
    def custom(
        executor: type | str, args: Mapping[str, Any] | None = None
    ) -> RoutingStrategy:
        """Declare a named executor accepting an argument map or no arguments."""
        path = (
            executor
            if isinstance(executor, str)
            else f"{executor.__module__}.{executor.__qualname__}"
        )
        return RoutingStrategy(RoutingStrategyType.CUSTOM, args or {}, path)


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class RoutingCandidate:
    """A named chat model and its optional routing description."""

    name: str
    description: str | None = None


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class RoutingDecision:
    """A selection, or an abstention when selected_model is None."""

    selected_model: str | None = None
    reason: str | None = None
    score: float | None = None
    metadata: dict[str, Any] = field(default_factory=dict)

    @classmethod
    def of(cls, model: str) -> "RoutingDecision":
        """Select a candidate by name."""
        if not isinstance(model, str) or not model:
            msg = "A selected model must be a non-empty string."
            raise ValueError(msg)
        return cls(selected_model=model)

    @classmethod
    def abstain(cls) -> "RoutingDecision":
        """Use the router's default selection."""
        return cls()

    @property
    def is_abstain(self) -> bool:
        """Whether the strategy declined to select a model."""
        return self.selected_model is None


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class RoutingContext:
    """Snapshot passed to strategies, without model invocation capabilities."""

    request_id: UUID
    router: str
    messages: Sequence[ChatMessage]
    prompt_args: Mapping[str, Any]
    candidates: Sequence[RoutingCandidate]
    default_model: str | None = None

    def __post_init__(self) -> None:
        object.__setattr__(self, "messages", tuple(copy.deepcopy(self.messages)))
        object.__setattr__(
            self, "prompt_args", MappingProxyType(copy.deepcopy(dict(self.prompt_args)))
        )
        object.__setattr__(self, "candidates", tuple(self.candidates))

    def last_user_message(self) -> str:
        """Return the latest user text, or an empty string."""
        return next(
            (m.text for m in reversed(self.messages) if m.role == MessageRole.USER), ""
        )

    def first_user_message(self) -> str:
        """Return the first user text, or an empty string."""
        return next((m.text for m in self.messages if m.role == MessageRole.USER), "")


@experimental(since=V1_0_0)
class CustomRoutingExecutor(ABC):
    """Select a model; the framework invokes it and handles tools and retries."""

    @abstractmethod
    def route(
        self, strategy: RoutingStrategy, context: RoutingContext
    ) -> RoutingDecision:
        """Return a selection or abstention."""


@internal
class RouterDeclaration(BaseModel):
    """Model router descriptor arguments, checked against the declaration rules.

    The rules live here so that ``ModelRouter.of(...).build()`` can fail at the
    registration call site and the plan can apply the same rules to descriptors that
    did not pass through the builder (YAML, hand-written descriptors, restored plans).
    The resource the engine instantiates is
    ``flink_agentic_streams.plan.routing.model_router.ModelRouter``. It applies the same
    rules again after configuration is merged into the arguments.
    """

    model_config = ConfigDict(hide_input_in_errors=True)

    candidates: list[str]
    candidate_descriptions: dict[str, str] = Field(default_factory=dict)
    default_model: str | None = None
    fallback: bool = False
    strategy_type: str | None = None
    strategy_args: dict[str, Any] = Field(default_factory=dict)
    strategy_executor_class: str | None = None
    # Untyped so Escalation.from_arguments owns the diagnostics for bad shapes.
    escalation_tiers: Any = None
    escalation_signals: Any = None
    escalation_max: Any = None

    @property
    def strategy(self) -> RoutingStrategy | None:
        """Return the validated strategy declaration, or None for tiers only."""
        if self.strategy_type is None:
            return None
        return RoutingStrategy(
            self.strategy_type, self.strategy_args, self.strategy_executor_class
        )

    @property
    def escalation(self) -> Escalation | None:
        """Return the validated escalation declaration, or None."""
        declared = {
            "escalation_tiers": self.escalation_tiers,
            "escalation_signals": self.escalation_signals,
            "escalation_max": self.escalation_max,
        }
        escalation = Escalation.from_arguments("Model router", declared)
        if escalation is not None:
            escalation.validate("Model router")
        return escalation

    @model_validator(mode="after")
    def _validate_router(self) -> "RouterDeclaration":
        if not self.candidates or any(not name for name in self.candidates):
            msg = "A model router requires non-empty candidate names."
            raise ValueError(msg)
        if len(set(self.candidates)) != len(self.candidates):
            msg = "A model router must not declare duplicate candidates."
            raise ValueError(msg)
        if self.default_model is not None and self.default_model not in self.candidates:
            msg = "The default model must be a candidate."
            raise ValueError(msg)
        escalation = self.escalation
        if escalation is not None:
            escalation.require_tiers_are_candidates("Model router", self.candidates)
        strategy = self.strategy
        if strategy is None:
            if escalation is None:
                msg = "A model router requires a strategy or escalation tiers."
                raise ValueError(msg)
            return self
        if strategy.type == RoutingStrategyType.RULE_BASED:
            for name in strategy.arguments.get("rules") or {}:
                if name not in self.candidates:
                    msg = f"Rule model '{name}' is not a candidate."
                    raise ValueError(msg)
        return self


@experimental(since=V1_0_0)
class ModelRouter:
    """Declares a model router; ``of(...)`` starts the descriptor builder.

    The declaration is data only, so it serializes with the agent plan. The descriptor
    names ``ResourceName.ModelRouter.MODEL_ROUTER`` as its class, and the plan replaces
    it with the router resource in ``flink_agentic_streams.plan.routing`` when it
    builds the agent plan, as the Java declaration does.
    """

    @internal
    def __init__(self) -> None:
        """Not instantiable; use ``ModelRouter.of(...)``."""
        msg = (
            "ModelRouter is a declaration; build a descriptor with "
            "ModelRouter.of(...).build()."
        )
        raise TypeError(msg)

    @staticmethod
    def of(*candidates: str) -> "ModelRouterBuilder":
        """Start a descriptor builder with candidates in fallback order."""
        return ModelRouterBuilder(list(candidates))


@experimental(since=V1_0_0)
class ModelRouterBuilder:
    """Build a serializable ModelRouter descriptor."""

    @internal
    def __init__(self, candidates: list[str]) -> None:
        """Start with the declared candidate order."""
        self._args = {"candidates": candidates, "fallback": False}

    def strategy(self, strategy: RoutingStrategy) -> "ModelRouterBuilder":
        """Set the strategy declaration."""
        self._args.update(
            strategy_type=strategy.type.value,
            strategy_args=copy.deepcopy(dict(strategy.arguments)),
        )
        if strategy.executor_class is not None:
            self._args["strategy_executor_class"] = strategy.executor_class
        else:
            self._args.pop("strategy_executor_class", None)
        return self

    def describe(self, candidate: str, description: str) -> "ModelRouterBuilder":
        """Describe a candidate for model-based routing."""
        self._args.setdefault("candidate_descriptions", {})[candidate] = description
        return self

    def default_model(self, model: str) -> "ModelRouterBuilder":
        """Choose the candidate used when a strategy abstains."""
        self._args["default_model"] = model
        return self

    def fallback(self, *, enabled: bool) -> "ModelRouterBuilder":
        """Try remaining candidates after the selected model exhausts retries."""
        self._args["fallback"] = enabled
        return self

    def escalation(self, escalation: Escalation) -> "ModelRouterBuilder":
        """Escalate answers that fail a quality check to the next declared tier.

        Fallback keeps handling invocation failures. With tiers set, ``strategy(...)``
        may be omitted; the request then starts on the default model, the first
        tier unless declared.
        """
        if not isinstance(escalation, Escalation):
            msg = "ModelRouterBuilder.escalation(...) takes an Escalation."
            raise TypeError(msg)
        for key in ("escalation_tiers", "escalation_signals", "escalation_max"):
            self._args.pop(key, None)
        escalation.to_arguments(self._args)
        return self

    def build(self) -> ResourceDescriptor:
        """Validate and return a Python resource descriptor."""
        args = copy.deepcopy(self._args)
        RouterDeclaration(**args)
        return ResourceDescriptor(
            clazz=ResourceName.ModelRouter.MODEL_ROUTER,
            arguments=args,
        )
