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
import json
import logging
import re
import time
from collections.abc import Mapping
from concurrent.futures import CancelledError
from dataclasses import dataclass, field, replace
from datetime import timedelta
from enum import Enum
from functools import partial
from typing import TYPE_CHECKING, Any, Callable, Dict, List, Sequence, TypeVar, cast
from uuid import UUID

from pydantic import BaseModel
from pyflink.common.typeinfo import RowTypeInfo

from flink_agentic_streams.api.agents.agent import STRUCTURED_OUTPUT
from flink_agentic_streams.api.agents.types import (
    OutputSchema,
    render_output_schema_text,
)
from flink_agentic_streams.api.chat_message import ChatMessage, ToolCallBlock
from flink_agentic_streams.api.chat_result import ChatResult, TokenUsage
from flink_agentic_streams.api.core_options import (
    AgentExecutionOptions,
)
from flink_agentic_streams.api.events.chat_event import (
    ChatRequestEvent,
    ChatResponseEvent,
)
from flink_agentic_streams.api.events.event import Event
from flink_agentic_streams.api.events.tool_event import (
    ToolRequestEvent,
    ToolResponseEvent,
)
from flink_agentic_streams.api.hooks import (
    CallRejectedError,
    ChatCallArguments,
    ChatCallRequest,
    HookExecutionError,
)
from flink_agentic_streams.api.memory_object import MemoryObject
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.skills import LOAD_SKILL_TOOL
from flink_agentic_streams.api.trace import (
    ExecutionEntityTypes,
    ExecutionProblemCategories,
    ExecutionReporters,
    LLMExecutionMetadataKeys,
)
from flink_agentic_streams.plan.actions import chat_retry_stats
from flink_agentic_streams.plan.actions import react_loop_budget_utils as budget_utils
from flink_agentic_streams.plan.actions._json_to_row import json_to_row
from flink_agentic_streams.plan.actions.action import Action
from flink_agentic_streams.plan.actions.chat_retry_stats import RETRY_STATS_CONTEXT
from flink_agentic_streams.plan.actions.utils import support_async
from flink_agentic_streams.plan.chat.chat_hook_chain import ChatHookChain, _snapshot
from flink_agentic_streams.plan.exceptions import (
    raise_if_framework_fault_or_cancellation,
)
from flink_agentic_streams.plan.function import PythonFunction
from flink_agentic_streams.plan.hooks import _copy_json_arguments
from flink_agentic_streams.plan.resource.java.java_chat_model import (
    JavaChatModelSetup,
)
from flink_agentic_streams.plan.routing import escalation_evaluator
from flink_agentic_streams.plan.routing import executor as routing_executor
from flink_agentic_streams.plan.routing.escalation_evaluator import EscalationDecision
from flink_agentic_streams.plan.routing.executor import (
    CandidateAttemptFailed,
    ModelRoutingExecutionException,
)
from flink_agentic_streams.plan.routing.resolved_route import ResolvedModelRoute
from flink_agentic_streams.plan.routing.resolver import RoutingFailure, resolve

if TYPE_CHECKING:
    from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelSetup
    from flink_agentic_streams.api.metric_group import MetricGroup
    from flink_agentic_streams.api.tools.tool import Tool
    from flink_agentic_streams.plan.chat.chat_tool_resolver import ChatToolResolver

_TOOL_CALL_CONTEXT = "_TOOL_CALL_CONTEXT"
_EFFECTIVE_TOOL_NAMES = "effective_tool_names"
# Plain chat calls use the same ID in Java and Python. Each retry occupies
# its own position in the Action's durable call sequence.
_CHAT_DURABLE_ID = "chat"
_PROMPT_ARGS = "prompt_args"
# Sensory-memory key. Matches the event attribute name.
_USER_CONTEXT = "user_context"
# Not a built-in event type. A carrier of this type runs Event JSON encode and
# decode, including Row reconstruction, for the stored map.
_USER_CONTEXT_CARRIER = "_user_context_memory"
_FINISH_REASON = "finish_reason"
_TRUNCATED_FINISH_REASON = "length"
_CONTENT_FILTERED_FINISH_REASON = "content_filter"
# Leads the schema-carrying call's only message, followed by the answer to convert.
# The schema travels in the request itself, so the instruction says what to do with
# the answer rather than restating the shape.
_FINALIZE_DIRECTIVE = (
    "Convert the response below into the required structured output format."
    " Preserve its meaning and do not add or infer any new information.\n\n"
    "Response:\n"
)

_logger = logging.getLogger(__name__)


class _InvocationFailure(Exception):
    """Textual provider failure recovered from durable execution."""


class _FailureKind(Enum):
    SCHEMA_RENDER = "schema_render"
    PROVIDER = "provider"
    REJECTED = "rejected"
    HOOK = "hook"


@dataclass
class _ProviderCallStats:
    model: str | None
    usage: TokenUsage | None


@dataclass
class _PendingFinalization:
    """Only the data needed across the two durable calls, never a live setup."""

    # Only post-hooks need the application messages after conversion.
    messages: Sequence[ChatMessage] | None = None
    model_name: str | None = None
    model_params: dict[str, Any] = field(default_factory=dict)


@dataclass
class _InvocationOutcome:
    """A durable call's business result and independent provider consumption."""

    response: ChatResult | None = None
    error: str | None = None
    failure_kind: _FailureKind | None = None
    rendered_messages: Sequence[ChatMessage] | None = None
    pending_finalization: _PendingFinalization | None = None
    provider_call_stats: _ProviderCallStats | None = None

    def record(self, response: ChatResult) -> None:
        self.response = response
        if isinstance(response, ChatResult):
            self.provider_call_stats = _ProviderCallStats(
                response.model, response.usage
            )

    def failed(self, error: Exception) -> "_InvocationOutcome":
        raise_if_framework_fault_or_cancellation(error)
        self.response = None
        self.pending_finalization = None
        if isinstance(error, CallRejectedError | HookExecutionError):
            self.failure_kind = (
                _FailureKind.REJECTED
                if isinstance(error, CallRejectedError)
                else _FailureKind.HOOK
            )
            self.error = str(error)
            cause = error.__cause__
            seen = {id(error)}
            while cause is not None and id(cause) not in seen:
                seen.add(id(cause))
                self.error += f" [caused by: {type(cause).__name__}: {cause}]"
                cause = cause.__cause__
        else:
            self.failure_kind = _FailureKind.PROVIDER
            self.error = _error_text(error)
        return self


