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
import logging
from dataclasses import dataclass
from datetime import datetime, timezone
from functools import partial
from typing import Any, cast

from flink_agentic_streams.api.core_options import AgentExecutionOptions
from flink_agentic_streams.api.events.event import Event
from flink_agentic_streams.api.events.tool_event import (
    ToolRequestEvent,
    ToolResponseEvent,
)
from flink_agentic_streams.api.hooks import CallRejectedError, HookExecutionError
from flink_agentic_streams.api.memory_object import MemoryObject
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import Outcome, RunnerContext
from flink_agentic_streams.api.tools import ToolExecutionMetadataProvider, ToolResponse
from flink_agentic_streams.api.tools.tool_parameter_injection import (
    InjectedArg,
    ToolParameterSource,
)
from flink_agentic_streams.api.trace import (
    ExecutionEntityTypes,
    ExecutionProblemCategories,
    ExecutionReporters,
    ToolExecutionMetadataKeys,
)
from flink_agentic_streams.plan.actions.action import Action
from flink_agentic_streams.plan.actions.chat_model_action import _effective_tool_names
from flink_agentic_streams.plan.actions.tool_result_utils import (
    failed_response,
    to_tool_response,
    tool_execution_failure,
)
from flink_agentic_streams.plan.exceptions import (
    raise_if_framework_fault_or_cancellation,
)
from flink_agentic_streams.plan.function import PythonFunction
from flink_agentic_streams.plan.subagent_constants import TOOL_NAME_PREFIX
from flink_agentic_streams.plan.tools.async_tool import AsyncTool, ToolCallContext
from flink_agentic_streams.plan.tools.function_tool import FunctionTool
from flink_agentic_streams.plan.tools.hooked_tool import HookedTool

_logger = logging.getLogger(__name__)


def _tool_entity_metadata(
    tool_request_event_id: object,
    tool_call_id: object,
    tool_name: str,
    tool: object | None,
    kwargs: dict[str, Any],
) -> dict[str, Any]:
    metadata: dict[str, Any] = {
        ToolExecutionMetadataKeys.TOOL_REQUEST_EVENT_ID: str(tool_request_event_id),
        ToolExecutionMetadataKeys.TOOL_CALL_ID: str(tool_call_id),
    }
    tool_type = tool.tool_type() if tool is not None else None
    if tool_type is not None:
        metadata[ToolExecutionMetadataKeys.TOOL_TYPE] = getattr(
            tool_type, "value", str(tool_type)
        )
    if isinstance(tool, HookedTool):
        tool = tool.delegate
    if isinstance(tool, ToolExecutionMetadataProvider):
        try:
            supplemental = tool.get_tool_execution_metadata(dict(kwargs)) or {}
        except Exception as error:
            raise_if_framework_fault_or_cancellation(error)
            _logger.debug(
                "Failed to collect execution metadata for tool %s.",
                tool_name,
                exc_info=True,
            )
            supplemental = {}
        for key, value in supplemental.items():
            if key is not None and value is not None:
                metadata.setdefault(key, value)
    return metadata


@dataclass(frozen=True)
class _ToolCallExecution:
    index: int
    trace_execution_id: str
    id: str
    name: str
    func: Any
    kwargs: dict[str, Any]
    entity_metadata: dict[str, Any]
    occurrence: ToolCallContext
    tool: Any
    entity_type: str
    entity_name: str


async def process_tool_request(event: Event, ctx: RunnerContext) -> None:
    """Built-in action for processing tool call requests."""
    # Built-in events reach an action as their concrete subclass (restored at the JSON
    # boundary), so the dispatched ToolRequestEvent is used directly.
    event = cast("ToolRequestEvent", event)
    tool_call_async = ctx.config.get(AgentExecutionOptions.TOOL_CALL_ASYNC)
    tool_call_parallelism = ctx.config.get(
        AgentExecutionOptions.ASYNC_BATCH_PARALLELISM
    )

    if tool_call_async:
        # To avoid https://github.com/alibaba/pemja/issues/88, we log a message here.
        _logger.debug("Processing tool call asynchronously.")

    # One slot per call, so request order does not depend on when a call completes or
    # fails.
    responses: list[ToolResponse | None] = [None] * len(event.tool_calls)
    executions = _build_tool_call_executions(event, ctx, responses)

    if tool_call_async and tool_call_parallelism > 1 and len(executions) > 1:
        await _execute_parallel(executions, ctx, responses)
    else:
        await _execute_sequentially(
            executions,
            tool_call_async=tool_call_async,
            ctx=ctx,
            responses=responses,
        )

    ctx.send_event(
        ToolResponseEvent(
            request_id=event.id,
            responses=responses,
            user_context=event.user_context,
            chat_request_id=event.chat_request_id,
        )
    )


