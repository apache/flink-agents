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
from concurrent.futures import CancelledError
from dataclasses import dataclass
from datetime import timedelta
from functools import wraps
from typing import TYPE_CHECKING, Any, Callable, Dict, List, Sequence, cast
from uuid import UUID

from pydantic import BaseModel
from pyflink.common import Row
from pyflink.common.typeinfo import RowTypeInfo

from flink_agents.api.agents.agent import STRUCTURED_OUTPUT
from flink_agents.api.agents.react_agent import OutputSchema
from flink_agents.api.chat_message import ChatMessage, ToolCallBlock
from flink_agents.api.chat_result import ChatResult
from flink_agents.api.core_options import (
    AgentExecutionOptions,
)
from flink_agents.api.events.chat_event import ChatRequestEvent, ChatResponseEvent
from flink_agents.api.events.event import Event
from flink_agents.api.events.tool_event import ToolRequestEvent, ToolResponseEvent
from flink_agents.api.hooks import CallRejectedError, HookExecutionError
from flink_agents.api.memory_object import MemoryObject
from flink_agents.api.resource import ResourceType
from flink_agents.api.runner_context import RunnerContext
from flink_agents.api.trace import (
    ExecutionEntityTypes,
    ExecutionProblemCategories,
    ExecutionReporters,
    LLMExecutionMetadataKeys,
)
from flink_agents.plan.actions import chat_retry_stats
from flink_agents.plan.actions import react_loop_budget_utils as budget_utils
from flink_agents.plan.actions.action import Action
from flink_agents.plan.actions.chat_retry_stats import RETRY_STATS_CONTEXT
from flink_agents.plan.actions.utils import support_async
from flink_agents.plan.chat.hooked_chat_model import unwrap_chat_model
from flink_agents.plan.exceptions import raise_if_framework_fault_or_cancellation
from flink_agents.plan.function import PythonFunction
from flink_agents.plan.resource.java.java_chat_model import JavaChatModelSetup
from flink_agents.plan.routing import escalation_evaluator
from flink_agents.plan.routing import executor as routing_executor
from flink_agents.plan.routing.escalation_evaluator import EscalationDecision
from flink_agents.plan.routing.executor import (
    CandidateAttemptFailed,
    ModelRoutingExecutionException,
)
from flink_agents.plan.routing.resolved_route import ResolvedModelRoute
from flink_agents.plan.routing.resolver import RoutingFailure, resolve

if TYPE_CHECKING:
    from flink_agents.api.chat_models.chat_model import BaseChatModelSetup
    from flink_agents.api.metric_group import MetricGroup

_TOOL_CALL_CONTEXT = "_TOOL_CALL_CONTEXT"
_TOOL_REQUEST_EVENT_CONTEXT = "_TOOL_REQUEST_EVENT_CONTEXT"
# The identity of each chat model attempt, the same as the Java chat action's call id
# for a plain chat model. Without it the identity is a digest of the pickled messages,
# which can change between Python processes (#1190); attempts are told apart by their
# position in the action's durable call sequence.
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


def _report_successful_response(
    ctx: "RunnerContext",
    execution_id: str,
    model: str,
    llm_metadata: dict,
    chat_model: "BaseChatModelSetup",
    response: "ChatResult",
    request_metric_group: "MetricGroup | None",
) -> None:
    """Report a successful chat response to execution observers and token metrics."""
    prompt_tokens = response.usage.prompt_tokens if response.usage else None
    completion_tokens = response.usage.completion_tokens if response.usage else None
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
    ExecutionReporters.succeeded(
        ctx,
        execution_id,
        ExecutionEntityTypes.LLM,
        model,
        metadata,
    )

    model_name = response.model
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


def _require_invocation_response(
    response: ChatResult | None, error: str | dict | None
) -> ChatResult:
    if error is not None:
        if isinstance(error, dict):
            failure_type = (
                CallRejectedError if error["kind"] == "rejected" else HookExecutionError
            )
            raise failure_type(error["message"])
        raise _InvocationFailure(error)
    return _require_model_response(response)


