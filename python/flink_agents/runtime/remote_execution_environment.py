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
import os
from typing import TYPE_CHECKING, Any, Callable, Dict

if TYPE_CHECKING:
    from flink_agents.api.yaml.specs import OperatorSpec

import cloudpickle
from pyflink.common.typeinfo import (
    ExternalTypeInfo,
    PickledBytesTypeInfo,
    RowTypeInfo,
)
from pyflink.datastream import (
    DataStream,
    KeyedStream,
    KeySelector,
    StreamExecutionEnvironment,
)
from pyflink.table import Schema, StreamTableEnvironment, Table
from pyflink.util.java_utils import invoke_method

from flink_agents.api.agents.agent import Agent
from flink_agents.api.execution_environment import (
    AgentBuilder,
    AgentsExecutionEnvironment,
)
from flink_agents.api.resource import ResourceType
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.configuration import AgentConfiguration
from flink_agents.runtime.agent_config_loader import load_agent_configuration
from flink_agents.runtime.output_type_utils import (
    _output_types_equal,
    _unwrap_type_info,
    is_java_convertible_type,
    is_structured_declaration,
    reconstruct_instance,
    resolve_row_type_info,
    row_shape,
    row_type_info_to_schema,
    schema_to_row_type_info,
    to_row,
)

_AGENT_PLAN_JSON_VALIDATOR_CLASS = "org.apache.flink.agents.plan.AgentPlanJsonValidator"
_AGENT_PLAN_JSON_VALIDATOR_METHOD = "validateAgentPlan"


def _row_types_equal(left: RowTypeInfo, right: RowTypeInfo) -> bool:
    """Whether two row types describe the same fields, including nested names."""
    return _output_types_equal(left, right)


