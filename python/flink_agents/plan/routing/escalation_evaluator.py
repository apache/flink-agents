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
"""Judge one routed round against a router's escalation policy.

Mirrors ``org.apache.flink.agents.plan.routing.EscalationEvaluator``: the built-in
structural checks run first, then the declared signals in order. The first signal
that rejects the round decides the hop; a signal that cannot judge the round fails
the request.
"""

import importlib
import inspect
import json
import logging
from concurrent.futures import CancelledError
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any, Mapping, Sequence
from uuid import UUID

from jsonschema import Draft202012Validator

from flink_agents.api.chat_message import (
    ChatMessage,
    MediaBlock,
    MessageRole,
    TextBlock,
    ToolCallBlock,
    ToolResultBlock,
)
from flink_agents.api.chat_models.escalation import (
    ARGS_KEY,
    DECISION_MODEL_KEY,
    INSTRUCTIONS_KEY,
    MIN_PROBABILITY_KEY,
    SIGNAL_CLASS_KEY,
    SIGNAL_TYPE_CUSTOM,
    SIGNAL_TYPE_DECISION_MODEL,
    Escalation,
    EscalationSignal,
    QualityContext,
    QualitySignal,
    QualityVerdict,
)
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.decision_models import (
    DecisionRequest,
    PredicateAnswer,
    PredicateQuestion,
)
from flink_agents.api.resource import ResourceType
from flink_agents.api.runner_context import RunnerContext
from flink_agents.plan.actions import chat_retry_stats
from flink_agents.plan.actions.decision_model_action import decide_with_retries
from flink_agents.plan.resource.java.java_chat_model import JavaChatModelSetup

if TYPE_CHECKING:
    from flink_agents.api.chat_models.chat_model import BaseChatModelSetup

_logger = logging.getLogger(__name__)

# Signal name recorded for the built-in checks.
STRUCTURAL = "structural"
# Question key used for the decision-model signal.
QUESTION_KEY = "quality"
DEFAULT_INSTRUCTIONS = (
    "Does the ANSWER fully and correctly satisfy the REQUEST, with no missing steps,"
    " refusals, or placeholders? Judge the answer, not the question."
)


class SignalFailure(Exception):
    """A signal could not judge the round; the request fails."""


@dataclass(frozen=True)
class EscalationDecision:
    """The decision to escalate a round, as Java's ``EscalationDecision``."""

    from_tier: str
    to_tier: str
    signal: str
    reason: str | None
    score: float | None = None


def tier_index(policy: Escalation, candidate: str) -> int:
    """Position of ``candidate`` in the tiers, or -1 when it is not a tier."""
    tiers = policy.tier_names
    return tiers.index(candidate) if candidate in tiers else -1


def can_escalate(policy: Escalation, candidate: str, escalations_so_far: int) -> bool:
    """True when a rejected answer from ``candidate`` would move the request up a tier.

    The candidate is a tier below the last one and the request still has hops. A
    fallback candidate outside the tiers never escalates.
    """
    return (
        tier_index(policy, candidate) >= 0
        and policy.next_tier(candidate) is not None
        and escalations_so_far < policy.effective_max_escalations
    )


def output_schema_rejected(
    policy: Escalation, candidate: str, error: Exception
) -> EscalationDecision:
    """The structural rejection of an answer the schema could not be applied to."""
    next_tier = policy.next_tier(candidate)
    if next_tier is None:
        msg = f"'{candidate}' is the last tier"
        raise ValueError(msg)
    return EscalationDecision(
        candidate,
        next_tier,
        STRUCTURAL,
        f"answer could not be shaped into the output schema: {_first_line(error)}",
    )


def _error_text(error: BaseException) -> str:
    return f"{type(error).__name__}: {error}"


def _first_line(error: BaseException) -> str:
    text = _error_text(error)
    return text.split("\n", 1)[0].strip()