def _error_text(error: Exception) -> str:
    return (
        str(error)
        if isinstance(error, _InvocationFailure)
        else f"{type(error).__name__}: {error}"
    )


def _invoke_chat(
    chat_model: "BaseChatModelSetup",
    messages: List[ChatMessage],
    prompt_args: Dict | None,
    *,
    prepared: bool = False,
) -> tuple[ChatResult | None, str | dict | None]:
    try:
        if prepared:
            # The prompt is already rendered, so the bound tools go in explicitly.
            return chat_model.chat(messages, tools=chat_model._get_tools()), None
        return chat_model.chat(messages, prompt_args=prompt_args), None
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        raise_if_framework_fault_or_cancellation(error)
        _logger.debug("Chat provider failed", exc_info=True)
        return None, (
            {
                "kind": "rejected" if isinstance(error, CallRejectedError) else "hook",
                "message": _error_text(error),
            }
            if isinstance(error, CallRejectedError | HookExecutionError)
            else _error_text(error)
        )


def _invoke_finalization(
    chat_model: "BaseChatModelSetup",
    messages: List[ChatMessage],
    output_schema: OutputSchema | None,
) -> tuple[ChatResult | None, str | dict | None]:
    # Both soft finalization and native conversion use prepared messages without tools.
    try:
        return chat_model.chat(messages, tools=[], output_schema=output_schema), None
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        raise_if_framework_fault_or_cancellation(error)
        _logger.debug("Finalization provider failed", exc_info=True)
        return None, (
            {
                "kind": "rejected" if isinstance(error, CallRejectedError) else "hook",
                "message": _error_text(error),
            }
            if isinstance(error, CallRejectedError | HookExecutionError)
            else _error_text(error)
        )


async def _durable_invoke(
    ctx: RunnerContext,
    func: Callable[..., tuple[Any, ...]],
    *args: Any,
    chat_async: bool,
    **kwargs: Any,
) -> tuple[Any, ...]:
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


def _closing_messages(messages: List[ChatMessage]) -> List[ChatMessage]:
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


def _update_tool_call_context(
    sensory_memory: MemoryObject,
    initial_request_id: UUID,
    initial_messages: List[ChatMessage] | None,
    added_messages: List[ChatMessage],
) -> List[ChatMessage]:
    """Append messages to tool call context.

    The messages maybe chat model response with tool calls, or tool execute results. May
    initialize the context for initial_request_id if needed.
    """
    # TODO: Because memory doesn't support remove currently, so we use
    #  dict to store tool context in memory and remove the specific
    #  tool context from dict after consuming. This will cause write and
    #  read amplification for we need get the whole dict and overwrite it
    #  to memory each time we update a specific tool context.
    #  After memory supports remove, we can use "TOOL_CALL_CONTEXT/request_id"
    #  to store and remove the specific tool context directly.

    key = str(initial_request_id)
    tool_call_context = sensory_memory.get(_TOOL_CALL_CONTEXT) or {}
    if key not in tool_call_context and initial_messages is not None:
        tool_call_context[key] = _serialize_messages(initial_messages)

    tool_call_context[key].extend(_serialize_messages(added_messages))

    sensory_memory.set(_TOOL_CALL_CONTEXT, tool_call_context)
    return _deserialize_messages(tool_call_context[key])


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
    initial_request_id: UUID,
    model: str,
    prompt_args: Dict | None,
    output_schema: OutputSchema | None,
    user_context: dict[str, Any] | None = None,
) -> None:
    """Save the context for a specific tool request event."""
    stored = sensory_memory.get(_TOOL_REQUEST_EVENT_CONTEXT) or {}
    entry = {
        "initial_request_id": str(initial_request_id),
        "model": model,
        _PROMPT_ARGS: prompt_args if prompt_args is not None else {},
        "output_schema": output_schema.model_dump()
        if output_schema is not None
        else None,
    }
    # Absent when the request omitted it, so a checkpoint from before this field
    # still resumes with no user context. Present values are Event JSON: memory
    # rejects objects an Event attribute can already carry.
    if user_context is not None:
        entry[_USER_CONTEXT] = _serialize_user_context(user_context)
    stored[str(tool_request_event_id)] = entry
    sensory_memory.set(_TOOL_REQUEST_EVENT_CONTEXT, stored)