def _build_tool_call_executions(
    event: ToolRequestEvent,
    ctx: RunnerContext,
    responses: list[ToolResponse | None],
) -> list[_ToolCallExecution]:
    executions = []
    allowed_tool_names = None
    if event.model is not None:
        names = None
        if event.chat_request_id is not None and ctx.sensory_memory is not None:
            names = _effective_tool_names(ctx.sensory_memory, event)
        if names is None:
            model = ctx.get_resource(event.model, ResourceType.CHAT_MODEL)
            names = model.get_tool_names()
        allowed_tool_names = set(names)
    elif event.chat_request_id is not None:
        msg = "A chat tool request requires a model."
        raise ValueError(msg)
    for index, tool_call in enumerate(event.tool_calls):
        call_id = tool_call.call_id
        name = tool_call.name
        kwargs = tool_call.model_dump(mode="json")["input"]
        call_kwargs = dict(kwargs) if isinstance(kwargs, dict) else {}

        tool = None
        preparation_error = (
            None
            if isinstance(kwargs, dict)
            else ValueError("INVALID_ARGUMENT /: type (expected object)")
        )
        # The reserved subagent_ prefix separates the two namespaces: tool registration
        # rejects the prefix, so a prefixed callable name can only address a sub-agent.
        # Matched once here and carried down, because resolving the AGENT resource
        # raises when the name is absent and would otherwise have to be attempted for
        # every plain tool call.
        delegated = name.startswith(TOOL_NAME_PREFIX)
        enabled = allowed_tool_names is None or name in allowed_tool_names
        if not enabled:
            preparation_error = ValueError(
                f"Tool '{name}' is not enabled for model '{event.model}'."
            )
        else:
            try:
                tool = ctx.get_resource(name, ResourceType.TOOL)
            except Exception as e:
                raise_if_framework_fault_or_cancellation(e)
                preparation_error = e
        # Injection is a tool-only contract, so a sub-agent call carries the model
        # arguments unchanged.
        if tool is not None:
            try:
                call_kwargs.update(_resolve_injected_arguments(tool, ctx))
            except Exception as e:
                raise_if_framework_fault_or_cancellation(e)
                preparation_error = e

        entity_metadata = _tool_entity_metadata(
            event.id, call_id, name, tool, call_kwargs
        )
        # A resolved delegation is reported under the sub-agent scope keyed by the
        # registered agent name, so the runtime attributes its outcome and latency to
        # that sub-agent instead of bucketing the reserved callable name as an unknown
        # tool. An unresolved _subagent_ name keeps the tool scope and lands in
        # tool=unknown.
        entity_type = (
            ExecutionEntityTypes.SUBAGENT
            if delegated and tool is not None
            else ExecutionEntityTypes.TOOL
        )
        entity_name = (
            name[len(TOOL_NAME_PREFIX) :] if delegated and tool is not None else name
        )
        trace_execution_id = ExecutionReporters.created(
            ctx, entity_type, entity_name, entity_metadata
        )

        unresolved = tool is None
        if unresolved or preparation_error is not None:
            failure = preparation_error or RuntimeError(
                f"Tool `{name}` does not exist."
            )
            if not enabled:
                response = ToolResponse.error(str(failure))
            elif delegated:
                response = _subagent_failure(name, failure)
            elif unresolved:
                response = failed_response(f"Tool `{name}` does not exist.", failure)
            else:
                response = tool_execution_failure(name, failure)
            responses[index] = _with_call(response, call_id, name)
            ExecutionReporters.failed(
                ctx,
                trace_execution_id,
                entity_type,
                entity_name,
                entity_metadata,
                failure,
                ExecutionProblemCategories.TOOL_CALL_FAILED,
            )
            continue

        occurrence = ToolCallContext()
        executions.append(
            _ToolCallExecution(
                index=index,
                trace_execution_id=trace_execution_id,
                id=call_id,
                name=name,
                # Bind tool inputs before scheduling so names like durable_id and
                # reconciler cannot bind RunnerContext's execution options.
                func=partial(occurrence.wrap(tool.call), **call_kwargs),
                kwargs=call_kwargs,
                entity_metadata=entity_metadata,
                occurrence=occurrence,
                tool=tool,
                entity_type=entity_type,
                entity_name=entity_name,
            )
        )
    return executions