async def evaluate(
    policy: Escalation,
    request_id: UUID,
    router: str,
    candidate: str,
    escalations_so_far: int,
    messages: Sequence[ChatMessage],
    prompt_args: Mapping[str, Any] | None,
    response: ChatResult,
    chat_model: "BaseChatModelSetup | None",
    ctx: RunnerContext,
) -> EscalationDecision | None:
    """Decide whether the round produced by ``candidate`` should escalate.

    Returns None to accept the round. Raises ``SignalFailure`` when a signal cannot
    judge it (resource lookup, provider error after retries, a custom signal
    raising); cancellation and durable storage failures propagate.
    """
    if not can_escalate(policy, candidate, escalations_so_far):
        return None
    next_tier = policy.next_tier(candidate)
    # A Java-declared candidate binds its tools on the Java side; the Python setup
    # never opens them, so the tool checks cannot be applied to it.
    tools_known = chat_model is not None and not isinstance(
        chat_model, JavaChatModelSetup
    )
    tools = _safe_tools(chat_model) if tools_known else []
    context = QualityContext(
        request_id=request_id,
        router=router,
        candidate=candidate,
        tier_index=tier_index(policy, candidate),
        tiers=policy.tier_names,
        messages=effective_messages(chat_model, messages, prompt_args),
        prompt_args=prompt_args or {},
        response=response,
        tools=tools,
    )

    verdict = structural(context, tools_known=tools_known)
    if verdict.escalate:
        return _decision(candidate, next_tier, STRUCTURAL, verdict)
    tool_only = is_tool_only_round(response)
    for index, signal in enumerate(policy.signals):
        if signal.type == SIGNAL_TYPE_DECISION_MODEL:
            if tool_only:
                # The decision model judges answers, not tool requests. The index
                # still advances so the custom signals keep their durable ids.
                _logger.debug(
                    "Request %s round on '%s' is tool calls only; decision model "
                    "'%s' is not asked",
                    request_id,
                    candidate,
                    signal.arguments[DECISION_MODEL_KEY],
                )
                continue
            name = (
                f"{SIGNAL_TYPE_DECISION_MODEL}:{signal.arguments[DECISION_MODEL_KEY]}"
            )
            verdict = await _decision_signal(signal, context, router, candidate, ctx)
        else:
            name = f"{SIGNAL_TYPE_CUSTOM}:{signal.arguments[SIGNAL_CLASS_KEY]}"
            verdict = _custom_signal(signal, index, context, router, candidate, ctx)
        if verdict.escalate:
            return _decision(candidate, next_tier, name, verdict)
    return None


def _decision(
    from_tier: str, to_tier: str, signal: str, verdict: QualityVerdict
) -> EscalationDecision:
    return EscalationDecision(from_tier, to_tier, signal, verdict.reason, verdict.score)


# ---------------------------------------------------------------- structural checks


def structural(context: QualityContext, *, tools_known: bool = True) -> QualityVerdict:
    """Run the built-in checks in order.

    An empty answer with no tool call; a call to a tool the candidate does not have;
    arguments that fail the tool's input schema; the same tool calls, with identical
    arguments, as the previous assistant round of the same turn. With
    ``tools_known`` False the two tool checks are skipped.
    """
    response = context.response
    calls = response.tool_calls
    if not has_content(response):
        return QualityVerdict.escalate_with(
            "empty response: no text, media or tool call"
        )
    if tools_known:
        by_name = {tool.name: tool for tool in context.tools}
        for call in calls:
            tool = by_name.get(call.name)
            if tool is None:
                return QualityVerdict.escalate_with(
                    f"call to tool '{call.name}' that the candidate does not have"
                )
            error = schema_error(tool, call)
            if error is not None:
                return QualityVerdict.escalate_with(
                    f"arguments for tool '{call.name}' fail its schema: {error}"
                )
    if calls and repeats_previous_round(context.messages, calls):
        return QualityVerdict.escalate_with(
            "tool call repeated with identical arguments in consecutive rounds"
        )
    return QualityVerdict.accept()


def has_content(response: ChatResult) -> bool:
    """True for non-blank text, a media block or a tool call; reasoning alone is not."""
    for block in response.blocks:
        if isinstance(block, TextBlock):
            if block.text.strip():
                return True
        elif isinstance(block, ToolCallBlock | MediaBlock):
            return True
    return False


def is_tool_only_round(response: ChatResult) -> bool:
    """True when the round has tool calls and neither non-blank text nor media."""
    has_tool_call = False
    for block in response.blocks:
        if isinstance(block, ToolCallBlock):
            has_tool_call = True
        elif isinstance(block, MediaBlock) or (
            isinstance(block, TextBlock) and block.text.strip()
        ):
            return False
    return has_tool_call