class RemoteAgentBuilder(AgentBuilder):
    """RemoteAgentBuilder for integrating datastream/table and agent."""

    __input: DataStream
    __agent_plan_json: str | None = None
    __agent_uid: str | None = None
    __plan_updates_enabled: bool = False
    __output_stream: DataStream | None = None
    __output_type: Any = None
    __t_env: StreamTableEnvironment
    __config: AgentConfiguration
    __resources: Dict[ResourceType, Dict[str, Any]] = None
    __agents: Dict[str, Agent]

    def __init__(
        self,
        input: DataStream,
        config: AgentConfiguration,
        t_env: StreamTableEnvironment | None = None,
        resources: Dict[ResourceType, Dict[str, Any]] | None = None,
        agents: Dict[str, Agent] | None = None,
        operator_specs: "list[tuple[Agent, OperatorSpec]] | None" = None,
    ) -> None:
        """Init method of RemoteAgentBuilder."""
        self.__input = input
        self.__t_env = t_env
        self.__config = config
        self.__resources = resources
        self.__agents = agents if agents is not None else {}
        self.__operator_specs = operator_specs if operator_specs is not None else []

    @property
    def t_env(self) -> StreamTableEnvironment:
        """Get or create the table environment for the input stream."""
        if self.__t_env is None:
            self.__t_env = StreamTableEnvironment.create(
                stream_execution_environment=self.__input.get_execution_environment()
            )
        return self.__t_env

    def apply(self, agent: Agent | str, uid: str | None = None) -> "AgentBuilder":
        """Set agent of execution environment.

        Parameters
        ----------
        agent : Agent | str
            Either an Agent instance, or the name of an agent registered
            on the environment (e.g. by ``load_yaml``).
        uid : str | None
            Optional stable UID of the agent operator. It identifies the operator
            in the job, so it must be unique there. When omitted, the YAML UID
            is used if present. Blank UIDs are rejected.
        """
        if self.__agent_plan_json is not None:
            err_msg = "RemoteAgentBuilder doesn't support apply multiple agents yet."
            raise RuntimeError(err_msg)
        if uid is not None and (not isinstance(uid, str) or not uid.strip()):
            msg = "The agent operator UID must not be empty or blank."
            raise ValueError(msg)
        agent_name = None
        if isinstance(agent, str):
            agent_name = agent
            if agent not in self.__agents:
                msg = (
                    f"No agent named {agent!r} is registered on this "
                    "environment. Did you call load_yaml first?"
                )
                raise ValueError(msg)
            agent = self.__agents[agent]

        # inspect refer actions and resources from env to agent.
        # Environment entries are placed before agent entries so downstream merging sees
        # env-then-agent precedence. An entry the agent overrides is dropped from the
        # environment side rather than replaced in place: ``dict.__or__`` keeps the left
        # operand's slot, which would leave the agent's replacement early in the order
        # and let an unrelated environment entry end up last and win instead.
        for type, name_to_resource in self.__resources.items():
            agent_level = agent.resources[type]
            merged = {
                name: resource
                for name, resource in name_to_resource.items()
                if name not in agent_level
            }
            merged.update(agent_level)
            agent.resources[type] = merged

        agent_plan_json = AgentPlan.from_agent(
            agent, self.__config, agent_name
        ).model_dump_json(serialize_as_any=True)
        self.__validate_agent_plan_json(agent_plan_json)
        self.__agent_plan_json = agent_plan_json
        self.__agent_uid = uid
        for registered, operator in self.__operator_specs:
            if registered is agent:
                if uid is None:
                    self.__agent_uid = operator.uid
                self.__plan_updates_enabled = operator.plan_updates_enabled
                break

        return self

    def enable_plan_updates(self) -> "AgentBuilder":
        """Enable external plan updates for the applied operator."""
        if self.__agent_plan_json is None or self.__output_stream is not None:
            msg = "Call enable_plan_updates after apply and before building the output stream."
            raise RuntimeError(msg)
        if self.__agent_uid is None:
            msg = "Plan updates require a stable operator UID."
            raise ValueError(msg)
        self.__plan_updates_enabled = True
        return self

    @staticmethod
    def __validate_agent_plan_json(agent_plan_json: str) -> None:
        try:
            error_message = invoke_method(
                None,
                _AGENT_PLAN_JSON_VALIDATOR_CLASS,
                _AGENT_PLAN_JSON_VALIDATOR_METHOD,
                [agent_plan_json],
                ["java.lang.String"],
            )
        except Exception as error:
            message = "Java AgentPlan JSON validation failed."
            raise RuntimeError(message) from error

        if error_message is not None:
            raise ValueError(error_message)

    def _raw_output_stream(self) -> DataStream:
        """Return the agent's pickle output for undeclared or Python-class outputs."""
        return self._agent_output_stream(None)

    def _agent_output_stream(self, output_type: Any) -> DataStream:
        """Create one agent operator; its first terminal determines the wire type."""
        if self.__agent_plan_json is None:
            err_msg = "Must apply agent before call to_datastream/to_table."
            raise RuntimeError(err_msg)
        if self.__output_stream is not None:
            if not _output_types_equal(self.__output_type, output_type):
                msg = (
                    f"The agent output type was already declared as {self.__output_type}; "
                    f"requested {output_type}. Use a separate builder for another type."
                )
                raise ValueError(msg)
            return self.__output_stream
        j_data_stream_output = invoke_method(
            None,
            "org.apache.flink.agents.runtime.CompileUtils",
            "connectToAgent",
            [
                self.__input._j_data_stream,
                self.__agent_plan_json,
                output_type.get_java_type_info() if output_type is not None else None,
                self.__agent_uid,
                self.__plan_updates_enabled,
            ],
            [
                "org.apache.flink.streaming.api.datastream.KeyedStream",
                "java.lang.String",
                "org.apache.flink.api.common.typeinfo.TypeInformation",
                "java.lang.String",
                "java.lang.Boolean",
            ],
        )
        self.__output_stream = DataStream(j_data_stream_output)
        self.__output_type = output_type
        return self.__output_stream

    def _row_stream(self, row_type_info: RowTypeInfo) -> DataStream:
        """Emit physical rows converted directly from the Java Event payload."""
        if is_java_convertible_type(row_type_info):
            return self._agent_output_stream(row_type_info)
        shape = row_shape(row_type_info)
        return self._raw_output_stream().map(
            lambda b: to_row(cloudpickle.loads(b), shape),
            output_type=ExternalTypeInfo(row_type_info),
        )

    def to_datastream(self, output_type: Any = None) -> DataStream:
        """Get the output datastream of agent execution.

        A supported Flink TypeInformation declares the agent operator's output directly,
        without a downstream decoding map. A builder has one output wire type;
        later calls must use the same type. Undeclared outputs and Python class
        declarations retain the pickle decoding path, as do types unsupported by
        the Java payload conversion.

        Parameters
        ----------
        output_type : Any
            Optional output-type declaration. When omitted, the unrestricted view
            carries whatever the agent emitted. Flink types are applied to the
            agent operator; Python classes are reconstructed after pickle decoding.

        Returns:
        -------
        DataStream
            Output datastream of agent execution.
        """
        if output_type is None:
            # Unrestricted view: keep the agent's own output elements.
            return self._raw_output_stream().map(lambda b: cloudpickle.loads(b))
        if is_structured_declaration(output_type):
            # Typed view of a python structured type: rebuild declared instances.
            # A Pydantic model has no native Flink TypeInformation, so the stream
            # stays pickle-typed and the increment is the validated instances.
            model_cls = output_type
            return self._raw_output_stream().map(
                lambda b: reconstruct_instance(model_cls, cloudpickle.loads(b))
            )
        declared = _unwrap_type_info(output_type)
        if isinstance(declared, RowTypeInfo):
            return self._row_stream(declared)
        # Scalar / other explicit TypeInformation: elements already match the type.
        if is_java_convertible_type(output_type):
            return self._agent_output_stream(output_type)
        return self._raw_output_stream().map(
            lambda b: cloudpickle.loads(b), output_type=output_type
        )

    def to_table(self, schema: Schema | None = None, output_type: Any = None) -> Table:
        """Get output Table of agent execution.

        At least one of ``schema`` or ``output_type`` must be given; passing both
        cross-checks that they describe the same row type.

        Parameters
        ----------
        schema : Schema | None
            A Table ``Schema`` whose physical columns give the row type. It may
            also carry Table-domain information such as a primary key, computed
            columns, or a watermark.
        output_type : Any
            The output-type declaration -- a Pydantic model / dataclass / named
            tuple / ``TypedDict`` / ``RowTypeInfo``, or an explicit
            ``TypeInformation``. The physical schema is derived from it.

        Returns:
        -------
        Table
            Output Table of agent execution.
        """
        if schema is not None and not isinstance(schema, Schema):
            msg = (
                "to_table 'schema' accepts a Table Schema only; to declare the "
                "output with a type (Pydantic model / dataclass / named tuple / "
                "TypedDict / RowTypeInfo), pass it as output_type=... instead."
            )
            raise TypeError(msg)
        if isinstance(output_type, Schema):
            msg = (
                "to_table 'output_type' accepts a type declaration (Pydantic model "
                "/ dataclass / named tuple / TypedDict / RowTypeInfo / "
                "TypeInformation); pass a Table Schema as schema=... instead."
            )
            raise TypeError(msg)
        if schema is None and output_type is None:
            msg = (
                "to_table requires at least one of 'schema' or 'output_type'; "
                "neither was given."
            )
            raise ValueError(msg)
        schema_row_type = (
            schema_to_row_type_info(schema) if schema is not None else None
        )
        output_row_type = (
            None if output_type is None else resolve_row_type_info(output_type)
        )
        if schema_row_type is not None and output_row_type is not None:
            if not _row_types_equal(schema_row_type, output_row_type):
                msg = (
                    "to_table got a schema and an output type describing different "
                    f"row types: {schema_row_type!r} vs {output_row_type!r}"
                )
                raise ValueError(msg)
        row_type_info = schema_row_type or output_row_type

        # Preserve the caller's Schema when present so Table-domain information
        # (primary key, computed columns, watermark) survives; otherwise derive it.
        table_schema = (
            schema if schema is not None else row_type_info_to_schema(row_type_info)
        )
        return self.t_env.from_data_stream(
            self._row_stream(row_type_info), table_schema
        )


