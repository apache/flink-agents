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
#  limitations under the License.
#################################################################################
import json
import logging
from abc import ABC, abstractmethod
from dataclasses import dataclass
from datetime import timedelta
from enum import Enum
from typing import TYPE_CHECKING, Annotated, Any, Callable, final

from pydantic import BaseModel, field_validator, model_validator

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.duration import parse_duration
from flink_agentic_streams.api.resource import (
    JavaResourceDescriptor,
    Resource,
    ResourceDescriptor,
    ResourceType,
)
from flink_agentic_streams.api.runner_context import AsyncFuture
from flink_agentic_streams.api.stability import Internal, experimental, internal

if TYPE_CHECKING:
    from flink_agentic_streams.api.agents.agent import Agent
    from flink_agentic_streams.api.runner_context import RunnerContext

_LOG = logging.getLogger(__name__)


def _input_schema_from(input_type: type) -> str | None:
    """Render the schema of ``input_type``, or None when it states no shape.

    ``object`` is what a sub-agent declares when it declares none, and it has no
    fields for a model to build a call from. A type that is not a pydantic model
    is refused rather than dropped: it is a declaration mistake, and the caller
    has two ways to fix it.

    Args:
        input_type: The declared type of the arguments.

    Returns:
        The schema as a JSON string, the form the cross-language plan carries,
        or None when the type states no shape.

    Raises:
        TypeError: If ``input_type`` is not a pydantic model, or has no JSON
            Schema.
    """
    if input_type is object:
        return None
    if not (isinstance(input_type, type) and issubclass(input_type, BaseModel)):
        msg = (
            f"Sub-agent input type {input_type} is not supported. Declare a"
            " pydantic BaseModel, or declare an input schema explicitly."
        )
        raise TypeError(msg)
    try:
        schema = input_type.model_json_schema()
    except Exception as e:
        msg = (
            f"Sub-agent input type {input_type.__module__}"
            f".{input_type.__qualname__} cannot be rendered as a JSON Schema, so"
            " it cannot be declared to a chat model. Declare an input schema"
            " explicitly, or use an input type whose fields are all"
            f" JSON-Schema-renderable. Rendering it reported: {e}"
        )
        raise TypeError(msg) from e
    return json.dumps(schema)


@experimental(since=V1_0_0)
@dataclass
class SubagentResult:
    """Outcome of a sub-agent call issued through :class:`SubagentSetup`.

    A successful outcome carries a JSON-serializable ``result``, and a failed
    one carries a serializable ``error_message``.

    Implementations capture their internal failures into a result through
    :meth:`error` instead of raising, so callers inspect ``success`` rather
    than catching. Because the failure is carried as a message rather than a
    live exception, the whole result can be persisted through durable
    execution and survive a failover.
    """

    success: bool
    result: Any = None
    error_message: str | None = None

    @staticmethod
    def ok(result: Any) -> "SubagentResult":
        """Create a successful result carrying ``result``."""
        return SubagentResult(success=True, result=result)

    @staticmethod
    def error(error: BaseException | str) -> "SubagentResult":
        """Create a failed result from an exception or a plain message.

        For an exception the exception's type and message are stored as a
        serializable string so the result can survive durable execution. The
        full stack trace is logged here rather than persisted, keeping the
        durable payload bounded.
        """
        if isinstance(error, BaseException):
            _LOG.warning(
                "Sub-agent call failed; persisting the exception summary.",
                exc_info=(
                    type(error),
                    error,
                    error.__traceback__,
                ),
            )
            message = f"{type(error).__name__}: {error}"
        else:
            message = error
        return SubagentResult(success=False, error_message=message)

    @property
    def exception(self) -> Exception | None:
        """Reconstruct an exception carrying the stored summary; None on success."""
        return None if self.success else RuntimeError(self.error_message)


@experimental(since=V1_0_0)
@dataclass(frozen=True)
class SubagentCall:
    """Deferred subagent execution with optional reconciliation of pending calls.

    The framework supplies the durable identity and result serialization. A terminal
    recorded outcome skips both callbacks; a pending call uses ``reconciler`` when
    supplied, otherwise repeats ``call``.
    """

    call: Callable[[], SubagentResult]
    reconciler: Callable[[], SubagentResult] | None = None


