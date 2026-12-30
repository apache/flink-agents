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
import itertools
import json
import logging
import os
from collections.abc import Mapping
from concurrent.futures import CancelledError
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from functools import partial
from typing import Any, Callable, Dict

import cloudpickle
from typing_extensions import override

from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.configuration import ReadableConfiguration
from flink_agentic_streams.api.events.chat_event import ChatRequestEvent
from flink_agentic_streams.api.events.event import Event, InputEvent
from flink_agentic_streams.api.memory.long_term_memory import (
    BaseLongTermMemory,
    LongTermMemoryOptions,
)
from flink_agentic_streams.api.memory_object import MemoryType
from flink_agentic_streams.api.metric_group import MetricGroup
from flink_agentic_streams.api.react_loop_budget import ReActLoopBudget
from flink_agentic_streams.api.resource import Resource, ResourceType
from flink_agentic_streams.api.runner_context import (
    AsyncFuture,
    DurableFuture,
    Outcome,
    RunnerContext,
    TimerMode,
)
from flink_agentic_streams.api.subagent import SubagentFuture, SubagentSetup
from flink_agentic_streams.api.trace import ExecutionReporter
from flink_agentic_streams.plan.chat.chat_hook_chain import (
    ChatHookChain,
    ChatRuntimeContext,
)
from flink_agentic_streams.plan.chat.chat_tool_resolver import ChatToolResolver
from flink_agentic_streams.plan.exceptions import (
    UncapturableException,
    raise_if_framework_fault_or_cancellation,
)
from flink_agentic_streams.runtime.async_future import (
    GatherAsyncFuture,
    SingleAsyncFuture,
    SingleDurableFuture,
    rethrow_fatal,
    validate_futures,
)
from flink_agentic_streams.runtime.async_thread_pool import AsyncThreadPool
from flink_agentic_streams.runtime.close_utils import failure_of, first_or_logged
from flink_agentic_streams.runtime.durable_exception import (
    deserialize_durable_exception,
    serialize_durable_exception,
)
from flink_agentic_streams.runtime.durable_execution import (
    _validate_reconciler_callable,
    durable_identity_for_call,
)
from flink_agentic_streams.runtime.flink_memory_object import FlinkMemoryObject
from flink_agentic_streams.runtime.flink_metric_group import FlinkMetricGroup
from flink_agentic_streams.runtime.mcp_resource_discovery import discover_mcp_resources
from flink_agentic_streams.runtime.memory.event_attachment_utils import (
    store_event_attachments,
)
from flink_agentic_streams.runtime.memory.internal_base_long_term_memory import (
    InternalBaseLongTermMemory,
)
from flink_agentic_streams.runtime.memory.mem0.mem0_long_term_memory import (
    Mem0LongTermMemory,
)
from flink_agentic_streams.runtime.resource_cache import ResourceCache
from flink_agentic_streams.runtime.subgraph_future import SubgraphFuture
from flink_agentic_streams.runtime.task_lifecycle_listener import TaskLifecycleListener

logger = logging.getLogger(__name__)


def _error_type(error: BaseException) -> str:
    return f"{error.__class__.__module__}.{error.__class__.__qualname__}"


def _root_cause(error: BaseException) -> BaseException:
    current = error
    visited: set[int] = set()
    while id(current) not in visited:
        visited.add(id(current))
        cause = current.__cause__
        if cause is None:
            break
        current = cause
    return current


@dataclass(frozen=True)
class _PersistedCallResult:
    status: str
    result_payload: bytes | None
    exception_payload: bytes | None