def effective_messages(
    chat_model: "BaseChatModelSetup | None",
    messages: Sequence[ChatMessage],
    prompt_args: Mapping[str, Any] | None,
) -> list[ChatMessage]:
    """The messages as the candidate received them, its bound prompt rendered.

    A Java-declared candidate renders its prompt on the Java side, and a setup whose
    rendering fails is judged on the raw conversation.
    """
    if chat_model is None or isinstance(chat_model, JavaChatModelSetup):
        return list(messages)
    try:
        return list(chat_model.prepare_request_messages(messages, prompt_args))
    except (CancelledError, InterruptedError):
        raise
    except Exception:
        _logger.debug(
            "Could not render the candidate's prompt for the quality checks",
            exc_info=True,
        )
        return list(messages)


def schema_error(tool: Any, call: ToolCallBlock) -> str | None:
    """The first validation error of the call's arguments, or None."""
    metadata = getattr(tool, "metadata", None)
    schema = None if metadata is None else metadata.args_schema
    if not schema:
        return None
    try:
        validator = Draft202012Validator(schema)
        errors = sorted(
            f"{'/'.join(str(p) for p in error.absolute_path) or '$'}: {error.message}"
            for error in validator.iter_errors(call.input or {})
        )
    except (CancelledError, InterruptedError):
        raise
    except Exception:
        # A schema the validator cannot read is not the candidate's fault.
        _logger.debug(
            "Skipping argument validation for tool %s", call.name, exc_info=True
        )
        return None
    return errors[0] if errors else None


def repeats_previous_round(
    messages: Sequence[ChatMessage], calls: Sequence[ToolCallBlock]
) -> bool:
    """True when the previous assistant message of the same turn made these calls.

    A user message ends the turn: a call the user asked for again is not a loop.
    """
    for message in reversed(messages):
        if message.role == MessageRole.USER:
            return False
        if message.role != MessageRole.ASSISTANT:
            continue
        previous = message.tool_calls
        if not previous:
            return False
        return _call_set(previous) == _call_set(calls)
    return False


def _call_text(call: ToolCallBlock) -> str:
    try:
        arguments = json.dumps(call.input, sort_keys=True, separators=(",", ":"))
    except (TypeError, ValueError):
        arguments = str(call.input)
    return f"{call.name}({arguments})"


def _call_set(calls: Sequence[ToolCallBlock]) -> set[str]:
    return {_call_text(call) for call in calls}


def _safe_tools(chat_model: "BaseChatModelSetup") -> list[Any]:
    try:
        return list(chat_model._get_tools())
    except (CancelledError, InterruptedError):
        raise
    except Exception:
        _logger.debug(
            "Could not read the candidate's tools for structural checks", exc_info=True
        )
        return []


# ---------------------------------------------------------------- decision-model signal


async def _decision_signal(
    signal: EscalationSignal,
    context: QualityContext,
    router: str,
    candidate: str,
    ctx: RunnerContext,
) -> QualityVerdict:
    decision_model = signal.arguments[DECISION_MODEL_KEY]
    try:
        setup = ctx.get_resource(decision_model, ResourceType.DECISION_MODEL)
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        msg = (
            f"Escalation signal decision model '{decision_model}' could not be "
            f"resolved: {_error_text(error)}"
        )
        raise SignalFailure(msg) from error
    instructions = signal.arguments.get(INSTRUCTIONS_KEY) or DEFAULT_INSTRUCTIONS
    request = DecisionRequest(
        input=render_for_verifier(context),
        questions={QUESTION_KEY: PredicateQuestion(instructions=instructions)},
    )
    result = await decide_with_retries(
        ctx,
        decision_model,
        setup,
        request,
        durable_id=f"escalate:{router}:{candidate}",
        record_retry_metrics=False,
        request_id=context.request_id,
    )
    # Retries count against the routed request, as a routing strategy's do.
    if result.retry_count > 0:
        chat_retry_stats.accumulate(
            ctx.sensory_memory,
            context.request_id,
            result.retry_count,
            result.total_wait_ms,
        )
        chat_retry_stats.record_metrics(
            ctx, decision_model, result.retry_count, result.total_wait_ms
        )
    if result.error is not None:
        msg = (
            f"Escalation signal decision model '{decision_model}' failed: "
            f"{result.error}"
        )
        raise SignalFailure(msg)
    answer = result.response.answers.get(QUESTION_KEY)
    if not isinstance(answer, PredicateAnswer):
        # A refusal or an unexpected answer type cannot judge the round.
        _logger.debug(
            "Decision model %s gave no predicate answer; accepting the round",
            decision_model,
        )
        return QualityVerdict.accept()
    probability = answer.probability_true
    bound = signal.arguments[MIN_PROBABILITY_KEY]
    if probability < bound:
        return QualityVerdict.escalate_with(
            f"decision model '{decision_model}' rated the answer {probability:.3f}, "
            f"below min_probability {bound}",
            probability,
        )
    return QualityVerdict(escalate=False, score=probability)