def _get_tool_request_event_context(
    sensory_memory: MemoryObject, request_id: UUID
) -> Dict:
    """Get and remove the context for a specific tool request event."""
    context = dict(sensory_memory.get(_TOOL_REQUEST_EVENT_CONTEXT) or {})
    removed_context = context.pop(str(request_id), {})
    sensory_memory.set(_TOOL_REQUEST_EVENT_CONTEXT, context)
    if removed_context:
        removed_context["initial_request_id"] = UUID(
            removed_context["initial_request_id"]
        )
        output_schema = removed_context["output_schema"]
        removed_context["output_schema"] = (
            OutputSchema.model_validate(output_schema)
            if output_schema is not None
            else None
        )
        if _USER_CONTEXT in removed_context:
            removed_context[_USER_CONTEXT] = _deserialize_user_context(
                removed_context[_USER_CONTEXT]
            )
    return removed_context


def _inject_bash_tool_args(
    tool_calls: Sequence[ToolCallBlock],
    chat_model: "BaseChatModelSetup",
) -> List[ToolCallBlock]:
    """Inject framework-controlled args (allowed_commands, allowed_script_dirs)
    into bash tool calls so they remain hidden from the LLM.
    """
    from flink_agents.api.skills import BASH_TOOL

    script_dirs = list(chat_model.allowed_script_dirs)
    if chat_model.resource_context is not None and chat_model.skills:
        script_dirs.extend(
            chat_model.resource_context.get_skill_dirs(*chat_model.skills)
        )

    result = []
    for tool_call in tool_calls:
        if tool_call.name != BASH_TOOL:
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
) -> None:
    """Handle tool calls in chat response."""
    _update_tool_call_context(
        ctx.sensory_memory,
        initial_request_id,
        messages,
        [response.message],
    )

    tool_request_event = ToolRequestEvent(
        model=model,
        tool_calls=_inject_bash_tool_args(response.tool_calls, chat_model),
    )

    # save tool request event context
    _save_tool_request_event_context(
        ctx.sensory_memory,
        tool_request_event.id,
        initial_request_id,
        model,
        prompt_args,
        output_schema,
        user_context,
    )

    ctx.send_event(tool_request_event)


def _generate_structured_output(
    response: ChatResult, output_schema: OutputSchema
) -> Any:
    """Deserialize output to expected output schema."""
    output_schema = output_schema.output_schema
    output = json.loads(_clean_llm_response(response.text))

    if isinstance(output_schema, type) and issubclass(output_schema, BaseModel):
        output = output_schema.model_validate(output)
    elif isinstance(output_schema, RowTypeInfo):
        field_names = output_schema.get_field_names()
        values = {}
        for field_name in field_names:
            values[field_name] = output[field_name]
        output = Row(**values)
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


def _require_model_response(response: ChatResult | None) -> ChatResult:
    if response is None:
        error_message = "ChatModel returned a null response."
        raise ValueError(error_message)
    if not isinstance(response, ChatResult):
        msg = "Chat model provider must return ChatResult; this provider has not been migrated."
        raise TypeError(msg)
    return response


def _accept_model_response(
    ctx: RunnerContext,
    execution_id: str,
    chat_model: "BaseChatModelSetup",
    model: str,
    llm_metadata: Dict,
    response: ChatResult | None,
    error: str | None,
    request_metric_group: "MetricGroup | None",
) -> ChatResult:
    """Close the LLM span of one model call and vet its response.

    Raises:
        Exception: If the call failed, returned nothing, or returned a response the
            provider did not finish emitting.
    """
    try:
        response = _require_invocation_response(response, error)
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
    _report_successful_response(
        ctx,
        execution_id,
        model,
        llm_metadata,
        chat_model,
        response,
        request_metric_group,
    )
    # A truncated response consumed its full token budget, so the token metrics
    # above are recorded before this rejects and abandons the response.
    _reject_incomplete_response(response)
    return response