class FlinkRunnerContext(RunnerContext, ExecutionReporter, ChatRuntimeContext):
    """Providing context for agent execution in Flink Environment.

    This context allows access to event handling and provides fine-grained
    ordinary asynchronous execution as well as durable execution and recovery.
    """

    __agent_plan: Any
    __ltm: InternalBaseLongTermMemory = None

    def __init__(
        self,
        j_runner_context: Any,
        agent_plan_json: str,
        executor: AsyncThreadPool,
        j_resource_adapter: Any,
    ) -> None:
        """Initialize a flink runner context with the given java runner context.

        Parameters
        ----------
        j_runner_context : Any
            Java runner context used to synchronize data between Python and Java.
        """
        from flink_agentic_streams.plan.agent_plan import AgentPlan

        self._j_runner_context = j_runner_context
        self.__agent_plan = AgentPlan.model_validate_json(agent_plan_json)
        self.__resource_cache = ResourceCache(
            self.__agent_plan.resource_providers,
            self.__agent_plan.config,
            hook_bindings=self.__agent_plan.hook_bindings,
            can_initialize_resources=(
                (lambda: j_runner_context.canInitializeResources())
                if j_runner_context is not None
                else None
            ),
        )
        self.__resource_cache.set_java_resource_adapter(j_resource_adapter)
        # The operator is starting: MCP tools and prompts are discovered now, and
        # an unreachable server fails the start instead of the plan build.
        try:
            discover_mcp_resources(self.__resource_cache)
            if j_resource_adapter is None:
                self.__resource_cache.validate_hook_bindings()
        except Exception as failure:
            first_or_logged(
                failure_of(self.__resource_cache.close), failure, "MCP startup cleanup"
            )
            raise
        self.__config = self.__agent_plan.config
        # Resource caches for sub-agent scopes, keyed by unique scope identifier.
        self.__scoped_resource_caches: dict = {}
        self.executor = executor
        # Task lifecycle listeners the operator's callbacks fan out to,
        # registered via add_task_lifecycle_listener() (aligned with the Java
        # operator's taskLifecycleListeners).
        self.__task_lifecycle_listeners: list = []
        # The namespace of the task's current prepared phase, extracted eagerly
        # so no pemja reference is retained across calls. Replayed onto a
        # sub-agent handle materialized lazily during the action body — see
        # __observe_subagent_setup().
        self.__prepared_namespace: Any = None

    def set_long_term_memory(self, ltm: InternalBaseLongTermMemory) -> None:
        """Set long term memory instance to this context.

        Parameters
        ----------
        ltm : BaseLongTermMemory
            The long term memory to keep.
        """
        self.__ltm = ltm

    @override
    def register_timer(
        self, timer_id: str, delay: timedelta, event: Event, mode: TimerMode
    ) -> None:
        """Register a processing-time timer when the current Action completes."""
        if not isinstance(delay, timedelta) or delay < timedelta(0):
            msg = "Timer delay must be a non-negative timedelta"
            raise ValueError(msg)
        self._register_timer(
            timer_id, self._timer_millis(delay), event, mode, absolute=False
        )

    @override
    def register_timer_at(
        self, timer_id: str, deadline: datetime, event: Event, mode: TimerMode
    ) -> None:
        """Register a timezone-aware absolute processing-time deadline."""
        if not isinstance(deadline, datetime) or deadline.utcoffset() is None:
            msg = "Timer deadline must be a timezone-aware datetime"
            raise ValueError(msg)
        delta = deadline.astimezone(timezone.utc) - datetime(
            1970, 1, 1, tzinfo=timezone.utc
        )
        self._register_timer(
            timer_id, self._timer_millis(delta), event, mode, absolute=True
        )

    @staticmethod
    def _timer_millis(delta: timedelta) -> int:
        # Integer arithmetic avoids float rounding of large timestamps.
        return (delta.days * 86_400 + delta.seconds) * 1000 + (
            delta.microseconds + 999
        ) // 1000

    @override
    def register_event_time_timer(
        self, timer_id: str, timestamp: datetime, event: Event
    ) -> None:
        """Register an event-time timer that starts a new run."""
        if not isinstance(timestamp, datetime) or timestamp.utcoffset() is None:
            msg = "Timer deadline must be a timezone-aware datetime"
            raise ValueError(msg)
        delta = timestamp.astimezone(timezone.utc) - datetime(
            1970, 1, 1, tzinfo=timezone.utc
        )
        self._register_timer(
            timer_id,
            self._timer_millis(delta),
            event,
            TimerMode.TRIGGER_AFTER_CURRENT_RUN,
            absolute=True,
            event_time=True,
        )

    def _register_timer(
        self,
        timer_id: str,
        millis: int,
        event: Event,
        mode: TimerMode,
        *,
        absolute: bool,
        event_time: bool = False,
    ) -> None:
        self._check_timer_id(timer_id)
        if not isinstance(mode, TimerMode):
            msg = "Timer mode must be a TimerMode value"
            raise TypeError(msg)
        if not -(1 << 63) <= millis < (1 << 63):
            msg = "Timer time is outside the signed 64-bit millisecond range"
            raise ValueError(msg)
        if mode == TimerMode.TRIGGER_AFTER_CURRENT_RUN and event.attachments:
            msg = "Timer Events that start a new run cannot carry attachments"
            raise ValueError(msg)
        if mode == TimerMode.CURRENT_RUN_WAIT_FOR_TRIGGER:
            store_event_attachments(event, self)
        event_json = event.model_dump_json()
        if event_time:
            self._j_runner_context.registerEventTimeTimerJson(
                timer_id, millis, event_json
            )
        elif absolute:
            self._j_runner_context.registerTimerAtJson(
                timer_id, millis, event_json, mode.name
            )
        else:
            self._j_runner_context.registerTimerJson(
                timer_id, millis, event_json, mode.name
            )

    @staticmethod
    def _check_timer_id(timer_id: str) -> None:
        if not isinstance(timer_id, str) or not timer_id.strip():
            msg = "Timer ID must not be blank"
            raise ValueError(msg)

    @override
    def cancel_timer(self, timer_id: str) -> None:
        """Cancel a pending timer at Action completion."""
        self._check_timer_id(timer_id)
        self._j_runner_context.cancelTimer(timer_id)

    @override
    def send_event(self, event: Event) -> None:
        """Send an event to the agent for processing.

        All events are serialized as JSON and sent via ``sendEventJson``
        so that any language can reconstruct them.

        Parameters
        ----------
        event : Event
            The event to be processed by the agent system.
        """
        if event.get_type() == InputEvent.EVENT_TYPE:
            # Java rejects this as well, but its error would reach the caller only as
            # the cause of the RuntimeError raised below.
            action_name = self._j_runner_context.getActionName()
            msg = (
                f"Action '{action_name}' cannot send an InputEvent. The framework "
                "creates an InputEvent for each input record. To trigger another Action "
                "in the current run, send a custom Event instead, for example "
                'Event(type="retry").'
            )
            raise ValueError(msg)
        store_event_attachments(event, self)
        event_json = event.model_dump_json()
        try:
            self._j_runner_context.sendEventJson(event_json)
        except Exception as e:
            err_msg = (
                "Failed to send event '"
                + event.get_type()
                + "' to runner context: "
                + event_json
            )
            raise RuntimeError(err_msg) from e

    @override
    def has_resource(self, name: str, type: ResourceType) -> bool:
        self._j_runner_context.checkMailboxThread()
        return self.__active_resource_cache().has_resource(name, type)

    @override
    def get_chat_tool_resolver(self) -> ChatToolResolver:
        self._j_runner_context.checkMailboxThread()
        return self.__active_resource_cache().get_chat_tool_resolver()

    @override
    def get_chat_hooks(self, setup_name: str) -> ChatHookChain:
        self._j_runner_context.checkMailboxThread()
        return self.__active_resource_cache().get_chat_hooks(setup_name)

    @override
    def get_resource(
        self, name: str, type: ResourceType, metric_group: MetricGroup = None
    ) -> Resource:
        self._j_runner_context.checkMailboxThread()
        cache = self.__active_resource_cache()
        resource = cache.get_resource(name, type)
        # Bind metric group to the resource
        resource.set_metric_group(metric_group or self.action_metric_group)
        self.__observe_subagent_setup(resource)
        return resource

    def __scoped_entry(self, scope: str) -> tuple[Any, ResourceCache]:
        """Return the ``(plan, cache)`` pair for a pre-initialized scope."""
        entry = self.__scoped_resource_caches.get(scope)
        if entry is None:
            msg = f"Resource scope '{scope}' has not been initialized"
            raise KeyError(msg)
        return entry

    def __active_resource_cache(self) -> ResourceCache:
        """The resource cache in effect: the child plan's while inside a
        sub-agent call (so a child agent resolves its own resources, including
        any nested sub-agents), else the root plan's.
        """
        return self.get_resource_cache(self._j_runner_context.getActiveScopeName())

    def __active_plan(self) -> Any:
        """The plan in effect: the child plan's while inside a sub-agent call, else
        the root plan's.

        Mirrors the Java context's ``currentPlan()``: action-config lookups must
        resolve against the plan whose action is executing, so a child agent's
        action reads its own config instead of failing on the root plan, which
        does not carry that action.
        """
        scope = self._j_runner_context.getActiveScopeName()
        if scope is None:
            return self.__agent_plan
        return self.__scoped_entry(scope)[0]

    async def submit_subagent(
        self,
        setup: SubagentSetup,
        prompt: Any,
        session_id: str | None = None,
        call_id: str | None = None,
    ) -> SubagentFuture:
        """Delegate a registered setup to its runtime executor."""
        self._j_runner_context.checkMailboxThread()
        cache = self.__active_resource_cache()
        executor = cache.get_subagent_executor(setup)
        self.__observe_subagent_setup(setup, cache)
        return await executor.submit(self, prompt, session_id, call_id)

    def __observe_subagent_setup(
        self, resource: Any, cache: ResourceCache | None = None
    ) -> None:
        """Register execution state, including setups first resolved mid-action."""
        if not isinstance(resource, SubagentSetup):
            return
        executor = (cache or self.__active_resource_cache()).get_subagent_executor(
            resource
        )
        if any(executor is listener for listener in self.__task_lifecycle_listeners):
            return
        self.add_task_lifecycle_listener(executor)
        if self.__prepared_namespace is not None:
            executor.adopt_prepared_namespace(self.__prepared_namespace)

    def __capture_prepared_namespace(self, task: Any) -> None:
        """Record ``task``'s namespace as the id-assignment source, best-effort.

        A live ``ActionTask`` proxy always yields a namespace, extracted eagerly
        here (plain Python values, no pemja reference retained) so a sub-agent
        handle built later in the action body can adopt it — see
        __observe_subagent_setup(). The lifecycle-bridge fan-out is also
        exercised with opaque placeholder tasks that expose no accessor surface
        (see test_task_lifecycle_bridge); those carry no facts to mint a
        sub-agent identity from, so the capture yields nothing rather than
        raising, leaving the pure fan-out to forward them untouched.
        """
        from flink_agentic_streams.runtime.subagent_executor import Namespace

        try:
            self.__prepared_namespace = Namespace.from_task(task)
        except AttributeError:
            self.__prepared_namespace = None

    def get_resource_cache(self, scope: str | None = None) -> ResourceCache:
        """Select a cache at scope binding time, independently of any active action."""
        return self.__resource_cache if scope is None else self.__scoped_entry(scope)[1]

    def initialize_resource_scope(
        self, scope: str, plan_json: str, j_resource_adapter: Any
    ) -> ResourceCache:
        """Initialize a child resource scope and bind its Java resource adapter."""
        if scope in self.__scoped_resource_caches:
            return self.get_resource_cache(scope)
        from flink_agentic_streams.plan.agent_plan import AgentPlan

        scoped_plan = AgentPlan.model_validate_json(plan_json)
        # Match Java's child scopes: local resources override resources
        # shared by the root, including for nested sub-agents.
        cache = ResourceCache(
            scoped_plan.resource_providers,
            scoped_plan.config,
            parent=self.__resource_cache,
            hook_bindings=scoped_plan.hook_bindings,
            scope=scope,
        )
        cache.set_java_resource_adapter(j_resource_adapter)
        try:
            discover_mcp_resources(cache)
            if j_resource_adapter is None:
                cache.validate_hook_bindings()
        except Exception as failure:
            first_or_logged(failure_of(cache.close), failure, "MCP scope cleanup")
            raise
        self.__scoped_resource_caches[scope] = (scoped_plan, cache)
        return cache

    def eager_materialize(
        self, resource_type: str, scope: str | None = None
    ) -> Dict[str, Resource]:
        """Materialize every Python-owned resource of ``resource_type``.

        The Python-side counterpart of the Java ``ResourceCache.eagerMaterialize``:
        resources declared by Python providers are built, cached and closed here,
        so the Java side asks for them instead of building its own. Returns them
        keyed by resource name.

        ``scope`` identifies a pre-initialized sub-agent scope: the resources are
        then materialized from that child plan into the scope's cache -- the same
        one a child action resolves through at call time -- so an internal child's
        Python-owned resources are built against its own plan rather than the
        root plan, where they do not exist.
        """
        from flink_agentic_streams.plan.resource_provider import is_python_owned

        type_ = ResourceType(resource_type)
        if scope is None:
            plan = self.__agent_plan
            cache = self.__resource_cache
        else:
            plan, cache = self.__scoped_entry(scope)
        materialized = {}
        providers = (
            plan.resource_providers.get(type_, {}) if plan.resource_providers else {}
        )
        for name, provider in providers.items():
            if not is_python_owned(provider):
                # Java-owned resources are materialized by the Java resource cache.
                continue
            materialized[name] = cache.get_resource(name, type_)
            self.__observe_subagent_setup(materialized[name], cache)
        return materialized

    def add_task_lifecycle_listener(self, listener: Any) -> None:
        """Register a task lifecycle listener the operator's callbacks fan out to."""
        self.__task_lifecycle_listeners.append(listener)

    def notify_record_start(self, key: Any) -> None:
        """Fan out the operator's onRecordStart to the task lifecycle listeners."""
        for listener in self.__task_lifecycle_listeners:
            listener.on_record_start(key)

    def notify_action_prepared(self, task: Any) -> None:
        """Fan out the operator's onActionPrepared to the task lifecycle listeners."""
        self.__capture_prepared_namespace(task)
        for listener in self.__task_lifecycle_listeners:
            listener.on_action_prepared(task)

    def notify_action_started(self, task: Any) -> None:
        """Fan out the operator's onActionStarted to the task lifecycle listeners."""
        for listener in self.__task_lifecycle_listeners:
            listener.on_action_started(task)

    def notify_action_transferred(self, from_task: Any, to_task: Any) -> None:
        """Fan out the operator's onActionTransferred to the listeners."""
        # A transfer may retain the same task (a worker-to-mailbox handoff on the
        # parallel engine), so the next phase's namespace is left to its own
        # onActionPrepared rather than assumed to be the successor's here.
        self.__prepared_namespace = None
        for listener in self.__task_lifecycle_listeners:
            listener.on_action_transferred(from_task, to_task)

    def notify_action_finishing(self, task: Any) -> None:
        """Fan out the operator's onActionFinishing to the task lifecycle listeners."""
        self.__prepared_namespace = None
        for listener in self.__task_lifecycle_listeners:
            listener.on_action_finishing(task)

    def notify_action_finished(self, task: Any) -> None:
        """Fan out the operator's onActionFinished to the listeners."""
        for listener in self.__task_lifecycle_listeners:
            listener.on_action_finished(task)

    def notify_action_reused(self, task: Any) -> None:
        """Fan out the operator's onActionReused to the task lifecycle listeners."""
        self.__prepared_namespace = None
        for listener in self.__task_lifecycle_listeners:
            listener.on_action_reused(task)

    def notify_action_failed(self, task: Any, error: Any) -> None:
        """Fan out the operator's onActionFailed to the task lifecycle listeners."""
        from flink_agentic_streams.runtime.subagent_executor import Namespace

        try:
            failed_identity = Namespace.from_task(task).task_identity
        except Exception:
            # Placeholder tasks expose no accessor surface; nothing to unbind.
            failed_identity = None
        if (
            failed_identity is not None
            and self.__prepared_namespace is not None
            and self.__prepared_namespace.task_identity == failed_identity
        ):
            self.__prepared_namespace = None
        for listener in self.__task_lifecycle_listeners:
            # Guarded per listener, so one listener's failure neither starves the
            # remaining ones nor derails the failure being reported. Exception
            # rather than BaseException: a KeyboardInterrupt or SystemExit raised
            # here is not a listener bug, and swallowing it into a warning would
            # hide an operator's attempt to stop the process.
            try:
                listener.on_action_failed(task, error)
            except CancelledError:  # noqa: PERF203
                # CancelledError derives from Exception, so the guard below would
                # otherwise demote the caller's control flow to a warning.
                raise
            except Exception:
                # The warning is the whole report: `error` is a pemja proxy, so
                # nothing attached to it reaches the throwable Java rethrows.
                logger.warning("Task failure listener failed", exc_info=True)

    def notify_record_finished(self, key: Any) -> None:
        """Fan out the operator's onRecordFinished to the task lifecycle listeners."""
        for listener in self.__task_lifecycle_listeners:
            listener.on_record_finished(key)

    @property
    @override
    def action_config(self) -> Dict[str, Any]:
        """Get config of the action."""
        return self.__active_plan().get_action_config(
            self._j_runner_context.getActionName()
        )

    @override
    def get_action_config_value(self, key: str) -> Any:
        """Get config of the action."""
        return self.__active_plan().get_action_config_value(
            action_name=self._j_runner_context.getActionName(), key=key
        )

    @property
    @override
    def sensory_memory(self) -> FlinkMemoryObject:
        """Get the sensory memory object associated with this context.

        Returns:
        -------
        MemoryObject
            The sensory memory object that can be used to access and modify
            temporary state data.
        """
        try:
            return FlinkMemoryObject(
                MemoryType.SENSORY, self._j_runner_context.getSensoryMemory()
            )
        except Exception as e:
            err_msg = "Failed to get sensory memory of runner context"
            raise RuntimeError(err_msg) from e

    @property
    @override
    def short_term_memory(self) -> FlinkMemoryObject:
        """Get the short-term memory object associated with this context.

        Returns:
        -------
        MemoryObject
            The short-term memory object that can be used to access and modify
            temporary state data.
        """
        try:
            return FlinkMemoryObject(
                MemoryType.SHORT_TERM, self._j_runner_context.getShortTermMemory()
            )
        except Exception as e:
            err_msg = "Failed to get short-term memory of runner context"
            raise RuntimeError(err_msg) from e

    @property
    @override
    def long_term_memory(self) -> BaseLongTermMemory:
        return self.__ltm

    @property
    @override
    def agent_metric_group(self) -> FlinkMetricGroup:
        """Get the metric group for flink agents.

        Returns:
        -------
        FlinkMetricGroup
            The metric group shared across all actions.
        """
        return FlinkMetricGroup(self._j_runner_context.getAgentMetricGroup())

    @property
    @override
    def action_metric_group(self) -> FlinkMetricGroup:
        """Get the individual metric group dedicated for each action.

        Returns:
        -------
        FlinkMetricGroup
            The individual metric group specific to the current action.
        """
        return FlinkMetricGroup(self._j_runner_context.getActionMetricGroup())

    @override
    def report_execution_created(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None = None,
    ) -> None:
        self._j_runner_context.reportExecutionCreatedJson(
            execution_id,
            entity_type,
            entity_name,
            self._entity_metadata_json(entity_metadata),
        )

    @override
    def report_execution_started(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None = None,
    ) -> None:
        self._j_runner_context.reportExecutionStartedJson(
            execution_id,
            entity_type,
            entity_name,
            self._entity_metadata_json(entity_metadata),
        )

    @override
    def report_execution_started_at(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        timestamp: str,
    ) -> None:
        self._j_runner_context.reportExecutionStartedAtJson(
            execution_id,
            entity_type,
            entity_name,
            self._entity_metadata_json(entity_metadata),
            timestamp,
        )

    @override
    def report_execution_succeeded(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None = None,
    ) -> None:
        self._j_runner_context.reportExecutionSucceededJson(
            execution_id,
            entity_type,
            entity_name,
            self._entity_metadata_json(entity_metadata),
        )

    @override
    def report_execution_succeeded_at(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        timestamp: str,
    ) -> None:
        self._j_runner_context.reportExecutionSucceededAtJson(
            execution_id,
            entity_type,
            entity_name,
            self._entity_metadata_json(entity_metadata),
            timestamp,
        )

    @override
    def report_execution_failed(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        error: BaseException,
        problem_category: str | None = None,
    ) -> None:
        root_error = _root_cause(error)
        error_message = str(root_error)
        self._j_runner_context.reportExecutionFailedJson(
            execution_id,
            entity_type,
            entity_name,
            self._entity_metadata_json(entity_metadata),
            _error_type(root_error),
            error_message or None,
            problem_category,
        )

    @override
    def report_execution_failed_at(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        error: BaseException,
        problem_category: str | None,
        timestamp: str,
    ) -> None:
        root_error = _root_cause(error)
        error_message = str(root_error)
        self._j_runner_context.reportExecutionFailedAtJson(
            execution_id,
            entity_type,
            entity_name,
            self._entity_metadata_json(entity_metadata),
            _error_type(root_error),
            error_message or None,
            problem_category,
            timestamp,
        )

    @staticmethod
    def _entity_metadata_json(entity_metadata: Mapping[str, Any] | None) -> str:
        return json.dumps(dict(entity_metadata or {}))

    def _execute_sync_call(
        self,
        function_id: str,
        call: Callable[[], Any],
        *,
        pending: bool,
    ) -> Any:
        """Run the function or its reconciler and record the terminal outcome.

        A pending call already owns a journal entry. A completion-only call
        gets an entry when it finishes. The caller sees a recorded application
        exception both on the initial attempt and on replay.
        """
        result = None
        exception = None
        try:
            result = call()
        except BaseException as error:
            rethrow_fatal(error)
            exception = error

        self._record_call_completion(function_id, result, exception, pending=pending)
        if exception is not None:
            raise exception
        return result

    def _record_call_completion(
        self,
        function_id: str,
        result: Any,
        exception: BaseException | None,
        *,
        pending: bool,
    ) -> None:
        """Complete a reserved entry or append the outcome of a synchronous call.

        A result that cannot be serialized fails the call. A reserved entry
        stays pending on any serialization failure. For a completion-only call,
        the caller still receives the original exception if encoding it fails.

        Journal write failures propagate in both cases.
        """
        try:
            payloads = self._serialize_call_payloads(result, exception)
        except Exception as e:
            if pending or exception is None:
                raise
            # Preserve the original call failure if its exception cannot be recorded.
            logger.warning("Failed to record call completion: %s", e)
            return

        if pending:
            self._j_runner_context.finalizeCurrentCall(function_id, *payloads)
        else:
            self._j_runner_context.recordCallCompletion(function_id, *payloads)

    @staticmethod
    def _serialize_call_payloads(
        result: Any,
        exception: BaseException | None,
    ) -> tuple[bytes | None, bytes | None]:
        """Encode either a successful return value or a recorded exception."""
        if exception is not None:
            return None, serialize_durable_exception(exception)

        try:
            return cloudpickle.dumps(result), None
        except Exception as error:
            raise_if_framework_fault_or_cancellation(error)
            # A tool handler must not continue past a gap in the replay journal.
            msg = (
                f"The durable call result of type {type(result).__qualname__} "
                "cannot be pickled. Return a pickle-compatible result."
            )
            raise UncapturableException(msg) from error

    def _prepare_durable_call(
        self, function_id: str, *, reserve: bool
    ) -> _PersistedCallResult | None:
        """Match the next journal entry without advancing the cursor.

        A different ID invalidates the entire suffix. Persist that decision
        before running user code, including when the new call is interrupted.

        Async and reconcilable calls reserve a slot on a miss. Only an entry
        found during recovery can trigger reconciliation, so a new reservation
        returns None just like a completion-only miss.
        """
        java = self._j_runner_context
        saved = java.getCurrentCallResultFields()
        if saved is not None:
            saved_id, status, result, exception = saved
            if saved_id == function_id:
                return _PersistedCallResult(
                    status=status,
                    result_payload=bytes(result) if result is not None else None,
                    exception_payload=bytes(exception)
                    if exception is not None
                    else None,
                )
            logger.warning(
                "Durable call ID mismatch at index %d. "
                "Discarding this and all subsequent journal entries.",
                java.getCurrentCallIndex(),
            )
            java.clearCallResultsFromCurrentIndexAndPersist()

        if reserve:
            java.appendPendingCall(function_id)
        return None

    def _read_terminal_outcome(self, current: _PersistedCallResult) -> Outcome:
        """Decode a completed call for synchronous or asynchronous replay.

        A completed entry with no payload represents a successful None result.
        A decoding error belongs to this entry and surfaces as a failed outcome.
        """
        try:
            if current.exception_payload is not None:
                return Outcome.failure(
                    deserialize_durable_exception(current.exception_payload)
                )
            if current.result_payload is None:
                return Outcome.success(None)
            return Outcome.success(cloudpickle.loads(current.result_payload))
        except Exception as e:
            return Outcome.failure(e)

    @override
    def gather(self, *futures: AsyncFuture[Any]) -> AsyncFuture[list[Outcome]]:
        validate_futures(self, futures)
        return GatherAsyncFuture(self, futures)

    @override
    def durable_execute(
        self,
        func: Callable[[Any], Any],
        *args: Any,
        reconciler: Callable[[], Any] | None = None,
        durable_id: str | None = None,
        **kwargs: Any,
    ) -> Any:
        """Run a blocking call at the current position in the Action's journal.

        A matching completed entry supplies the return value or exception.
        A matching pending entry resumes through the reconciler if supplied,
        or runs the function again. A different ID invalidates this entry
        and all subsequent entries in the Action.

        Calls with a reconciler reserve an entry before invoking the function.
        Other calls normally record only their final outcome.
        """
        reconciler = _validate_reconciler_callable(reconciler)
        function_id = durable_identity_for_call(
            func, args, kwargs, durable_id=durable_id
        )
        saved = self._prepare_durable_call(function_id, reserve=reconciler is not None)
        if saved is not None and saved.status != "PENDING":
            # A replayed exception consumes its position just like a return value.
            self._j_runner_context.advanceCallIndexBy(1)
            outcome = self._read_terminal_outcome(saved)
            if outcome.error is not None:
                raise outcome.error
            return outcome.value

        # An interrupted async batch can leave a pending entry even when
        # this invocation has no reconciler.
        if saved is not None and reconciler is not None:
            call = reconciler
        else:
            call = partial(func, *args, **kwargs)
        return self._execute_sync_call(
            function_id, call, pending=saved is not None or reconciler is not None
        )

    @override
    def execute_async(
        self, func: Callable[..., Any], *args: Any, **kwargs: Any
    ) -> AsyncFuture[Any]:
        """Create an ordinary deferred call owned by this runner context."""
        return SingleAsyncFuture(self, func, args, kwargs)

    @override
    def chat(
        self,
        model: str,
        messages: list[ChatMessage],
        *,
        prompt_args: dict[str, Any] | None = None,
        output_schema: OutputSchema | None = None,
        user_context: dict[str, Any] | None = None,
        budget: ReActLoopBudget | None = None,
    ) -> DurableFuture[ChatResult]:
        """Create a lazy chat call driven by the operator's event scheduler."""
        return SubgraphFuture.chat(
            self,
            ChatRequestEvent(
                model,
                messages,
                prompt_args,
                output_schema,
                user_context=user_context,
                budget=budget,
            ),
        )

    @override
    def durable_chat_async(
        self, durable_id: str, prepare: Callable[[], Callable[[], Any]]
    ) -> DurableFuture[Any]:
        return SingleDurableFuture(self, durable_id, lambda: (prepare(), None))

    @override
    def durable_execute_async(
        self,
        func: Callable[[Any], Any],
        *args: Any,
        reconciler: Callable[[], Any] | None = None,
        durable_id: str | None = None,
        **kwargs: Any,
    ) -> DurableFuture[Any]:
        """Create a durable future for a call on the worker pool.

        The call ID is fixed when the future is created. The first await,
        either directly or through gather, reserves the call's position or
        replays its saved outcome. A future that is never awaited creates
        no journal entry.

        Keep argument values stable until the call runs. The worker receives
        the original objects.
        """
        reconciler = _validate_reconciler_callable(reconciler)
        function_id = durable_identity_for_call(
            func, args, kwargs, durable_id=durable_id
        )
        return SingleDurableFuture(
            self,
            function_id,
            lambda: (partial(func, *args, **kwargs), reconciler),
        )

    @property
    @override
    def config(self) -> ReadableConfiguration:
        """Get the readable configuration for flink agents.

        Returns:
        -------
        ReadableConfiguration
            The configuration for flink agents.
        """
        if hasattr(self, "_FlinkRunnerContext__config"):
            return self.__config
        return self.__agent_plan.config

    @override
    def close(self) -> None:
        ltm = self.__ltm
        self.__ltm = None

        first_failure = failure_of(ltm.close) if ltm is not None else None

        # Child resources may still depend on inherited resources during close.
        scoped_caches = self.__scoped_resource_caches
        self.__scoped_resource_caches = {}
        for scoped in scoped_caches.values():
            first_failure = first_or_logged(
                failure_of(scoped[1].close),
                first_failure,
                "sub-agent scope resource cache",
            )

        resource_cache = self.__resource_cache
        self.__resource_cache = None
        first_failure = first_or_logged(
            failure_of(resource_cache.close) if resource_cache is not None else None,
            first_failure,
            "runner context resource cache",
        )

        if first_failure is not None:
            raise first_failure