class RemoteExecutionEnvironment(AgentsExecutionEnvironment):
    """Implementation of AgentsExecutionEnvironment for execution with DataStream."""

    __env: StreamExecutionEnvironment
    __t_env: StreamTableEnvironment
    __config: AgentConfiguration

    def __init__(
        self,
        env: StreamExecutionEnvironment,
        t_env: StreamTableEnvironment | None = None,
    ) -> None:
        """Init method of RemoteExecutionEnvironment."""
        super().__init__()
        self.__env = env
        self.__t_env = t_env
        self.__config = AgentConfiguration()
        self.__load_config_from_flink_conf_dir()

    @property
    def t_env(self) -> StreamTableEnvironment:
        """Get or crate table environment."""
        if self.__t_env is None:
            self.__t_env = StreamTableEnvironment.create(
                stream_execution_environment=self.__env
            )
        return self.__t_env

    def get_config(self, path: str | None = None) -> AgentConfiguration:
        """Get the writable configuration for flink agents.

        Returns:
        -------
        LocalConfiguration
            The configuration for flink agents.
        """
        return self.__config

    @staticmethod
    def __process_input_datastream(
        input: DataStream, key_selector: KeySelector | Callable | None = None
    ) -> KeyedStream:
        if key_selector is not None:
            # An explicit selector always wins, even when the input is already keyed,
            # so callers can re-key a keyed input without re-building the pipeline.
            return input.key_by(key_selector)
        if isinstance(input, KeyedStream):
            return input
        msg = (
            "A key selector must be provided when the input DataStream is not keyed; "
            "pass a KeyedStream or a key selector."
        )
        raise RuntimeError(msg)

    def from_datastream(
        self, input: DataStream, key_selector: KeySelector | Callable | None = None
    ) -> RemoteAgentBuilder:
        """Set input datastream of agent.

        Parameters
        ----------
        input : DataStream
            Receive a DataStream as input.
        key_selector : KeySelector
            Extract key from each input record. An explicit selector always takes
            precedence, even over the key of an already-keyed input; otherwise a
            KeyedStream input keeps its key, and a non-keyed input without a
            selector is rejected.
        """
        input = self.__process_input_datastream(input, key_selector)

        return RemoteAgentBuilder(
            input=input,
            config=self.__config,
            t_env=self.__t_env,
            resources=self.resources,
            agents=self._agents,
            operator_specs=self._operator_specs,
        )

    def from_table(
        self,
        input: Table,
        key_selector: KeySelector | Callable | None = None,
    ) -> AgentBuilder:
        """Set input Table of agent.

        Parameters
        ----------
        input : Table
            Receive a Table as input.
        key_selector : KeySelector
            Required selector extracting the business key from each table row.
            Rows with the same key share the agent's short-term memory.
        """
        if key_selector is None:
            msg = (
                "A key selector must be provided for Table input; "
                "pass a key selector to from_table."
            )
            raise RuntimeError(msg)

        input = self.t_env.to_data_stream(table=input)

        input = input.map(lambda x: x, output_type=PickledBytesTypeInfo())

        input = self.__process_input_datastream(input, key_selector)
        return RemoteAgentBuilder(
            input=input,
            config=self.__config,
            t_env=self.t_env,
            resources=self.resources,
            agents=self._agents,
            operator_specs=self._operator_specs,
        )

    def execute(self, job_name: str | None = None) -> None:
        """Execute agent."""
        self.__env.execute(job_name=job_name)

    def __load_config_from_flink_conf_dir(self) -> None:
        """Load agent configuration from FLINK_CONF_DIR if available.

        The file is selected the way Flink itself does it, see
        ``load_agent_configuration``.
        """
        self.__config = load_agent_configuration(os.environ.get("FLINK_CONF_DIR"))


def create_instance(
    env: StreamExecutionEnvironment, t_env: StreamTableEnvironment, **kwargs: Any
) -> AgentsExecutionEnvironment:
    """Factory function to create a remote agents execution environment.

    Parameters
    ----------
    env : StreamExecutionEnvironment
        Flink job execution environment.
    t_env : StreamTableEnvironment
        Flink job execution table environment.
    **kwargs : Dict[str, Any]
        The dict of parameters to configure the execution environment.

    Returns:
    -------
    AgentsExecutionEnvironment
        A configured agents execution environment instance.
    """
    return RemoteExecutionEnvironment(env=env, t_env=t_env)