@dataclass
class _PreHookOutcome:
    """Journal the hook decision without retaining tools or the output schema."""

    rendered_messages: Sequence[ChatMessage] | None = None
    model_name: str | None = None
    tool_names: list[str] = field(default_factory=list)
    messages: Sequence[ChatMessage] = ()
    model_params: dict[str, Any] = field(default_factory=dict)
    completed: _InvocationOutcome | None = None


def _account_usage(
    ctx: RunnerContext, request_id: UUID, outcome: _InvocationOutcome
) -> None:
    if outcome.provider_call_stats is not None:
        budget_utils.update_token_usage(
            ctx.sensory_memory, request_id, outcome.provider_call_stats.usage
        )


def _record_usage(
    chat_model: "BaseChatModelSetup",
    stats: _ProviderCallStats | None,
    request_metric_group: "MetricGroup | None",
    llm_metadata: dict,
) -> dict:
    tokens = stats.usage if stats else None
    prompt_tokens = tokens.prompt_tokens if tokens else None
    completion_tokens = tokens.completion_tokens if tokens else None
    usage = {
        name: value
        for name, value in (
            ("promptTokens", prompt_tokens),
            ("completionTokens", completion_tokens),
        )
        if value is not None
    }
    metadata = dict(llm_metadata)
    if usage:
        metadata[LLMExecutionMetadataKeys.USAGE] = usage
    model_name = stats.model if stats else None
    if (
        request_metric_group is not None
        and model_name is not None
        and prompt_tokens is not None
        and completion_tokens is not None
    ):
        chat_model._record_token_metrics(
            model_name,
            prompt_tokens,
            completion_tokens,
            request_metric_group,
        )
    return metadata


def _require_invocation_response(outcome: _InvocationOutcome) -> ChatResult:
    if outcome.failure_kind == _FailureKind.REJECTED:
        raise CallRejectedError(outcome.error)
    if outcome.failure_kind == _FailureKind.HOOK:
        raise HookExecutionError(outcome.error)
    if outcome.error is not None:
        raise _InvocationFailure(outcome.error)
    response = outcome.response
    if response is None:
        error_message = "ChatModel returned a null response."
        raise _InvocationFailure(error_message)
    if not isinstance(response, ChatResult):
        msg = "Chat model provider must return ChatResult; this provider has not been migrated."
        raise TypeError(msg)
    return response


def _schema_instruction(schema: OutputSchema, *, native: bool) -> str:
    rendered = render_output_schema_text(schema)
    prefix = (
        "The final response must include the information for every required field of"
        " the following schema. Schema: "
        if native
        else "The final response should be json format, and match the schema "
    )
    return prefix + rendered


def _error_text(error: Exception) -> str:
    return (
        str(error)
        if isinstance(error, _InvocationFailure)
        else f"{type(error).__name__}: {error}"
    )


def _model_params(
    model_name: str | None, model_params: Mapping[str, Any]
) -> dict[str, Any]:
    try:
        params = _copy_json_arguments(dict(model_params))
    except ValueError as error:
        msg = "Chat hooks require JSON model parameters"
        raise HookExecutionError(msg) from error
    if model_name is not None:
        params["model"] = model_name
    return params


def _run_pre_hooks(
    model: str,
    setup: "BaseChatModelSetup",
    hooks: ChatHookChain,
    messages: Sequence[ChatMessage],
    prompt_args: Dict | None,
    schema: OutputSchema | None,
    *,
    gated: bool,
    closing: bool,
) -> _PreHookOutcome:
    pre = _PreHookOutcome()
    try:
        rendered = setup.render_prompt(messages, prompt_args)
        if gated:
            pre.rendered_messages = rendered
        names = [] if closing else setup.get_tool_names()
        initial = ChatCallArguments(rendered, model_name=setup.model, tool_names=names)
        context = hooks.run_pre(
            ChatCallRequest(model, initial, schema, tools_allowed=not closing)
        )
        args = context.request.arguments
        pre.model_name = args.model_name
        pre.tool_names = list(args.tool_names)
        params = _model_params(None, args.model_params)
        cached = context.result
        if cached is not None:
            pre.completed = _InvocationOutcome(
                response=hooks.run_post(context.request, cached)
            )
        else:
            pre.messages = args.messages
            pre.model_params = params
    except Exception as error:
        pre.completed = _InvocationOutcome().failed(error)
    return pre


def _prepare_chat(
    ctx: RunnerContext,
    model: str,
    setup: "BaseChatModelSetup",
    hooks: ChatHookChain,
    pre: _PreHookOutcome,
    schema: OutputSchema | None,
    *,
    gated: bool,
    closing: bool,
) -> Callable[[], _InvocationOutcome]:
    try:
        resolver = ctx.get_chat_tool_resolver()
        resolver.validate_additions(
            [] if closing else setup.get_tool_names(), pre.tool_names
        )
        tools = resolver.prepare(setup, pre.tool_names)
    except Exception as error:
        # Tool initialization failures follow the ordinary candidate retry policy.
        failure = _InvocationOutcome().failed(error)
        return lambda: failure

    def invoke() -> _InvocationOutcome:
        outcome = _InvocationOutcome()
        try:
            args = ChatCallArguments(
                pre.messages,
                model_name=pre.model_name,
                tool_names=pre.tool_names,
                model_params=pre.model_params,
            )
            request = ChatCallRequest(model, args, schema, tools_allowed=not closing)
            _call_provider(
                outcome,
                setup,
                hooks,
                resolver,
                tools,
                request,
                gated=gated,
                closing=closing,
            )
        except Exception as error:
            return outcome.failed(error)
        return outcome

    return invoke