def create_flink_runner_context(
    j_runner_context: Any,
    agent_plan_json: str,
    executor: AsyncThreadPool,
    j_resource_adapter: Any,
) -> FlinkRunnerContext:
    """Create the Python runtime and its root cache."""
    return FlinkRunnerContext(
        j_runner_context, agent_plan_json, executor, j_resource_adapter
    )


def initialize_long_term_memory(
    ctx: FlinkRunnerContext, job_identifier: str
) -> Mem0LongTermMemory | None:
    """Resolve memory dependencies only after both resource caches are bound."""
    ltm = _init_long_term_memory(ctx, job_identifier)
    if ltm is not None:
        ctx.set_long_term_memory(ltm)
    return ltm


def _init_long_term_memory(
    ctx: FlinkRunnerContext, job_id: str
) -> Mem0LongTermMemory | None:
    """Build a :class:`Mem0LongTermMemory` from ``LongTermMemoryOptions``,
    or return ``None`` if any of the three LTM resource options is missing.
    """
    chat_model_name = ctx.config.get(LongTermMemoryOptions.Mem0.CHAT_MODEL_SETUP)
    embedding_model_name = ctx.config.get(
        LongTermMemoryOptions.Mem0.EMBEDDING_MODEL_SETUP
    )
    vector_store_name = ctx.config.get(LongTermMemoryOptions.Mem0.VECTOR_STORE)
    if (
        chat_model_name is None
        or embedding_model_name is None
        or vector_store_name is None
    ):
        return None
    return Mem0LongTermMemory(
        ctx=ctx,
        job_id=job_id,
        chat_model_name=chat_model_name,
        embedding_model_name=embedding_model_name,
        vector_store_name=vector_store_name,
        mailbox_thread_checker=lambda: ctx._j_runner_context.checkMailboxThread(),
    )