def _chat_async(ctx: RunnerContext, chat_model: "BaseChatModelSetup") -> bool:
    if (
        isinstance(unwrap_chat_model(chat_model), JavaChatModelSetup)
        and not support_async()
    ):
        return False
    return ctx.config.get(AgentExecutionOptions.CHAT_ASYNC)


@dataclass
class _ChatAttemptResult:
    response: ChatResult
    chat_model: "BaseChatModelSetup"
    structured_output: Any
    # Whether the schema travels through the provider's native structured output.
    apply_native_schema: bool = False
    # The messages the candidate was sent, its bound prompt rendered; the escalation
    # gate judges against these instead of rendering the prompt a second time.
    sent_messages: List[ChatMessage] | None = None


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
    ``gated``, the final answer is returned unshaped: the escalation gate judges
    the answer the model wrote and applies the output schema after accepting it.
    """
    try:
        chat_model = cast(
            "BaseChatModelSetup", ctx.get_resource(model, ResourceType.CHAT_MODEL)
        )
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        raise _ChatAttemptFailed(error) from error

    # Evaluated once: the answer depends only on the chat model and the schema, and
    # a raise (a NATIVE strategy the connection cannot honor) cannot change on retry.
    # It is still asked for a request that ends in tool calls, which costs no model
    # round trip.
    apply_native_schema = False
    if output_schema is not None:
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

    num_retries = max(0, ctx.config.get(AgentExecutionOptions.MAX_RETRIES))
    interval = ctx.config.get(AgentExecutionOptions.RETRY_WAIT_INTERVAL)
    retry_wait_millis = max(0, interval // timedelta(milliseconds=1))

    response = None
    structured_output = None
    actual_retry_count = 0
    total_wait_time_ms = 0
    llm_metadata = {LLMExecutionMetadataKeys.MODEL: chat_model.model}
    final_error = None
    sent_messages = messages
    # A gated Python candidate renders its prompt inside its durable call and
    # journals the rendered messages, so the gate sees the request the candidate
    # answered and recovery replays it without rendering again. A Java candidate
    # renders on the Java side.
    render_in_call = (
        gated
        and not final_turn
        and not isinstance(unwrap_chat_model(chat_model), JavaChatModelSetup)
    )

    @wraps(chat_model.chat)
    def invoke(
        messages: List[ChatMessage], prompt_args: Dict | None
    ) -> tuple[ChatResult | None, str | dict | None]:
        return _invoke_chat(chat_model, messages, prompt_args)

    def invoke_rendered(
        messages: List[ChatMessage], prompt_args: Dict | None
    ) -> tuple[ChatResult | None, str | None, List[ChatMessage] | None]:
        try:
            prepared = chat_model.prepare_request_messages(messages, prompt_args)
        except (CancelledError, InterruptedError):
            raise
        except Exception as error:
            raise_if_framework_fault_or_cancellation(error)
            _logger.debug("Chat prompt rendering failed", exc_info=True)
            return (
                None,
                (
                    {
                        "kind": "rejected"
                        if isinstance(error, CallRejectedError)
                        else "hook",
                        "message": _error_text(error),
                    }
                    if isinstance(error, CallRejectedError | HookExecutionError)
                    else _error_text(error)
                ),
                None,
            )
        return (*_invoke_chat(chat_model, prepared, None, prepared=True), prepared)

    def invoke_final(
        prepared_messages: List[ChatMessage], schema: OutputSchema | None
    ) -> tuple[ChatResult | None, str | dict | None]:
        return _invoke_finalization(chat_model, prepared_messages, schema)

    async def finalize_response(
        prepared_messages: List[ChatMessage], schema: OutputSchema | None
    ) -> tuple[ChatResult | None, str | None, str]:
        execution_id = ExecutionReporters.started(
            ctx, ExecutionEntityTypes.LLM, model, llm_metadata
        )
        response, failure = await _durable_invoke(
            ctx,
            invoke_final,
            prepared_messages,
            schema,
            chat_async=chat_async,
            durable_id=f"{durable_id}:final",
        )
        budget_utils.update_token_budget_state(
            ctx.sensory_memory, initial_request_id, response
        )
        return response, failure, execution_id

    def retry_after(attempt: int, error: Exception) -> bool:
        """Account for a failed attempt; False once the retry budget is spent."""
        nonlocal actual_retry_count, total_wait_time_ms, final_error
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

    try:
        for attempt in range(num_retries + 1):
            # Persistence/recovery failures must escape the request-failure boundary,
            # so durable calls stay outside the try blocks below.
            if final_turn:
                try:
                    prepared = chat_model.prepare_request_messages(
                        messages, prompt_args
                    )
                except (CancelledError, InterruptedError):
                    raise
                except Exception as error:
                    if retry_after(attempt, error):
                        continue
                    break
                sent_messages = prepared
            if final_turn:
                response, failure, execution_id = await finalize_response(
                    prepared, output_schema if apply_native_schema else None
                )
            else:
                execution_id = ExecutionReporters.started(
                    ctx, ExecutionEntityTypes.LLM, model, llm_metadata
                )
                if render_in_call:
                    response, failure, rendered = await _durable_invoke(
                        ctx,
                        invoke_rendered,
                        messages,
                        prompt_args,
                        chat_async=chat_async,
                        durable_id=durable_id,
                    )
                    if rendered is not None:
                        sent_messages = rendered
                else:
                    response, failure = await _durable_invoke(
                        ctx,
                        invoke,
                        messages,
                        chat_async=chat_async,
                        prompt_args=prompt_args,
                        durable_id=durable_id,
                    )
                budget_utils.update_token_budget_state(
                    ctx.sensory_memory, initial_request_id, response
                )
            try:
                response = _accept_model_response(
                    ctx,
                    execution_id,
                    chat_model,
                    model,
                    llm_metadata,
                    response,
                    failure,
                    request_metric_group,
                )
                final_answer = (
                    output_schema is not None and not response.tool_calls and not gated
                )
                finalize = final_answer and apply_native_schema and not final_turn
                if final_answer and not finalize:
                    structured_output = _generate_structured_output_with_report(
                        ctx, response, output_schema
                    )
            except (CancelledError, InterruptedError):
                raise
            except Exception as e:
                if retry_after(attempt, e):
                    continue
                break

            if finalize:
                # Use only the answer text to avoid provider-specific response fields.
                structured, failure, final_execution_id = await finalize_response(
                    [ChatMessage.user(_FINALIZE_DIRECTIVE + response.text)],
                    output_schema,
                )
                try:
                    structured = _accept_model_response(
                        ctx,
                        final_execution_id,
                        chat_model,
                        model,
                        llm_metadata,
                        structured,
                        failure,
                        request_metric_group,
                    )
                    structured_output = _generate_structured_output_with_report(
                        ctx, structured, output_schema
                    )
                    response = structured
                except (CancelledError, InterruptedError):
                    raise
                except Exception as e:
                    if retry_after(attempt, e):
                        continue
                    break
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

    return _ChatAttemptResult(
        response, chat_model, structured_output, apply_native_schema, sent_messages
    )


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
    *,
    final_turn: bool,
) -> _ChatAttemptResult:
    """Shape an accepted, gated answer into the output schema.

    A native schema takes one finalizing call without tools, as an ungated attempt
    does; a closing turn already carried the schema. Raises
    ``_OutputSchemaRejected`` when the answer cannot be shaped.
    """
    response = result.response
    finalized = None
    if result.apply_native_schema and not final_turn:
        chat_model = result.chat_model
        execution_id = ExecutionReporters.started(
            ctx,
            ExecutionEntityTypes.LLM,
            model,
            {LLMExecutionMetadataKeys.MODEL: chat_model.model},
        )
        finalized, failure = await _durable_invoke(
            ctx,
            _invoke_finalization,
            chat_model,
            [ChatMessage.user(_FINALIZE_DIRECTIVE + response.text)],
            output_schema,
            chat_async=_chat_async(ctx, chat_model),
            durable_id=f"{durable_id}:final",
        )
        budget_utils.update_token_budget_state(
            ctx.sensory_memory, initial_request_id, finalized
        )
        try:
            finalized = _accept_model_response(
                ctx,
                execution_id,
                chat_model,
                model,
                {LLMExecutionMetadataKeys.MODEL: chat_model.model},
                finalized,
                failure,
                ctx.action_metric_group,
            )
        except (CancelledError, InterruptedError):
            raise
        except Exception as error:
            raise _OutputSchemaRejected(error, finalized) from error
        response = finalized
    try:
        structured = _generate_structured_output_with_report(
            ctx, response, output_schema
        )
    except (CancelledError, InterruptedError):
        raise
    except Exception as error:
        raise _OutputSchemaRejected(error, finalized) from error
    return _ChatAttemptResult(
        response,
        result.chat_model,
        structured,
        result.apply_native_schema,
        result.sent_messages,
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
    invocation_messages = (
        _closing_messages(messages) if budget_reason is not None else messages
    )

    final_turn = budget_reason is not None

    async def attempt(
        candidate: str, durable_id: str, *, gated: bool
    ) -> _ChatAttemptResult:
        result = await _chat_with_retries(
            initial_request_id,
            candidate,
            invocation_messages,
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
        candidate: str, result: _ChatAttemptResult, escalations: int
    ) -> tuple[EscalationDecision | None, _ChatAttemptResult, int]:
        # Quality gate: on a tier below the last one, an answer that fails a
        # structural check or a declared signal is discarded before any of its
        # tool calls runs.
        policy = selection.escalation
        sent = result.sent_messages or messages
        if final_turn:
            # As in Java, the gate judges the answer against the task, without the
            # closing instruction appended last.
            sent = sent[:-1]
        decision = await escalation_evaluator.evaluate(
            policy,
            initial_request_id,
            selection.requested_model,
            candidate,
            escalations,
            sent,
            prompt_args,
            result.response,
            result.chat_model,
            ctx,
        )
        gated = escalation_evaluator.can_escalate(policy, candidate, escalations)
        if (
            decision is None
            and gated
            and output_schema is not None
            and not result.response.tool_calls
        ):
            try:
                result = await _apply_output_schema(
                    initial_request_id,
                    candidate,
                    result,
                    output_schema,
                    selection.durable_chat_call_id(candidate),
                    ctx,
                    final_turn=final_turn,
                )
            except _OutputSchemaRejected as rejected:
                # The answer could not be shaped: a structural rejection, which
                # discards a finalizing call that answered before it.
                return (
                    escalation_evaluator.output_schema_rejected(
                        policy, candidate, rejected.cause
                    ),
                    result,
                    _discarded_tokens(rejected.finalized),
                )
        return decision, result, 0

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
        )
        completed.attributes["structured_output"] = structured_output
        if routing_metadata is not None:
            completed.attributes["model_routing"] = routing_metadata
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
    sensory_memory = ctx.sensory_memory
    request_id = event.request_id

    # get correspond tool request event context
    tool_request_event_context = _get_tool_request_event_context(
        sensory_memory, request_id
    )
    initial_request_id = tool_request_event_context["initial_request_id"]

    # update tool call context, and get the entire chat messages.
    messages = _update_tool_call_context(
        sensory_memory,
        initial_request_id,
        None,
        [
            ChatMessage.tool(response.to_result_block(str(tool_id)))
            for tool_id, response in event.responses.items()
        ],
    )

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
        messages=messages,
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
    the tool call context, which is a dict mapping request id to chat messages.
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