async def _execute_parallel(
    executions: list[_ToolCallExecution],
    ctx: RunnerContext,
    responses: list[ToolResponse | None],
) -> None:
    prepared = []
    futures = []
    try:
        for execution in executions:
            try:
                future = await _prepare_async(execution, ctx)
                futures.append(future)
                prepared.append(execution)
            except Exception as failure:  # noqa: PERF203
                raise_if_framework_fault_or_cancellation(failure)
                _record_execution_exception(execution, failure, responses)
                _report_execution(
                    execution, ctx, Outcome.failure(failure), datetime.now(timezone.utc)
                )
        try:
            outcomes = await ctx.gather(*futures)
        except Exception as failure:
            raise_if_framework_fault_or_cancellation(failure)
            observed_at = datetime.now(timezone.utc)
            for execution in prepared:
                _record_execution_exception(execution, failure, responses)
                _report_execution(execution, ctx, None, observed_at)
            return
        observed_at = datetime.now(timezone.utc)
        for execution, outcome in zip(prepared, outcomes, strict=True):
            outcome = _record_outcome(execution, outcome, responses)
            _report_execution(execution, ctx, outcome, observed_at)
    finally:
        for execution in prepared:
            if execution.occurrence.on_cancel is not None:
                execution.occurrence.on_cancel()


async def _prepare_async(execution: _ToolCallExecution, ctx: RunnerContext) -> Any:
    if isinstance(execution.tool, AsyncTool):
        return await execution.tool.call_async(
            ctx, execution.occurrence, **execution.kwargs
        )
    return ctx.durable_execute_async(
        execution.func,
        durable_id="tool-call:" + execution.id,
    )


async def _execute_sequentially(
    executions: list[_ToolCallExecution],
    *,
    tool_call_async: bool,
    ctx: RunnerContext,
    responses: list[ToolResponse | None],
) -> None:
    for execution in executions:
        outcome = None
        result_observed_at = None
        try:
            if tool_call_async or isinstance(execution.tool, AsyncTool):
                response = await (await _prepare_async(execution, ctx))
            else:
                response = ctx.durable_execute(
                    execution.func,
                    durable_id="tool-call:" + execution.id,
                )
            result_observed_at = datetime.now(timezone.utc)
            outcome = Outcome.success(response)
            _record_tool_response(execution, response, responses)
        except Exception as e:
            raise_if_framework_fault_or_cancellation(e)
            if result_observed_at is None:
                result_observed_at = datetime.now(timezone.utc)
            outcome = Outcome.failure(e)
            _record_execution_exception(execution, e, responses)
        finally:
            _report_execution(execution, ctx, outcome, result_observed_at)


def _record_outcome(
    execution: _ToolCallExecution,
    outcome: Outcome,
    responses: list[ToolResponse | None],
) -> Outcome:
    if outcome.is_failure():
        _record_execution_exception(execution, outcome.error, responses)
    else:
        try:
            _record_tool_response(execution, outcome.value, responses)
        except Exception as conversion_error:
            _record_execution_exception(execution, conversion_error, responses)
            return Outcome.failure(conversion_error)
    return outcome


def _record_tool_response(
    execution: _ToolCallExecution,
    value: Any,
    responses: list[ToolResponse | None],
) -> None:
    responses[execution.index] = _with_call(
        to_tool_response(value), execution.id, execution.name
    )


def _with_call(response: ToolResponse, call_id: str, name: str) -> ToolResponse:
    """Identify the response outside the tool and its stored durable result.

    Building a new response validates it, so one that a hook made invalid with
    ``model_copy`` fails only its own call.
    """
    return ToolResponse(
        call_id=call_id,
        tool_name=name,
        blocks=response.blocks,
        metadata=response.metadata,
        error_message=response.error_message,
    )