def flink_runner_context_switch_action_context(
    ctx: FlinkRunnerContext,
    key: int,
) -> None:
    """Switch the context of the flink runner context.

    The ctx is reused across keyed partitions, the context related to
    specific key should be switched when process new action.
    """
    if ctx.long_term_memory is not None:
        ctx.long_term_memory.switch_context(str(key))


def close_flink_runner_context(
    ctx: FlinkRunnerContext,
) -> None:
    """Clean up the resources kept by the flink runner context."""
    ctx.close()


def get_resource_cache(ctx: FlinkRunnerContext) -> ResourceCache:
    """Bind the root adapter before Java starts resolving Python resources."""
    return ctx.get_resource_cache()


def initialize_resource_scope(
    ctx: FlinkRunnerContext,
    scope: str,
    plan_json: str,
    j_resource_adapter: Any,
) -> ResourceCache:
    """Bind the child adapter to the same cache used by Python actions."""
    return ctx.initialize_resource_scope(scope, plan_json, j_resource_adapter)


def eager_materialize(
    ctx: FlinkRunnerContext,
    resource_type: str,
    scope: str | None = None,
) -> Dict[str, Resource]:
    """Java entry: materialize the Python-owned resources of ``resource_type``.

    ``scope`` identifies a pre-initialized sub-agent scope, so an internal
    child's Python-owned resources are materialized against its own plan.
    """
    return ctx.eager_materialize(resource_type, scope)