def _call_provider(
    outcome: _InvocationOutcome,
    setup: "BaseChatModelSetup",
    hooks: ChatHookChain,
    tool_resolver: "ChatToolResolver",
    tools: list["Tool"],
    request: ChatCallRequest,
    *,
    gated: bool,
    closing: bool,
) -> None:
    args = request.arguments
    schema = request.output_schema
    selected = list(args.tool_names)
    params = _model_params(args.model_name, args.model_params)
    native = (
        schema is not None
        and setup.will_apply_native_structured_output_with_params(schema, params)
    )
    instruction = None
    if schema is not None:
        try:
            instruction = _schema_instruction(schema, native=native)
        except (TypeError, ValueError) as error:
            outcome.error = _error_text(error)
            outcome.failure_kind = _FailureKind.SCHEMA_RENDER
            return
    if hooks.post:
        request = _snapshot(request)
    prepared = list(args.messages)
    foreign = isinstance(setup, JavaChatModelSetup)
    if not foreign:
        prepared = setup.inject_framework_instructions(
            prepared, instruction, include_skills=LOAD_SKILL_TOOL in selected
        )
    if closing:
        prepared = _closing_messages(prepared)
    if foreign:
        response = setup.chat_with_tool_names(
            prepared, selected, params, instruction, tool_resolver.java_adapter
        )
    else:
        response = setup.chat(
            prepared,
            prompt_args=None,
            tools=tools,
            output_schema=schema if closing and native else None,
            **params,
        )
    outcome.record(response)
    if not isinstance(response, ChatResult):
        return
    if native and not closing and _is_final_answer(response, gated=gated):
        effective = request.arguments
        outcome.pending_finalization = _PendingFinalization(
            effective.messages if hooks.post else None,
            effective.model_name,
            dict(effective.model_params),
        )
    else:
        outcome.response = hooks.run_post(request, response)


def _is_final_answer(response: ChatResult, *, gated: bool) -> bool:
    return not response.tool_calls and (
        not gated or escalation_evaluator.has_content(response)
    )


def _invoke_finalization(
    setup: "BaseChatModelSetup",
    messages: List[ChatMessage],
    output_schema: OutputSchema,
    model: str,
    hooks: ChatHookChain,
    pending: _PendingFinalization,
    tool_names: list[str] | None,
) -> _InvocationOutcome:
    outcome = _InvocationOutcome()
    try:
        request = None
        if pending.messages is not None:
            args = ChatCallArguments(
                pending.messages,
                model_name=pending.model_name,
                model_params=pending.model_params,
                tool_names=tool_names or (),
            )
            request = ChatCallRequest(model, args, output_schema)
        params = _model_params(pending.model_name, pending.model_params)
        response = setup.chat(
            messages, prompt_args=None, tools=[], output_schema=output_schema, **params
        )
        outcome.record(response)
        if request and isinstance(response, ChatResult):
            outcome.response = hooks.run_post(request, response)
    except Exception as error:
        return outcome.failed(error)
    return outcome


_T = TypeVar("_T")


async def _durable_invoke(
    ctx: RunnerContext,
    func: Callable[..., _T],
    *args: Any,
    chat_async: bool,
    **kwargs: Any,
) -> _T:
    if chat_async:
        return await ctx.durable_execute_async(func, *args, **kwargs)
    return ctx.durable_execute(func, *args, **kwargs)


def _send_failure(
    request_id: UUID,
    error: Exception,
    ctx: RunnerContext,
    user_context: dict[str, Any] | None = None,
) -> None:
    stats = chat_retry_stats.get(ctx.sensory_memory, request_id)
    _clear_request_context(ctx.sensory_memory, request_id)
    ctx.send_event(
        ChatResponseEvent.failed(
            request_id,
            _error_text(error),
            stats["total_retry_count"],
            stats["total_retry_wait_ms"],
            user_context=user_context,
        )
    )


def _handle_hard_limit_exceeded(
    request_id: UUID,
    reason: str | None,
    ctx: RunnerContext,
    user_context: dict[str, Any] | None,
) -> bool:
    if reason is None or budget_utils.is_soft_limit(ctx.sensory_memory, request_id):
        return False
    _send_failure(request_id, RuntimeError(reason), ctx, user_context)
    return True


def _closing_messages(messages: Sequence[ChatMessage]) -> List[ChatMessage]:
    instruction = "Give your final answer now using the information already available. Do not call tools."
    return [*messages, ChatMessage.user(instruction)]


def _clear_request_context(memory: MemoryObject, request_id: UUID) -> None:
    for key in (
        _TOOL_CALL_CONTEXT,
        RETRY_STATS_CONTEXT,
        budget_utils.LOOP_BUDGET_CONTEXT,
    ):
        context = dict(memory.get(key) or {})
        if context.pop(str(request_id), None) is not None:
            memory.set(key, context)
    routing_executor.clear_routing_metadata(memory, request_id)


# ============================================================================
# Helper Functions for Tool Call Context Management
# ============================================================================
def _serialize_messages(messages: List[ChatMessage]) -> List[Dict]:
    """Materialize chat messages into JSON-safe dicts for checkpoint-stable memory."""
    return [message.model_dump(mode="json") for message in messages]


def _deserialize_messages(messages: List[Dict]) -> List[ChatMessage]:
    """Reconstruct chat messages from their stored JSON-safe dict form."""
    return [ChatMessage.model_validate(message) for message in messages]


def _serialize_user_context(user_context: dict[str, Any]) -> dict[str, Any]:
    """Encode ``user_context`` with the JSON rules used for Event attributes.

    Sensory memory accepts only checkpoint-stable values. An Event attribute
    also accepts UUIDs, datetimes, Pydantic models, tuples, and ``Row``, so the
    value written here is that Event JSON form.
    """
    encoded = json.loads(
        Event(
            type=_USER_CONTEXT_CARRIER,
            attributes={_USER_CONTEXT: user_context},
        ).model_dump_json()
    )["attributes"][_USER_CONTEXT]
    if not isinstance(encoded, dict):
        msg = "user_context must serialize to a JSON object"
        raise TypeError(msg)
    return encoded