def _message_content(message: ChatMessage) -> list[str]:
    content = []
    for block in message.blocks:
        if isinstance(block, TextBlock):
            if block.text:
                content.append(block.text)
        elif isinstance(block, ToolCallBlock):
            described = json.dumps(
                {"call_id": block.call_id, "input": block.input, "name": block.name},
                sort_keys=True,
            )
            content.append(f"\nTool call {described}\n")
        elif isinstance(block, ToolResultBlock):
            described = json.dumps(
                {"call_id": block.call_id, "is_error": block.is_error}, sort_keys=True
            )
            content.append(f"Tool result {described}:\n")
            content.extend(b.text for b in block.blocks if isinstance(b, TextBlock))
    return content


def render_for_verifier(context: QualityContext) -> str:
    """The verifier's input: the conversation as text, then the answer under judgment.

    When no user message carries text, the prompt arguments are listed so the
    verifier still sees the task. Media in the answer is named, not forwarded.
    """
    parts = ["REQUEST:\n"]
    request_has_text = any(
        m.role == MessageRole.USER and m.text.strip() for m in context.messages
    )
    first = True
    for message in context.messages:
        content = _message_content(message)
        if not content:
            continue
        parts.append(("" if first else "\n") + f"{message.role.name}: ")
        parts.extend(content)
        first = False
    text = "".join(parts)
    if not request_has_text and context.prompt_args:
        if not text.endswith("\n"):
            text += "\n"
        text += "Request arguments:"
        for key, value in context.prompt_args.items():
            text += f"\n{key}: {value}"
    text += "\n\nANSWER:\n"
    response = context.response
    if response.text and response.text.strip():
        text += response.text
    for block in response.blocks:
        if isinstance(block, MediaBlock):
            label = type(block).__name__
            label = label[: -len("Block")] if label.endswith("Block") else label
            text += f"\n[{label.lower()} attached]"
    for call in response.tool_calls:
        text += f"\nTool call {_call_text(call)}"
    return text


# ---------------------------------------------------------------- custom signal


def _run_signal(
    instance: QualitySignal, context: QualityContext
) -> tuple[QualityVerdict | None, str | None]:
    """The durable body: only the signal's own failure becomes an outcome."""
    try:
        verdict = instance.evaluate(context)
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        return None, _error_text(error)
    if not isinstance(verdict, QualityVerdict):
        return None, "TypeError: QualitySignal must return a QualityVerdict."
    return verdict, None


def instantiate(signal: EscalationSignal) -> QualitySignal:
    """Create the declared class: a map constructor with the args, else no-arg."""
    path = signal.arguments[SIGNAL_CLASS_KEY]
    module, _, name = path.rpartition(".")
    cls = getattr(importlib.import_module(module), name)
    if (
        not isinstance(cls, type)
        or not issubclass(cls, QualitySignal)
        or inspect.isabstract(cls)
    ):
        msg = f"Escalation signal class {path} does not implement QualitySignal."
        raise ValueError(msg)
    args = dict(signal.arguments.get(ARGS_KEY) or {})
    try:
        inspect.signature(cls).bind(args)
    except TypeError:
        return cls()
    return cls(args)


def _custom_signal(
    signal: EscalationSignal,
    index: int,
    context: QualityContext,
    router: str,
    candidate: str,
    ctx: RunnerContext,
) -> QualityVerdict:
    path = signal.arguments[SIGNAL_CLASS_KEY]
    try:
        instance = instantiate(signal)
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        msg = f"Escalation signal {path} could not be created: {_error_text(error)}"
        raise SignalFailure(msg) from error
    verdict, error = ctx.durable_execute(
        _run_signal,
        instance,
        context,
        durable_id=f"escalate:{router}:{candidate}:{index}",
    )
    if verdict is None:
        msg = f"Escalation signal {path} failed: {error or 'no verdict'}"
        raise SignalFailure(msg)
    return verdict