def add_task_lifecycle_listener(ctx: FlinkRunnerContext, listener: Any) -> bool:
    """Java entry: register a Python object as a task lifecycle listener.

    Returns whether it observes the lifecycle, so the Java side knows whether the
    Python runtime has anything to be notified about.
    """
    if isinstance(listener, SubagentSetup):
        # eager_materialize registered its executor before returning the resource.
        return True
    if not isinstance(listener, TaskLifecycleListener):
        return False
    ctx.add_task_lifecycle_listener(listener)
    return True


def notify_record_start(ctx: FlinkRunnerContext, key: Any) -> None:
    """Java entry: forward onRecordStart to the Python task lifecycle listeners."""
    ctx.notify_record_start(key)


def notify_action_prepared(ctx: FlinkRunnerContext, task: Any) -> None:
    """Java entry: forward onActionPrepared to the Python task lifecycle listeners."""
    ctx.notify_action_prepared(task)


def notify_action_started(ctx: FlinkRunnerContext, task: Any) -> None:
    """Java entry: forward onActionStarted to the Python task lifecycle listeners."""
    ctx.notify_action_started(task)


def notify_action_transferred(
    ctx: FlinkRunnerContext, from_task: Any, to_task: Any
) -> None:
    """Java entry: forward onActionTransferred to the Python listeners."""
    ctx.notify_action_transferred(from_task, to_task)


