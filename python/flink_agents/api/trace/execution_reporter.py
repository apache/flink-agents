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
from abc import ABC, abstractmethod
from collections.abc import Callable, Mapping
from typing import TYPE_CHECKING, Annotated, Any
from uuid import uuid4

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.stability import Experimental, experimental

if TYPE_CHECKING:
    from flink_agents.api.runner_context import RunnerContext

logger = logging.getLogger(__name__)

_EMPTY_METADATA: Mapping[str, Any] = {}


@experimental(since=V1_0_0)
class ExecutionEntityTypes:
    """Shared entity type names for observing Actions and calls within Actions."""

    AGENT_RUN: Annotated[str, Experimental(since=V1_0_0)] = "agent_run"
    ACTION = "action"
    LLM = "llm"
    PARSER = "parser"
    TOOL = "tool"
    SUBAGENT = "subagent"


@experimental(since=V1_0_0)
class ExecutionProblemCategories:
    """Shared low-cardinality failure categories for Actions and their calls."""

    FRAMEWORK_EXECUTION_FAILED: Annotated[str, Experimental(since=V1_0_0)] = (
        "framework_execution_failed"
    )
    ACTION_EXECUTION_FAILED = "action_execution_failed"
    MODEL_CALL_FAILED = "model_call_failed"
    MODEL_OUTPUT_PARSE_ERROR = "model_output_parse_error"
    TOOL_CALL_FAILED = "tool_call_failed"


@experimental(since=V1_0_0)
class ExecutionReporter(ABC):
    """Report the creation, start, and outcome of calls within the current Action.

    A reported execution is one call, such as an LLM request, parser invocation,
    Tool call, or Subagent call. The caller supplies a non-blank execution ID
    unique to that call and reuses it in every report, including across awaits.
    Retries are separate calls with separate IDs. Entity type and name remain
    stable for the call; metadata describes the observation and does not identify
    the call. Each report carries only the metadata supplied for that observation.
    Reporting does not merge metadata across reports with the same execution ID.
    Metadata should remain small, structured, and serializable.

    The runtime reserves ``agent_run`` for the operator.
    Implementations decide how reports are consumed or ignored.
    """

    def report_execution_created(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None = None,
    ) -> None:
        """Report that a call has been created but has not necessarily started.

        This optional report can describe a call prepared separately from its
        invocation. The default implementation ignores it. A later start,
        success, or failure report is not guaranteed; missing reports do not
        establish whether the call ran.
        """
        return None

    @abstractmethod
    def report_execution_started(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None = None,
    ) -> None:
        """Report that a call made within the current Action started."""

    def report_execution_started_at(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        timestamp: str,
    ) -> None:
        """Report that a call started at the supplied timestamp.

        Implementations that do not retain the supplied timestamp may use their
        observation time.
        """
        self.report_execution_started(
            execution_id, entity_type, entity_name, entity_metadata
        )

    @abstractmethod
    def report_execution_succeeded(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None = None,
    ) -> None:
        """Report that a call completed successfully.

        The execution ID, entity type, and name must match any creation or start
        report for the call.
        """

    def report_execution_succeeded_at(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        timestamp: str,
    ) -> None:
        """Report that a call completed successfully at the supplied timestamp.

        Implementations that do not retain the supplied timestamp may use their
        observation time.
        """
        self.report_execution_succeeded(
            execution_id, entity_type, entity_name, entity_metadata
        )

    @abstractmethod
    def report_execution_failed(
        self,
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        error: BaseException,
        problem_category: str | None = None,
    ) -> None:
        """Report that a call failed.

        The execution ID, entity type, and name must match any creation or start
        report for the call. The problem category should be a stable,
        low-cardinality classification.
        """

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
        """Report that a call failed at the supplied timestamp.

        Implementations that do not retain the supplied timestamp may use their
        observation time.
        """
        self.report_execution_failed(
            execution_id,
            entity_type,
            entity_name,
            entity_metadata,
            error,
            problem_category,
        )