def _deserialize_user_context(stored: dict[str, Any]) -> dict[str, Any]:
    """Restore stored ``user_context`` the way ``Event.from_json`` decodes it."""
    restored = Event.from_json(
        json.dumps(
            {
                "type": _USER_CONTEXT_CARRIER,
                "attributes": {_USER_CONTEXT: stored},
            }
        )
    ).attributes[_USER_CONTEXT]
    if not isinstance(restored, dict):
        msg = "user_context must deserialize to a dict"
        raise TypeError(msg)
    return restored


def _save_tool_request_event_context(
    sensory_memory: MemoryObject,
    tool_request_event_id: UUID,
    messages: List[ChatMessage],
    initial_request_id: UUID,
    model: str,
    prompt_args: Dict | None,
    output_schema: OutputSchema | None,
    user_context: dict[str, Any] | None = None,
    effective_tool_names: list[str] | None = None,
) -> None:
    """Save the context for a specific tool request event."""
    stored = dict(sensory_memory.get(_TOOL_CALL_CONTEXT) or {})
    entry = {
        "tool_request_id": str(tool_request_event_id),
        "messages": _serialize_messages(messages),
        "model": model,
        _PROMPT_ARGS: prompt_args if prompt_args is not None else {},
        "output_schema": output_schema.model_dump()
        if output_schema is not None
        else None,
    }
    if effective_tool_names is not None:
        entry[_EFFECTIVE_TOOL_NAMES] = effective_tool_names
    if user_context is not None:
        entry[_USER_CONTEXT] = _serialize_user_context(user_context)
    stored[str(initial_request_id)] = entry
    sensory_memory.set(_TOOL_CALL_CONTEXT, stored)


def _effective_tool_names(
    memory: MemoryObject, event: ToolRequestEvent
) -> list[str] | None:
    """Only the pending event may use this chat round's effective tools."""
    contexts = memory.get(_TOOL_CALL_CONTEXT) or {}
    entry = contexts.get(str(event.chat_request_id))
    if not entry or _EFFECTIVE_TOOL_NAMES not in entry:
        return None
    if entry["tool_request_id"] != str(event.id) or entry["model"] != event.model:
        return []
    return entry[_EFFECTIVE_TOOL_NAMES]


def _get_tool_request_event_context(
    sensory_memory: MemoryObject,
    request_id: UUID,
    initial_request_id: UUID,
    results: List[ChatMessage],
) -> Dict | None:
    """Consume only the pending round of the responding chat."""
    contexts = dict(sensory_memory.get(_TOOL_CALL_CONTEXT) or {})
    key = str(initial_request_id)
    context = contexts.get(key)
    if (
        context is None
        or context.get("tool_request_id") != str(request_id)
        or context.get("messages") is None
    ):
        return None
    history = [*context["messages"], *_serialize_messages(results)]
    contexts[key] = {"messages": history}
    sensory_memory.set(_TOOL_CALL_CONTEXT, contexts)
    restored = {**context, "messages": _deserialize_messages(history)}
    output_schema = restored["output_schema"]
    restored["output_schema"] = (
        OutputSchema.model_validate(output_schema)
        if output_schema is not None
        else None
    )
    if _USER_CONTEXT in restored:
        restored[_USER_CONTEXT] = _deserialize_user_context(restored[_USER_CONTEXT])
    return restored


def _inject_bash_tool_args(
    tool_calls: Sequence[ToolCallBlock],
    chat_model: "BaseChatModelSetup",
) -> List[ToolCallBlock]:
    """Inject framework-controlled args (allowed_commands, allowed_script_dirs)
    into bash tool calls so they remain hidden from the LLM.
    """
    from flink_agentic_streams.plan.tools.bash.bash_tool import BashTool

    script_dirs = list(chat_model.allowed_script_dirs)
    if chat_model.resource_context is not None and chat_model.skills:
        script_dirs.extend(
            chat_model.resource_context.get_skill_dirs(*chat_model.skills)
        )

    result = []
    for tool_call in tool_calls:
        if tool_call.name != BashTool.TOOL_NAME:
            result.append(tool_call)
            continue
        args = dict(tool_call.input)
        args["allowed_commands"] = list(chat_model.allowed_commands)
        args["allowed_script_dirs"] = script_dirs
        result.append(
            ToolCallBlock(
                call_id=tool_call.call_id,
                name=tool_call.name,
                input=args,
                metadata=tool_call.metadata,
            )
        )
    return result


def _handle_tool_calls(
    response: ChatResult,
    initial_request_id: UUID,
    model: str,
    chat_model: "BaseChatModelSetup",
    messages: List[ChatMessage],
    prompt_args: Dict | None,
    output_schema: OutputSchema | None,
    ctx: RunnerContext,
    user_context: dict[str, Any] | None = None,
    effective_tool_names: list[str] | None = None,
) -> None:
    """Handle tool calls in chat response."""
    tool_request_event = ToolRequestEvent(
        model=model,
        tool_calls=_inject_bash_tool_args(response.tool_calls, chat_model),
        chat_request_id=initial_request_id,
    )

    # save tool request event context
    _save_tool_request_event_context(
        ctx.sensory_memory,
        tool_request_event.id,
        [*messages, response.message],
        initial_request_id,
        model,
        prompt_args,
        output_schema,
        user_context,
        effective_tool_names,
    )

    ctx.send_event(tool_request_event)


def _generate_structured_output(
    response: ChatResult, output_schema: OutputSchema
) -> Any:
    """Deserialize output to expected output schema."""
    output_schema = output_schema.output_schema
    text = _clean_llm_response(response.text)
    if isinstance(output_schema, RowTypeInfo):
        return json_to_row(text, output_schema)
    output = json.loads(text)
    if isinstance(output_schema, type) and issubclass(output_schema, BaseModel):
        output = output_schema.model_validate(output)
    return output