def notify_action_finishing(ctx: FlinkRunnerContext, task: Any) -> None:
    """Java entry: forward onActionFinishing to the Python task lifecycle listeners."""
    ctx.notify_action_finishing(task)


def notify_action_finished(ctx: FlinkRunnerContext, task: Any) -> None:
    """Java entry: forward onActionFinished to the Python listeners."""
    ctx.notify_action_finished(task)


def notify_action_reused(ctx: FlinkRunnerContext, task: Any) -> None:
    """Java entry: forward onActionReused to the Python task lifecycle listeners."""
    ctx.notify_action_reused(task)


def notify_action_failed(ctx: FlinkRunnerContext, task: Any, error: Any) -> None:
    """Java entry: forward onActionFailed to the Python task lifecycle listeners."""
    ctx.notify_action_failed(task, error)


def notify_record_finished(ctx: FlinkRunnerContext, key: Any) -> None:
    """Java entry: forward onRecordFinished to the Python task lifecycle listeners."""
    ctx.notify_record_finished(key)


_ASYNC_POOL_ID = itertools.count(1)
"""Process-unique pool ids keeping multiple async executors distinguishable."""


def create_async_thread_pool(max_workers: int | None) -> AsyncThreadPool:
    """Used to create a thread pool to execute asynchronous
    code block in action.

    Worker threads are named ``flink-agents-python-async-<pool-id>_<worker-id>``
    (the default ``ThreadPoolExecutor-N_M`` names make Flink Agents workers hard
    to attribute in TaskManager thread dumps and profiler output).
    """
    logging.info(
        f"Initialize fixed thread pool for async task with {max_workers} threads"
    )
    return AsyncThreadPool(
        max_workers=max_workers or os.cpu_count() * 2,
        thread_name_prefix=f"flink-agents-python-async-{next(_ASYNC_POOL_ID)}",
    )


def close_async_thread_pool(executor: AsyncThreadPool) -> None:
    """Used to close the thread pool."""
    executor.shutdown(cancel_futures=True)