def _record_execution_exception(
    execution: _ToolCallExecution,
    exception: BaseException,
    responses: list[ToolResponse | None],
) -> None:
    raise_if_framework_fault_or_cancellation(exception)
    response = (
        _subagent_failure(execution.name, exception)
        if execution.entity_type == ExecutionEntityTypes.SUBAGENT
        else tool_execution_failure(execution.name, exception)
    )
    responses[execution.index] = _with_call(response, execution.id, execution.name)


def _report_execution(
    execution: _ToolCallExecution,
    ctx: RunnerContext,
    outcome: Outcome | None,
    result_observed_at: datetime | None,
) -> None:
    finished_at = execution.occurrence.finished_at
    started_at = execution.occurrence.started_at
    if started_at is not None and (outcome is None or started_at <= result_observed_at):
        ExecutionReporters.started_at(
            ctx,
            execution.entity_type,
            execution.entity_name,
            execution.entity_metadata,
            started_at.isoformat().replace("+00:00", "Z"),
            execution_id=execution.trace_execution_id,
        )
    if outcome is None:
        return
    # A timed-out callable may finish after the Action already received its failure.
    if finished_at is None or finished_at > result_observed_at:
        finished_at = result_observed_at
    finished_timestamp = finished_at.isoformat().replace("+00:00", "Z")
    failure = (
        outcome.error if outcome.is_failure() else _tool_response_failure(outcome.value)
    )
    if failure is None:
        ExecutionReporters.succeeded_at(
            ctx,
            execution.trace_execution_id,
            execution.entity_type,
            execution.entity_name,
            execution.entity_metadata,
            finished_timestamp,
        )
    else:
        ExecutionReporters.failed_at(
            ctx,
            execution.trace_execution_id,
            execution.entity_type,
            execution.entity_name,
            execution.entity_metadata,
            failure,
            ExecutionProblemCategories.TOOL_CALL_FAILED,
            finished_timestamp,
        )


def _tool_response_failure(value: Any) -> BaseException | None:
    if isinstance(value, ToolResponse) and value.is_error():
        return RuntimeError(value.error_message)
    return None


def _subagent_failure(name: str, failure: BaseException) -> ToolResponse:
    """Keep the reason, so the model can correct the delegation."""
    if isinstance(failure, CallRejectedError | HookExecutionError):
        return tool_execution_failure(name, failure)
    reason = str(failure)
    message = f"Sub-agent `{name}` execute failed"
    return failed_response(f"{message}: {reason}" if reason else f"{message}.", failure)


def _resolve_injected_arguments(tool: object, ctx: RunnerContext) -> dict:
    if isinstance(tool, HookedTool):
        tool = tool.delegate
    if not isinstance(tool, FunctionTool):
        return {}
    return {
        name: _resolve_injected_argument(injection, ctx)
        for name, injection in tool.injected_args.items()
    }


def _resolve_injected_argument(injection: InjectedArg, ctx: RunnerContext) -> object:
    key = injection.key
    if not key:
        msg = "Injected tool parameter is missing key"
        raise ValueError(msg)
    if injection.source == ToolParameterSource.CONFIG:
        conf_data = ctx.config.conf_data
        if key not in conf_data:
            msg = f"Missing config for injected tool parameter: {key}"
            raise ValueError(msg)
        return conf_data[key]
    if injection.source == ToolParameterSource.SENSORY_MEMORY:
        return _get_memory_value(ctx.sensory_memory, "sensory_memory", key)
    if injection.source == ToolParameterSource.SHORT_TERM_MEMORY:
        return _get_memory_value(ctx.short_term_memory, "short_term_memory", key)
    msg = f"Unsupported tool parameter source: {injection.source}"
    raise ValueError(msg)


def _get_memory_value(memory: MemoryObject, source: str, path: str) -> object:
    if memory is None:
        msg = f"Cannot inject tool parameter from {source} because memory is not initialized."
        raise ValueError(msg)
    if not memory.is_exist(path):
        msg = f"Missing memory path for injected tool parameter: {path}"
        raise ValueError(msg)
    value = memory.get(path)
    if isinstance(value, MemoryObject):
        msg = f"Memory path for injected tool parameter must reference a value: {path}"
        raise TypeError(msg)
    return value


TOOL_CALL_ACTION = Action(
    name="tool_call_action",
    exec=PythonFunction.from_callable(process_tool_request),
    trigger_conditions=[ToolRequestEvent.EVENT_TYPE],
)