def _reject_incomplete_response(response: ChatResult) -> None:
    """Reject a response the provider did not finish emitting.

    Evaluated once per chat response, before it is dispatched as text,
    structured output, or tool calls.

    Args:
        response: The chat response whose ``finish_reason`` is inspected. Any
            other reason, and an absent one, are accepted.

    Raises:
        ValueError: If the finish reason reports the response as cut off by the
            token budget or withheld by content filtering.
    """
    finish_reason = response.finish_reason
    if finish_reason == _TRUNCATED_FINISH_REASON:
        error_message = (
            f"ChatModel response is truncated (finish_reason={finish_reason!r}): "
            "it exhausted the completion token budget before the model finished, "
            "so the content is incomplete. Raise the model's max output tokens, "
            "or ask for a smaller output."
        )
        raise ValueError(error_message)
    if finish_reason == _CONTENT_FILTERED_FINISH_REASON:
        error_message = (
            "ChatModel response was withheld by the provider's content filter "
            f"(finish_reason={finish_reason!r}), so the content is incomplete. "
            "Adjust the prompt or the provider's content filtering configuration."
        )
        raise ValueError(error_message)


def _generate_structured_output_with_report(
    ctx: RunnerContext, response: ChatResult, output_schema: OutputSchema
) -> Any:
    execution_id = ExecutionReporters.started(
        ctx, ExecutionEntityTypes.PARSER, STRUCTURED_OUTPUT
    )
    try:
        structured_response = _generate_structured_output(response, output_schema)
    except Exception as e:
        ExecutionReporters.failed(
            ctx,
            execution_id,
            ExecutionEntityTypes.PARSER,
            STRUCTURED_OUTPUT,
            {},
            e,
            ExecutionProblemCategories.MODEL_OUTPUT_PARSE_ERROR,
        )
        raise
    else:
        ExecutionReporters.succeeded(
            ctx, execution_id, ExecutionEntityTypes.PARSER, STRUCTURED_OUTPUT
        )
        return structured_response


def _clean_llm_response(raw_response: str) -> str:
    trimmed = raw_response.strip()
    if trimmed.startswith("```"):
        return re.sub(r"(?s)^```(?:json)?\s*(.*?)\s*```$", r"\1", trimmed)
    return trimmed


def _accept_model_response(
    ctx: RunnerContext,
    execution_id: str,
    chat_model: "BaseChatModelSetup",
    model: str,
    llm_metadata: Dict,
    outcome: _InvocationOutcome,
    request_metric_group: "MetricGroup | None",
) -> ChatResult:
    """Record actual usage even when post-processing failed."""
    stats = outcome.provider_call_stats
    llm_metadata = _record_usage(chat_model, stats, request_metric_group, llm_metadata)
    try:
        response = _require_invocation_response(outcome)
    except Exception as model_error:
        ExecutionReporters.failed(
            ctx,
            execution_id,
            ExecutionEntityTypes.LLM,
            model,
            llm_metadata,
            model_error,
            ExecutionProblemCategories.MODEL_CALL_FAILED,
        )
        raise
    ExecutionReporters.succeeded(
        ctx, execution_id, ExecutionEntityTypes.LLM, model, llm_metadata
    )
    _reject_incomplete_response(response)
    return response


def _chat_async(ctx: RunnerContext, chat_model: "BaseChatModelSetup") -> bool:
    if isinstance(chat_model, JavaChatModelSetup) and not support_async():
        return False
    return ctx.config.get(AgentExecutionOptions.CHAT_ASYNC)


@dataclass
class _ChatAttemptResult:
    response: ChatResult
    chat_model: "BaseChatModelSetup"
    structured_output: Any
    # Application messages before skill discovery and closing instructions.
    rendered_messages: Sequence[ChatMessage] | None = None
    pending_finalization: _PendingFinalization | None = None
    effective_tool_names: list[str] | None = None


class _ChatAttemptFailed(CandidateAttemptFailed):
    """A candidate exhausted its retry budget or could not be prepared."""