@experimental(since=V1_0_0)
class SubagentFuture(AsyncFuture[SubagentResult]):
    """Handle for one sub-agent invocation, identified by the
    ``(session_id, call_id)`` pair that keys the invocation.
    """

    @internal
    def __init__(self, session_id: str, call_id: str) -> None:
        """Initialize with the invocation identity."""
        super().__init__()
        self._session_id = session_id
        self._call_id = call_id

    @property
    def session_id(self) -> str:
        """The session this invocation belongs to."""
        return self._session_id

    @property
    def call_id(self) -> str:
        """The id of this invocation within its session."""
        return self._call_id

    @property
    @internal
    def identity(self) -> str:
        """The ``session_id#call_id`` string keying this invocation."""
        return f"{self._session_id}#{self._call_id}"

    @abstractmethod
    def done(self) -> bool:
        """Whether the invocation has been resolved."""

    def cancel(self) -> None:
        """Request cancellation of the invocation."""

    @abstractmethod
    def combine(self, *others: "SubagentFuture") -> "SubagentFutures":
        """Group this handle with others to be resolved together."""

    @abstractmethod
    def __await__(self) -> Any:
        """Resolve the invocation, waiting until it reaches a terminal state.

        Comprehensible sub-agent failures return a failed :class:`SubagentResult`;
        system-level exceptions, cancellation and interruption propagate.

        Do not retry an await that raises. Any retry belongs inside its implementation.
        Successful repeated awaits may return the cached result. The built-in deferred
        and async handles release their pending-call registration when the await
        exits, including exceptionally, so
        callers need no extra cleanup after handling an await failure.
        """

    def _resolve(self) -> Any:
        message = "SubagentFuture implementations must provide __await__"
        raise NotImplementedError(message)


@experimental(since=V1_0_0)
class SubagentFutures(ABC):
    """A group of sub-agent handles to be resolved together.

    A group is not itself an invocation and carries no
    ``(session_id, call_id)`` identity.
    """

    @abstractmethod
    def done(self) -> bool:
        """Whether every handle in the group has been resolved."""

    def cancel(self) -> None:  # noqa: B027 - deliberate no-op default
        """Propagate the cancellation request to every handle in the group."""

    @abstractmethod
    def combine(self, *others: "SubagentFuture") -> "SubagentFutures":
        """Add more handles to the group."""

    @abstractmethod
    def __await__(self) -> Any:
        """Resolve every handle in the group and return their outcomes in the
        order the handles were added. Like awaiting a single handle, failures
        surface through failed :class:`SubagentResult`s.
        """