@experimental(since=V1_0_0)
class ExecutionReporters:
    """Report calls within an Action through ExecutionReporter when available.

    The reserved type ``agent_run`` raises ValueError before report delivery.
    Contexts without this capability and failures in reporting are ignored.
    Creation and start helpers allocate an execution ID when omitted and always
    return it, even when the report is ignored. Pass that ID to later reports
    about the same call.
    """

    @staticmethod
    def created(
        ctx: "RunnerContext",
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None = None,
        *,
        execution_id: str | None = None,
    ) -> str:
        """Report a call's creation and return its supplied or newly allocated ID."""
        if execution_id is None:
            execution_id = str(uuid4())
        ExecutionReporters._report(
            ctx,
            entity_type,
            lambda reporter: reporter.report_execution_created(
                execution_id,
                entity_type,
                entity_name,
                entity_metadata or _EMPTY_METADATA,
            ),
        )
        return execution_id

    @staticmethod
    def started(
        ctx: "RunnerContext",
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None = None,
        *,
        execution_id: str | None = None,
    ) -> str:
        """Report a call's start and return its supplied or newly allocated ID."""
        if execution_id is None:
            execution_id = str(uuid4())
        ExecutionReporters._report(
            ctx,
            entity_type,
            lambda reporter: reporter.report_execution_started(
                execution_id,
                entity_type,
                entity_name,
                entity_metadata or _EMPTY_METADATA,
            ),
        )
        return execution_id

    @staticmethod
    def started_at(
        ctx: "RunnerContext",
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        timestamp: str,
        *,
        execution_id: str | None = None,
    ) -> str:
        """Report a call's start time and return its supplied or newly allocated ID."""
        if execution_id is None:
            execution_id = str(uuid4())
        ExecutionReporters._report(
            ctx,
            entity_type,
            lambda reporter: reporter.report_execution_started_at(
                execution_id,
                entity_type,
                entity_name,
                entity_metadata or _EMPTY_METADATA,
                timestamp,
            ),
        )
        return execution_id

    @staticmethod
    def succeeded(
        ctx: "RunnerContext",
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None = None,
    ) -> None:
        """Report that a call succeeded if the context supports reporting."""
        ExecutionReporters._report(
            ctx,
            entity_type,
            lambda reporter: reporter.report_execution_succeeded(
                execution_id,
                entity_type,
                entity_name,
                entity_metadata or _EMPTY_METADATA,
            ),
        )

    @staticmethod
    def succeeded_at(
        ctx: "RunnerContext",
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        timestamp: str,
    ) -> None:
        """Report a call's success time if the context supports reporting."""
        ExecutionReporters._report(
            ctx,
            entity_type,
            lambda reporter: reporter.report_execution_succeeded_at(
                execution_id,
                entity_type,
                entity_name,
                entity_metadata or _EMPTY_METADATA,
                timestamp,
            ),
        )

    @staticmethod
    def failed(
        ctx: "RunnerContext",
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        error: BaseException,
        problem_category: str | None = None,
    ) -> None:
        """Report that a call failed if the context supports reporting."""
        ExecutionReporters._report(
            ctx,
            entity_type,
            lambda reporter: reporter.report_execution_failed(
                execution_id,
                entity_type,
                entity_name,
                entity_metadata or _EMPTY_METADATA,
                error,
                problem_category,
            ),
        )

    @staticmethod
    def failed_at(
        ctx: "RunnerContext",
        execution_id: str,
        entity_type: str,
        entity_name: str,
        entity_metadata: Mapping[str, Any] | None,
        error: BaseException,
        problem_category: str | None,
        timestamp: str,
    ) -> None:
        """Report a call's failure time if the context supports reporting."""
        ExecutionReporters._report(
            ctx,
            entity_type,
            lambda reporter: reporter.report_execution_failed_at(
                execution_id,
                entity_type,
                entity_name,
                entity_metadata or _EMPTY_METADATA,
                error,
                problem_category,
                timestamp,
            ),
        )

    @staticmethod
    def _report(
        ctx: "RunnerContext",
        entity_type: str,
        report: Callable[[ExecutionReporter], None],
    ) -> None:
        if entity_type == ExecutionEntityTypes.AGENT_RUN:
            msg = "Entity type 'agent_run' is reserved for the runtime."
            raise ValueError(msg)
        if not isinstance(ctx, ExecutionReporter):
            return
        try:
            report(ctx)
        except Exception:
            logger.debug("Execution reporting failed and was ignored.", exc_info=True)