async def _chat_with_retries(
    initial_request_id: UUID,
    model: str,
    messages: List[ChatMessage],
    prompt_args: Dict | None,
    output_schema: OutputSchema | None,
    ctx: RunnerContext,
    durable_id: str = _CHAT_DURABLE_ID,
    *,
    final_turn: bool = False,
    gated: bool = False,
) -> _ChatAttemptResult:
    """Attempt one model without sending a response or request failure event.

    Provider and preparation failures raise ``_ChatAttemptFailed``. Cancellation
    and durable storage failures propagate unchanged to the runtime. With
    ``gated``, the gate applies the schema outside the retry loop so an invalid
    answer can escalate before quality signals run.
    """
    try:
        chat_model = cast(
            "BaseChatModelSetup", ctx.get_resource(model, ResourceType.CHAT_MODEL)
        )
        hooks = ChatHookChain.resolve(ctx, model)
        hooked = bool(hooks.pre or hooks.post)
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        raise _ChatAttemptFailed(error) from error

    # A pre-hook may select a different model or parameters on every attempt.
    apply_native_schema = False
    if output_schema is not None and not hooked:
        try:
            apply_native_schema = chat_model.will_apply_native_structured_output(
                output_schema
            )
        except (CancelledError, InterruptedError):
            raise
        except Exception as error:
            raise _ChatAttemptFailed(error) from error

    request_metric_group = ctx.action_metric_group

    chat_async = _chat_async(ctx, chat_model)

    num_retries = max(0, ctx.config.get(AgentExecutionOptions.MODEL_MAX_RETRIES))
    interval = ctx.config.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL)
    retry_wait_millis = max(0, interval // timedelta(milliseconds=1))

    actual_retry_count = 0
    total_wait_time_ms = 0
    setup_metadata = {LLMExecutionMetadataKeys.MODEL: chat_model.model}
    final_error = None

    def invoke(
        messages: List[ChatMessage], prompt_args: Dict | None
    ) -> _InvocationOutcome:
        outcome = _InvocationOutcome()
        try:
            # Keep provider-only instructions out of the prompt seen by the gate.
            pre_render = gated or final_turn
            rendered = (
                list(chat_model.render_prompt(messages, prompt_args))
                if pre_render
                else messages
            )
            instruction = None
            if output_schema is not None:
                try:
                    instruction = _schema_instruction(
                        output_schema, native=apply_native_schema
                    )
                except (TypeError, ValueError) as error:
                    return _InvocationOutcome(
                        error=_error_text(error),
                        failure_kind=_FailureKind.SCHEMA_RENDER,
                    )

            options: dict[str, Any] = {}
            if instruction is not None:
                options["schema_instruction"] = instruction
            request = list(rendered) if gated else rendered
            if final_turn:
                request = [
                    *rendered,
                    ChatMessage.user(
                        "Give your final answer now using the information already "
                        "available. Do not call tools."
                    ),
                ]
                options.update(
                    tools=[],
                    output_schema=output_schema if apply_native_schema else None,
                )
            outcome.record(
                chat_model.chat(
                    request, prompt_args=None if pre_render else prompt_args, **options
                )
            )
            if gated:
                outcome.rendered_messages = rendered
        except Exception as error:
            return outcome.failed(error)
        return outcome

    def retry_after(attempt: int, error: Exception) -> bool:
        """Account for a failed attempt; False once the retry budget is spent."""
        nonlocal actual_retry_count, total_wait_time_ms, final_error
        raise_if_framework_fault_or_cancellation(error)
        if attempt == num_retries or isinstance(
            error, CallRejectedError | HookExecutionError
        ):
            _logger.debug(
                "Chat request %s failed (%d input messages).",
                initial_request_id,
                len(messages),
            )
            final_error = error
            return False
        actual_retry_count = attempt + 1
        wait_millis = retry_wait_millis * (1 << attempt)
        _logger.warning(
            f"Chat request {initial_request_id} failed with error: {error}, "
            f"retrying {actual_retry_count} / {num_retries}, "
            f"waiting {wait_millis} ms."
        )
        if wait_millis > 0:
            time.sleep(wait_millis / 1000)
            total_wait_time_ms += wait_millis
        return True

    call_id = f"{durable_id}:final" if final_turn else durable_id
    try:
        for attempt in range(num_retries + 1):
            pre = None
            if hooked:
                pre = await _durable_invoke(
                    ctx,
                    _run_pre_hooks,
                    model,
                    chat_model,
                    hooks,
                    messages,
                    prompt_args,
                    output_schema,
                    gated=gated,
                    closing=final_turn,
                    chat_async=chat_async,
                    durable_id=f"{call_id}:pre",
                )
            llm_metadata = setup_metadata
            if pre is not None and pre.model_name is not None:
                llm_metadata = {LLMExecutionMetadataKeys.MODEL: pre.model_name}
            execution_id = ExecutionReporters.started(
                ctx, ExecutionEntityTypes.LLM, model, llm_metadata
            )
            if pre is None:
                outcome = await _durable_invoke(
                    ctx,
                    invoke,
                    messages,
                    prompt_args=prompt_args,
                    chat_async=chat_async,
                    durable_id=call_id,
                )
            elif pre.completed is not None:
                outcome = pre.completed
            else:
                prepare = partial(
                    _prepare_chat,
                    ctx,
                    model,
                    chat_model,
                    hooks,
                    pre,
                    output_schema,
                    gated=gated,
                    closing=final_turn,
                )
                if chat_async:
                    outcome = await ctx.durable_chat_async(call_id, prepare)
                else:
                    outcome = ctx.durable_execute(
                        lambda prepare=prepare: prepare()(), durable_id=call_id
                    )
            if outcome.failure_kind == _FailureKind.SCHEMA_RENDER:
                error = _InvocationFailure(outcome.error)
                ExecutionReporters.failed(
                    ctx,
                    execution_id,
                    ExecutionEntityTypes.LLM,
                    model,
                    llm_metadata,
                    error,
                    ExecutionProblemCategories.MODEL_CALL_FAILED,
                )
                raise ModelRoutingExecutionException([model], [error])
            _account_usage(ctx, initial_request_id, outcome)
            try:
                response = _accept_model_response(
                    ctx,
                    execution_id,
                    chat_model,
                    model,
                    llm_metadata,
                    outcome,
                    request_metric_group,
                )
            except Exception as error:
                if retry_after(attempt, error):
                    continue
                break
            result = _ChatAttemptResult(
                response,
                chat_model,
                None,
                rendered_messages=pre.rendered_messages
                if pre
                else outcome.rendered_messages,
                pending_finalization=(
                    _PendingFinalization()
                    if apply_native_schema
                    and not final_turn
                    and _is_final_answer(response, gated=gated)
                    else outcome.pending_finalization
                ),
                effective_tool_names=pre.tool_names if pre else None,
            )
            if output_schema is not None and not response.tool_calls and not gated:
                try:
                    result = await _apply_output_schema(
                        initial_request_id,
                        model,
                        result,
                        output_schema,
                        durable_id,
                        ctx,
                    )
                except _OutputSchemaRejected as rejected:
                    if retry_after(attempt, rejected.cause):
                        continue
                except HookExecutionError as error:
                    retry_after(attempt, error)
            break
    finally:
        chat_retry_stats.record_metrics(
            ctx, model, actual_retry_count, total_wait_time_ms
        )

    if actual_retry_count > 0:
        chat_retry_stats.accumulate(
            ctx.sensory_memory,
            initial_request_id,
            actual_retry_count,
            total_wait_time_ms,
        )

    if final_error is not None:
        raise _ChatAttemptFailed(final_error) from final_error

    return result


def _discarded_tokens(response: ChatResult | None) -> int:
    """Prompt plus completion tokens of a discarded attempt, 0 when unreported."""
    usage = None if response is None else response.usage
    if usage is None:
        return 0
    return (usage.prompt_tokens or 0) + (usage.completion_tokens or 0)


class _OutputSchemaRejected(Exception):
    """A gated answer could not be shaped into the output schema."""

    def __init__(self, cause: Exception, finalized: ChatResult | None) -> None:
        super().__init__(str(cause))
        self.cause = cause
        self.finalized = finalized


async def _apply_output_schema(
    initial_request_id: UUID,
    model: str,
    result: _ChatAttemptResult,
    output_schema: OutputSchema,
    durable_id: str,
    ctx: RunnerContext,
) -> _ChatAttemptResult:
    """Apply the output schema before judging a gated answer.

    A native schema takes one finalizing call without tools, as an ungated attempt
    does; a closing turn already carried the schema. Raises
    ``_OutputSchemaRejected`` when the answer cannot be shaped.
    """
    response = result.response
    finalized = None
    pending = result.pending_finalization
    if pending is not None:
        chat_model = result.chat_model
        llm_metadata = {
            LLMExecutionMetadataKeys.MODEL: pending.model_name or chat_model.model
        }
        execution_id = ExecutionReporters.started(
            ctx, ExecutionEntityTypes.LLM, model, llm_metadata
        )
        hooks = (
            ChatHookChain.resolve(ctx, model)
            if pending.messages is not None
            else ChatHookChain()
        )
        outcome = await _durable_invoke(
            ctx,
            _invoke_finalization,
            chat_model,
            [ChatMessage.user(_FINALIZE_DIRECTIVE + response.text)],
            output_schema,
            model,
            hooks,
            pending,
            result.effective_tool_names,
            chat_async=_chat_async(ctx, chat_model),
            durable_id=f"{durable_id}:final",
        )
        _account_usage(ctx, initial_request_id, outcome)
        try:
            finalized = _accept_model_response(
                ctx,
                execution_id,
                chat_model,
                model,
                llm_metadata,
                outcome,
                ctx.action_metric_group,
            )
        except HookExecutionError:
            raise
        except Exception as error:
            raise_if_framework_fault_or_cancellation(error)
            raise _OutputSchemaRejected(error, outcome.response) from error
        response = finalized
    if response.tool_calls:
        return replace(result, response=response, pending_finalization=None)
    try:
        structured = _generate_structured_output_with_report(
            ctx, response, output_schema
        )
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        raise _OutputSchemaRejected(error, finalized) from error
    return replace(
        result,
        response=response,
        structured_output=structured,
        pending_finalization=None,
    )


async def chat(
    initial_request_id: UUID,
    model: str,
    messages: List[ChatMessage],
    prompt_args: Dict | None,
    output_schema: OutputSchema | None,
    ctx: RunnerContext,
    *,
    user_context: dict[str, Any] | None = None,
) -> None:
    """Chat with llm.

    If there is no tool call generated, we return the chat response event directly,
    otherwise, we generate tool request event according to the tool calls in chat model
    response, and save the request and response messages in tool call context.

    When ``output_schema`` is set and the chat model reports that it travels through
    the provider's native structured output, the final answer is followed by one more
    call without tools that carries the schema, and that call's response is parsed.
    The extra call belongs to the same attempt, so its failures, and a failure to
    parse its response, consume the same retry budget.
    """
    reason = budget_utils.try_start_turn(ctx, initial_request_id)
    if _handle_hard_limit_exceeded(initial_request_id, reason, ctx, user_context):
        return
    try:
        selection = await resolve(initial_request_id, model, messages, prompt_args, ctx)
    except RoutingFailure as failure:
        _send_failure(
            initial_request_id, _InvocationFailure(str(failure)), ctx, user_context
        )
        return
    await _chat_resolved(
        initial_request_id,
        selection,
        messages,
        prompt_args,
        output_schema,
        ctx,
        user_context=user_context,
        budget_reason=reason,
    )


class _InvalidClosingResponse(Exception):
    """A closing response requested tools despite finalization."""


async def _chat_resolved(
    initial_request_id: UUID,
    selection: ResolvedModelRoute,
    messages: List[ChatMessage],
    prompt_args: Dict | None,
    output_schema: OutputSchema | None,
    ctx: RunnerContext,
    *,
    user_context: dict[str, Any] | None = None,
    budget_reason: str | None = None,
) -> None:
    """Execute an initial selection or an already concrete tool follow-up."""
    final_turn = budget_reason is not None

    async def attempt(
        candidate: str, durable_id: str, *, gated: bool
    ) -> _ChatAttemptResult:
        result = await _chat_with_retries(
            initial_request_id,
            candidate,
            messages,
            prompt_args,
            output_schema,
            ctx,
            durable_id=durable_id,
            final_turn=final_turn,
            gated=gated,
        )

        if budget_reason is not None and result.response.tool_calls:
            msg = f"Soft finalization returned tool calls (budget reason: {budget_reason})"
            raise _InvalidClosingResponse(msg)
        return result

    async def judge(
        candidate: str, result: _ChatAttemptResult, next_tier: str
    ) -> tuple[EscalationDecision | None, _ChatAttemptResult, int]:
        # Quality gate: when an upgrade is available, an answer that fails a
        # structural check or a declared signal is discarded before any of its
        # tool calls runs.
        policy = selection.escalation
        conversion = None
        if (
            output_schema is not None
            and not result.response.tool_calls
            and escalation_evaluator.has_content(result.response)
        ):
            try:
                shaped = await _apply_output_schema(
                    initial_request_id,
                    candidate,
                    result,
                    output_schema,
                    selection.durable_chat_call_id(candidate),
                    ctx,
                )
                if result.pending_finalization is not None:
                    conversion = shaped.response
                result = shaped
            except HookExecutionError as error:
                raise _ChatAttemptFailed(error) from error
            except _OutputSchemaRejected as rejected:
                # The answer could not be shaped: a structural rejection, which
                # discards a finalizing call that answered before it.
                return (
                    escalation_evaluator.output_schema_rejected(
                        candidate, next_tier, rejected.cause
                    ),
                    result,
                    _discarded_tokens(rejected.finalized),
                )
        decision = await escalation_evaluator.evaluate(
            policy,
            initial_request_id,
            selection.requested_model,
            candidate,
            next_tier,
            result.rendered_messages
            if result.rendered_messages is not None
            else messages,
            prompt_args,
            result.response,
            result.chat_model,
            ctx,
            result.effective_tool_names,
        )
        return decision, result, _discarded_tokens(conversion) if decision else 0

    try:
        executed = await routing_executor.execute(
            initial_request_id,
            selection,
            attempt,
            ctx,
            judge=judge if selection.escalation is not None else None,
            discarded_tokens=lambda result: _discarded_tokens(result.response),
        )
    except _InvalidClosingResponse as error:
        _send_failure(initial_request_id, error, ctx, user_context)
        return
    except ModelRoutingExecutionException as failure:
        # Keep every candidate's cause in the final failure, in attempt order.
        error = (
            failure.errors[-1]
            if len(failure.errors) == 1
            else _InvocationFailure(
                "; ".join(
                    f"{name}: {_error_text(error)}"
                    for name, error in zip(failure.tried, failure.errors, strict=True)
                )
            )
        )
        if budget_reason is not None:
            error = RuntimeError(
                f"Soft finalization failed: {error} (budget reason: {budget_reason})"
            )
        _send_failure(initial_request_id, error, ctx, user_context)
        return
    model = executed.model
    attempt_result = executed.attempt
    response = attempt_result.response
    chat_model = attempt_result.chat_model
    structured_output = attempt_result.structured_output

    if (
        len(response.tool_calls) > 0
    ):  # generate tool request event according tool calls in response
        routing_executor.save_routing_metadata(ctx.sensory_memory, executed)
        _handle_tool_calls(
            response,
            initial_request_id,
            model,
            chat_model,
            messages,
            prompt_args,
            output_schema,
            ctx,
            user_context,
            attempt_result.effective_tool_names,
        )
    else:  # if there is no tool call generated, return chat response directly
        retry_stats = chat_retry_stats.get(ctx.sensory_memory, initial_request_id)
        total_retry_count = retry_stats["total_retry_count"]
        total_retry_wait_ms = retry_stats["total_retry_wait_ms"]
        routing_metadata = routing_executor.get_and_clear_routing_metadata(
            ctx.sensory_memory, executed
        )
        _clear_request_context(ctx.sensory_memory, initial_request_id)
        completed = ChatResponseEvent.success(
            request_id=initial_request_id,
            response=response,
            retry_count=total_retry_count,
            total_retry_wait_ms=total_retry_wait_ms,
            user_context=user_context,
            structured_output=structured_output,
            routing_metadata=routing_metadata,
        )
        ctx.send_event(completed)


async def _process_chat_request(event: ChatRequestEvent, ctx: RunnerContext) -> None:
    """Process chat request event."""
    budget_utils.initialize(ctx, event)
    await chat(
        initial_request_id=event.id,
        model=event.model,
        messages=event.messages,
        prompt_args=event.prompt_args,
        output_schema=event.output_schema,
        ctx=ctx,
        user_context=event.user_context,
    )


async def _process_tool_response(event: ToolResponseEvent, ctx: RunnerContext) -> None:
    """Organize the tool call context and return it to the LLM."""
    initial_request_id = event.chat_request_id
    if initial_request_id is None:
        # An application sent the tool request directly; there is no chat to continue.
        return
    sensory_memory = ctx.sensory_memory

    tool_request_event_context = _get_tool_request_event_context(
        sensory_memory,
        event.request_id,
        initial_request_id,
        [ChatMessage.tool(r.to_result_block()) for r in event.responses],
    )
    if tool_request_event_context is None:
        msg = (
            f"Missing chat context for tool request {event.request_id} "
            f"of chat request {initial_request_id}."
        )
        raise RuntimeError(msg)

    reason = budget_utils.try_start_turn(ctx, initial_request_id)
    if _handle_hard_limit_exceeded(
        initial_request_id, reason, ctx, tool_request_event_context.get(_USER_CONTEXT)
    ):
        return
    await _chat_resolved(
        initial_request_id=initial_request_id,
        # Tool rounds reuse the selected model; a tiered request keeps its
        # escalation policy, so a weak round can still move it up a tier.
        selection=routing_executor.resolve_route_after_tool_calls(
            sensory_memory, initial_request_id, tool_request_event_context["model"], ctx
        ),
        messages=tool_request_event_context["messages"],
        prompt_args=tool_request_event_context.get(_PROMPT_ARGS, {}),
        output_schema=tool_request_event_context["output_schema"],
        ctx=ctx,
        user_context=tool_request_event_context.get(_USER_CONTEXT),
        budget_reason=reason,
    )


async def process_chat_request_or_tool_response(
    event: Event, ctx: RunnerContext
) -> None:
    """Built-in action for processing a chat request or tool response.

    This action listens to ChatRequestEvent and ToolResponseEvent, and handles
    the complete chat flow including tool calls. It uses sensory memory to save
    the tool call context, keyed by chat request ID.

    A ToolResponseEvent without a chat_request_id answers a tool request that an
    application sent directly, and is ignored.
    """
    # To avoid https://github.com/alibaba/pemja/issues/88, we log a message here.
    logging.debug("Processing chat request asynchronously.")
    # Built-in events reach an action as their concrete subclass (restored at the JSON
    # boundary), so the dispatched event is used directly.
    if event.type == ChatRequestEvent.EVENT_TYPE:
        await _process_chat_request(cast("ChatRequestEvent", event), ctx)
    elif event.type == ToolResponseEvent.EVENT_TYPE:
        await _process_tool_response(cast("ToolResponseEvent", event), ctx)


CHAT_MODEL_ACTION = Action(
    name="chat_model_action",
    exec=PythonFunction.from_callable(process_chat_request_or_tool_response),
    trigger_conditions=[
        ChatRequestEvent.EVENT_TYPE,
        ToolResponseEvent.EVENT_TYPE,
    ],
)