@experimental(since=V1_0_0)
class SubagentSetup(Resource):
    """Caller-facing definition of a sub-agent, registered as an AGENT resource.

    Attributes:
    ----------
    description : str
        Tells a caller what this sub-agent is for, so that it can decide
        whether to delegate to it. This is routing information for the caller,
        not an instruction for the sub-agent itself.
    input_schema : str | None
        JSON Schema of the arguments this sub-agent accepts, as declared
        explicitly. Derived from :meth:`input_type` when it is not, and left
        ``None`` when neither says anything a model could build a call from; a
        chat model rejects such a sub-agent at setup time rather than calling
        it with no arguments.
    """

    description: str = ""
    input_schema: str | None = None

    @field_validator("input_schema")
    @classmethod
    def __check_input_schema(cls, input_schema: str | None) -> str | None:
        if input_schema is not None and not input_schema.strip():
            msg = "Sub-agent input schema must not be blank."
            raise ValueError(msg)
        return input_schema

    @model_validator(mode="after")
    def __derive_input_schema(self) -> "SubagentSetup":
        """Fill an undeclared schema from the input type.

        Filled at construction rather than read on demand, so that what a caller
        reads off this setup and what the plan carries are the same schema.
        """
        if self.input_schema is None:
            self.input_schema = _input_schema_from(type(self).input_type())
        return self

    @classmethod
    def input_type(cls) -> type:
        """The type of the arguments this sub-agent accepts.

        Override to type the arguments instead of spelling out their schema;
        :class:`object`, the default, states no shape, which leaves the
        sub-agent undeclared to a chat model unless an input schema is given.
        """
        return object

    @classmethod
    def result_type(cls) -> type:
        """The type the result is converted to before it is reported back.

        Override to state the shape of a result that is not already
        JSON-compatible, or to narrow a wider one; :class:`object`, the
        default, reports the result as it arrived.
        """
        return object

    @classmethod
    def resource_type(cls) -> ResourceType:
        """Return resource type of class."""
        return ResourceType.AGENT

    @final
    async def submit(
        self,
        ctx: "RunnerContext",
        prompt: Any,
        session_id: str | None = None,
        call_id: Annotated[str | None, Internal()] = None,
    ) -> SubagentFuture:
        """Issue one invocation and return its handle.

        Declared ``async`` to reserve the ability to await while the request
        is being issued, so that one calling form holds whether or not an
        implementation has anything to await.

        Without ids, the runtime assigns the identity and starts a
        fresh conversation. This is the preferred form.

        Pass ``session_id`` to continue the conversation of an earlier
        invocation. The session id is available on the handle returned by
        that invocation. Whether a conversation can be continued across
        actions is up to the concrete implementation.

        The complete ``(session_id, call_id)`` identity is reserved for
        implementation use.
        """
        return await ctx.submit_subagent(self, prompt, session_id, call_id)


@experimental(since=V1_0_0)
class BaseDeferredSubagentSetup(SubagentSetup, ABC):
    """External sub-agent whose request runs when its handle is awaited."""

    @abstractmethod
    def prepare(
        self, ctx: "RunnerContext", prompt: Any, session_id: str, call_id: str
    ) -> SubagentCall:
        """Prepare execution and optional recovery logic on the mailbox thread.

        The returned call runs on an async worker. Recorded outcomes skip
        preparation; pending recovery may repeat it. Provide a reconciler or make
        the call idempotent to avoid duplicate side effects.
        """


@experimental(since=V1_0_0)
class RunStatus:
    """Remote run status; result payloads are fetched separately."""

    class State(Enum):
        """Lifecycle of the remote run."""

        NOT_STARTED = "not_started"
        RUNNING = "running"
        COMPLETED = "completed"
        FAILED = "failed"

    def __init__(self, state: "RunStatus.State", error: str | None = None) -> None:
        """Initialize with the lifecycle state and the optional error."""
        self._state = state
        self._error = error

    @staticmethod
    def not_started() -> "RunStatus":
        """The service has no record of the run."""
        return RunStatus(RunStatus.State.NOT_STARTED)

    @staticmethod
    def running() -> "RunStatus":
        """The run is in progress."""
        return RunStatus(RunStatus.State.RUNNING)

    @staticmethod
    def completed() -> "RunStatus":
        """The run finished successfully."""
        return RunStatus(RunStatus.State.COMPLETED)

    @staticmethod
    def failed(error: str) -> "RunStatus":
        """The run failed, carrying the error message."""
        return RunStatus(RunStatus.State.FAILED, error)

    @property
    def state(self) -> "RunStatus.State":
        """The lifecycle state of the remote run."""
        return self._state

    @property
    def error(self) -> str | None:
        """The error message of a failed run; None otherwise."""
        return self._error


@experimental(since=V1_0_0)
class BaseAsyncSubagentSetup(SubagentSetup, ABC):
    """External sub-agent with separate submit, status, and result operations.

    Submit, fetch, and recovery run on async workers. Status queries may also
    run on the action thread; cancellation runs on the action thread. Clients
    must support concurrent calls. Submissions and cancellations must be
    idempotent for the same session and call IDs.
    """

    status_poll_interval: timedelta = timedelta(milliseconds=500)

    @field_validator("status_poll_interval", mode="before")
    @classmethod
    @internal
    def validate_poll_interval(cls, value: Any) -> timedelta:
        """Parse a non-negative polling interval."""
        interval = parse_duration(value)
        if interval < timedelta(0):
            msg = "status_poll_interval must not be negative."
            raise ValueError(msg)
        return interval

    @abstractmethod
    def call_submit_request(self, session_id: str, call_id: str, prompt: Any) -> None:
        """Start the remote run; exceptions propagate to the submit caller."""

    @abstractmethod
    def call_query_status(self, session_id: str, call_id: str) -> RunStatus:
        """Read status without modifying the run.

        Report service failures as a failed status; exceptions propagate.
        """

    @abstractmethod
    def call_fetch_result(self, session_id: str, call_id: str) -> SubagentResult:
        """Fetch a completed run's result with an idempotent read.

        Report service failures in SubagentResult; exceptions propagate.
        """

    def reconcile_submit_request(
        self, session_id: str, call_id: str, prompt: Any
    ) -> None:
        """Recover an uncertain submission, submitting only if not started."""
        state = self.call_query_status(session_id, call_id).state
        if state == RunStatus.State.NOT_STARTED:
            self.call_submit_request(session_id, call_id, prompt)
        elif state not in (
            RunStatus.State.RUNNING,
            RunStatus.State.COMPLETED,
            RunStatus.State.FAILED,
        ):
            msg = f"Unknown run state: {state}"
            raise ValueError(msg)

    def call_cancel_request(self, session_id: str, call_id: str) -> None:
        """Cancel the remote run idempotently. Defaults to a no-op."""


INTERNAL_SUBAGENT_SETUP_CLASS: Annotated[str, Internal()] = (
    "org.apache.flink.agenticstreams.runtime.subagent.InternalSubagentSetup"
)


@experimental(since=V1_0_0)
class InternalSubagentResourceDescriptorBuilder:
    """Build an ordinary resource descriptor declaring an internal child agent."""

    def __init__(self) -> None:
        """Start an internal sub-agent descriptor declaration."""
        self._agent = None
        self._description = ""
        self._input_type = None
        self._input_schema = None

    def agent(self, agent: "Agent") -> "InternalSubagentResourceDescriptorBuilder":
        """Set the child agent to compile."""
        from flink_agentic_streams.api.agents.agent import Agent

        if not isinstance(agent, Agent):
            msg = "An internal sub-agent requires an Agent"
            raise TypeError(msg)
        self._agent = agent
        return self

    def description(
        self, description: str
    ) -> "InternalSubagentResourceDescriptorBuilder":
        """Describe when the caller should delegate to this agent."""
        if not isinstance(description, str):
            msg = "description must be a string"
            raise TypeError(msg)
        self._description = description
        return self

    def input_type(
        self, input_type: type
    ) -> "InternalSubagentResourceDescriptorBuilder":
        """Derive the input schema from a Pydantic model."""
        if not isinstance(input_type, type):
            msg = "input_type must be a type"
            raise TypeError(msg)
        self._input_type = input_type
        return self

    def input_schema(self, schema: str) -> "InternalSubagentResourceDescriptorBuilder":
        """Declare the input JSON schema explicitly."""
        if not isinstance(schema, str) or not schema.strip():
            msg = "Sub-agent input schema must not be blank"
            raise ValueError(msg)
        self._input_schema = schema
        return self

    def build(self) -> ResourceDescriptor:
        """Return a descriptor whose Agent is compiled by the parent plan."""
        if self._agent is None:
            msg = "An internal sub-agent requires an Agent"
            raise ValueError(msg)
        if self._input_type is not None and self._input_schema is not None:
            msg = "Declare either input_type or input_schema, not both"
            raise ValueError(msg)
        schema = self._input_schema
        if self._input_type is not None:
            schema = _input_schema_from(self._input_type)
            if schema is None:
                msg = "Sub-agent input_type must describe an object"
                raise ValueError(msg)
        arguments = {"agent": self._agent, "description": self._description}
        if schema is not None:
            arguments["input_schema"] = schema
        return JavaResourceDescriptor(
            clazz=INTERNAL_SUBAGENT_SETUP_CLASS, arguments=arguments
        )
