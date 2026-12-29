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
import os
import tempfile
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from unittest.mock import MagicMock, patch

import cloudpickle
import pytest
import yaml
from pyflink.common import Row
from pyflink.common.typeinfo import ExternalTypeInfo, Types
from pyflink.datastream import KeyedStream, StreamExecutionEnvironment
from pyflink.table import DataTypes, Schema, StreamTableEnvironment

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.configuration import ConfigOption
from flink_agentic_streams.api.decorators import hook
from flink_agentic_streams.api.events.event import Event
from flink_agentic_streams.api.hooks import HookContext, HookTarget
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.skills import Skills
from flink_agentic_streams.api.yaml.loader import build_agents
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.function import PythonFunction
from flink_agentic_streams.runtime.output_type_utils import (
    infer_row_type_info,
    schema_to_row_type_info,
)
from flink_agentic_streams.runtime.remote_execution_environment import (
    RemoteAgentBuilder,
    RemoteExecutionEnvironment,
    _row_types_equal,
)
from flink_agentic_streams.runtime.tests.output_type_fixtures import (
    DcOutput,
    ModelOutput,
)

test_data = {
    "agent": {
        "database": {
            "host": "localhost",
            "port": 5432,
        },
        "api": {"endpoint": "/api/v1", "timeout": 30.0},
        "debug": True,
    }
}


def _action(event: Event, ctx: RunnerContext) -> None:
    pass


def _agent_with_conditions(trigger_conditions: list[str]) -> Agent:
    agent = Agent()
    agent.add_action(
        name="handle",
        trigger_conditions=trigger_conditions,
        func=_action,
    )
    return agent


def _remote_builder() -> RemoteAgentBuilder:
    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
    ):
        remote_env = RemoteExecutionEnvironment(env=MagicMock())
    return remote_env.from_datastream(
        input=MagicMock(), key_selector=lambda record: record["key"]
    )


class _LocalHookAgent(Agent):
    @hook
    @staticmethod
    def audit(ctx: HookContext) -> HookContext:
        return ctx


def _shared_hook(ctx: HookContext) -> HookContext:
    return ctx


def test_shared_yaml_hook_scope_and_binding(tmp_path) -> None:
    shared_file = tmp_path / "shared.yaml"
    shared = f"{__name__}:_shared_hook"
    local_hook = f"{__name__}:_LocalHookAgent.audit"
    shared_file.write_text(
        f"hooks:\n  - {{name: audit, type: python, function: '{shared}'}}\n"
        f"  - {{name: metrics, type: python, function: '{shared}'}}\n"
        "agents:\n  - name: local\n    hooks:\n"
        f"      - {{name: audit, type: python, function: '{local_hook}'}}\n"
    )
    agents, resources, _ = build_agents(shared_file)

    def compile_agent(agent: Agent) -> AgentPlan:
        builder = RemoteAgentBuilder(
            input=MagicMock(),
            config=AgentConfiguration(),
            resources=resources,
            agents={},
        )
        with patch(
            "flink_agentic_streams.runtime.remote_execution_environment.invoke_method",
            return_value=None,
        ) as validate:
            builder.apply(agent)
        return AgentPlan.model_validate_json(validate.call_args.args[3][0])

    def implementation(plan: AgentPlan, name: str) -> PythonFunction:
        func = (
            plan.resource_providers[ResourceType.HOOK][name]
            .provide(None, plan.config)
            .function
        )
        assert isinstance(func, PythonFunction)
        return func

    local = _LocalHookAgent()
    local.add_hooks(HookTarget.tools(["search"]), hook_point="custom", hooks=["audit"])
    local_plan = compile_agent(local)
    assert implementation(local_plan, "audit").as_callable() is _LocalHookAgent.audit
    assert implementation(local_plan, "metrics").as_callable() is _shared_hook

    assert (
        implementation(compile_agent(agents["local"]), "audit").as_callable()
        is _LocalHookAgent.audit
    )

    consumer = Agent()
    assert not compile_agent(consumer).hook_bindings
    consumer.add_hooks(
        HookTarget.tools(["search"]), hook_point="custom", hooks=["audit"]
    )
    shared_plan = compile_agent(consumer)
    assert implementation(shared_plan, "audit").as_callable() is _shared_hook
    assert [binding.hooks for binding in shared_plan.hook_bindings] == [("audit",)]

    duplicate = _LocalHookAgent()
    duplicate.add_resource(
        "audit", ResourceType.HOOK, resources[ResourceType.HOOK]["audit"]
    )
    with pytest.raises(ValueError, match="Duplicate hook name: audit"):
        compile_agent(duplicate)


@pytest.mark.parametrize("is_flink_2", [False, True])
def test_remote_execution_environment_load_config_file(is_flink_2) -> None:
    """Test RemoteExecutionEnvironment loads config from config.yaml."""
    # Create a temporary directory with config.yaml
    with tempfile.TemporaryDirectory() as temp_dir:
        config_file = Path(temp_dir) / "config.yaml"
        with config_file.open("w") as f:
            yaml.dump(test_data, f)

        # Set FLINK_CONF_DIR environment variable
        original_env = os.environ.get("FLINK_CONF_DIR")
        try:
            os.environ["FLINK_CONF_DIR"] = temp_dir

            # Mock StreamExecutionEnvironment
            mock_stream_env = MagicMock()

            # Create RemoteExecutionEnvironment instance
            with (
                patch(
                    "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
                ),
                patch(
                    "flink_agentic_streams.runtime.agent_config_loader.is_flink_2_or_later",
                    return_value=is_flink_2,
                ),
            ):
                remote_env = RemoteExecutionEnvironment(env=mock_stream_env)

                # Verify that configuration was loaded correctly
                _verify_config(remote_env.get_config())

        finally:
            # Restore original environment variable
            if original_env is None:
                os.environ.pop("FLINK_CONF_DIR", None)
            else:
                os.environ["FLINK_CONF_DIR"] = original_env


def test_remote_execution_environment_load_legacy_config_file(caplog) -> None:
    """Test RemoteExecutionEnvironment loads legacy flink-conf.yaml on Flink 1.x."""
    caplog.set_level(logging.INFO, logger="flink_agentic_streams.runtime.agent_config_loader")
    # Create a temporary directory with flink-conf.yaml (legacy name). Flink 1.x
    # reads it line by line, so agent settings must use flattened agent.<key> keys.
    with tempfile.TemporaryDirectory() as temp_dir:
        legacy_config_file = Path(temp_dir) / "flink-conf.yaml"
        legacy_config_file.write_text(
            "agent.database.host: localhost\n"
            "agent.database.port: 5432\n"
            "agent.api.endpoint: /api/v1\n"
            "agent.api.timeout: 30.0\n"
            "agent.debug: true\n",
            encoding="utf-8",
        )

        # Set FLINK_CONF_DIR environment variable
        original_env = os.environ.get("FLINK_CONF_DIR")
        try:
            os.environ["FLINK_CONF_DIR"] = temp_dir

            # Mock StreamExecutionEnvironment
            mock_stream_env = MagicMock()

            with (
                patch(
                    "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
                ),
                patch(
                    "flink_agentic_streams.runtime.agent_config_loader.is_flink_2_or_later",
                    return_value=False,
                ),
            ):
                # Create RemoteExecutionEnvironment instance
                remote_env = RemoteExecutionEnvironment(env=mock_stream_env)

            # Verify that the legacy parser was used
            assert "Using legacy parser" in caplog.text

            # Verify that configuration was loaded correctly
            _verify_config(remote_env.get_config())

        finally:
            # Restore original environment variable
            if original_env is None:
                os.environ.pop("FLINK_CONF_DIR", None)
            else:
                os.environ["FLINK_CONF_DIR"] = original_env


def test_remote_execution_environment_prioritizes_legacy_config() -> None:
    """Test flink-conf.yaml wins over config.yaml on Flink 1.x."""
    # Create a temporary directory with both config files
    with tempfile.TemporaryDirectory() as temp_dir:
        # Create config.yaml with one set of values
        config_file = Path(temp_dir) / "config.yaml"
        config_data = {
            "agent": {
                "database": {
                    "host": "config-host",
                    "port": 9999,
                },
            }
        }
        with config_file.open("w") as f:
            yaml.dump(config_data, f)

        # Create flink-conf.yaml with different values
        legacy_config_file = Path(temp_dir) / "flink-conf.yaml"
        legacy_config_file.write_text(
            "agent.database.host: legacy-host\nagent.database.port: 1234\n",
            encoding="utf-8",
        )

        # Set FLINK_CONF_DIR environment variable
        original_env = os.environ.get("FLINK_CONF_DIR")
        try:
            os.environ["FLINK_CONF_DIR"] = temp_dir

            # Mock StreamExecutionEnvironment
            mock_stream_env = MagicMock()

            # Create RemoteExecutionEnvironment instance
            with (
                patch(
                    "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
                ),
                patch(
                    "flink_agentic_streams.runtime.agent_config_loader.is_flink_2_or_later",
                    return_value=False,
                ),
            ):
                remote_env = RemoteExecutionEnvironment(env=mock_stream_env)

            # Verify that configuration was loaded from flink-conf.yaml (legacy)
            config = remote_env.get_config()
            assert config.get_str("database.host") == "legacy-host"
            assert config.get(ConfigOption("database.port", int)) == 1234

        finally:
            # Restore original environment variable
            if original_env is None:
                os.environ.pop("FLINK_CONF_DIR", None)
            else:
                os.environ["FLINK_CONF_DIR"] = original_env


def test_remote_execution_environment_flink_2_ignores_legacy_config() -> None:
    """On Flink 2.x only config.yaml is read, even when flink-conf.yaml exists."""
    with tempfile.TemporaryDirectory() as temp_dir:
        config_file = Path(temp_dir) / "config.yaml"
        config_data = {"agent": {"database": {"host": "config-host", "port": 9999}}}
        with config_file.open("w") as f:
            yaml.dump(config_data, f)

        legacy_config_file = Path(temp_dir) / "flink-conf.yaml"
        legacy_config_file.write_text(
            "agent.database.host: legacy-host\nagent.database.port: 1234\n",
            encoding="utf-8",
        )

        original_env = os.environ.get("FLINK_CONF_DIR")
        try:
            os.environ["FLINK_CONF_DIR"] = temp_dir

            mock_stream_env = MagicMock()

            with (
                patch(
                    "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
                ),
                patch(
                    "flink_agentic_streams.runtime.agent_config_loader.is_flink_2_or_later",
                    return_value=True,
                ),
            ):
                remote_env = RemoteExecutionEnvironment(env=mock_stream_env)

            config = remote_env.get_config()
            assert config.get_str("database.host") == "config-host"
            assert config.get(ConfigOption("database.port", int)) == 9999

        finally:
            if original_env is None:
                os.environ.pop("FLINK_CONF_DIR", None)
            else:
                os.environ["FLINK_CONF_DIR"] = original_env


def test_execute_with_job_name() -> None:
    """Test that execute() passes job_name to StreamExecutionEnvironment."""
    mock_stream_env = MagicMock()

    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
    ):
        remote_env = RemoteExecutionEnvironment(env=mock_stream_env)
        remote_env.execute(job_name="my-test-job")

    mock_stream_env.execute.assert_called_once_with(job_name="my-test-job")


def test_execute_without_job_name() -> None:
    """Test execute() passes None to StreamExecutionEnvironment when no job_name."""
    mock_stream_env = MagicMock()

    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
    ):
        remote_env = RemoteExecutionEnvironment(env=mock_stream_env)
        remote_env.execute()

    mock_stream_env.execute.assert_called_once_with(job_name=None)


def test_apply_by_unknown_name_errors() -> None:
    """Applying an unregistered agent name raises ValueError before execution.

    The guard fires at apply() time on the remote builder, so no cluster is
    started and no job is submitted. The Flink environment and input datastream
    are never exercised to reach the guard, so both are mocked.
    """
    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
    ):
        remote_env = RemoteExecutionEnvironment(env=MagicMock())

    builder = remote_env.from_datastream(
        input=MagicMock(), key_selector=lambda record: record["key"]
    )

    with pytest.raises(ValueError, match="ghost"):
        builder.apply("ghost")


def test_apply_sends_plan_to_java_validator() -> None:
    builder = _remote_builder()
    agent = _agent_with_conditions(["type == EventType.InputEvent && input > 2"])

    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.invoke_method",
        return_value=None,
    ) as invoke:
        returned = builder.apply(agent)

    assert returned is builder
    invoke.assert_called_once()
    _, class_name, method_name, args, parameter_types = invoke.call_args.args
    assert class_name == "org.apache.flink.agenticstreams.plan.AgentPlanJsonValidator"
    assert method_name == "validateAgentPlan"
    assert parameter_types == ["java.lang.String"]
    payload = json.loads(args[0])
    assert payload["actions"]["handle"]["trigger_conditions"] == [
        "type == EventType.InputEvent && input > 2"
    ]


def test_environment_resource_entries_keep_their_order_when_agent_overrides_one():
    """The agent's override moves last instead of keeping the environment slot.

    Downstream, ``AgentPlan`` flattens these entries into an ordered source list
    where later entries win, so an entry left in its environment slot would let an
    unrelated environment declaration win instead.
    """
    env_skills = {
        "z": Skills.from_local_dir("/tmp/z-env"),
        "a": Skills.from_local_dir("/tmp/a-env"),
    }
    agent = Agent()
    agent_override = Skills.from_local_dir("/tmp/z-agent")
    agent.resources[ResourceType.SKILLS]["z"] = agent_override
    builder = RemoteAgentBuilder(
        input=MagicMock(),
        config=AgentConfiguration(),
        resources={ResourceType.SKILLS: env_skills},
        agents={},
    )

    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.invoke_method",
        return_value=None,
    ):
        builder.apply(agent)

    merged = agent.resources[ResourceType.SKILLS]
    assert list(merged) == ["a", "z"]
    assert merged["z"] is agent_override


def test_apply_surfaces_java_error_and_allows_retry() -> None:
    builder = _remote_builder()
    agent = _agent_with_conditions(["type =="])
    error_message = (
        "Invalid trigger condition #1 for action 'handle' from source "
        '"type ==": syntax error'
    )

    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.invoke_method",
        side_effect=[error_message, None],
    ) as invoke:
        with pytest.raises(ValueError) as error:
            builder.apply(agent)
        returned = builder.apply(agent)

    assert str(error.value) == error_message
    assert returned is builder
    assert invoke.call_count == 2


def test_apply_wraps_java_validation_failure() -> None:
    builder = _remote_builder()
    agent = _agent_with_conditions(["_input_event"])
    bridge_error = RuntimeError("gateway failed")

    with (
        patch(
            "flink_agentic_streams.runtime.remote_execution_environment.invoke_method",
            side_effect=bridge_error,
        ),
        pytest.raises(
            RuntimeError, match="Java AgentPlan JSON validation failed"
        ) as error,
    ):
        builder.apply(agent)

    assert error.value.__cause__ is bridge_error


def test_apply_rejects_structure_before_java_validation() -> None:
    builder = _remote_builder()
    agent = _agent_with_conditions(["   "])

    with (
        patch(
            "flink_agentic_streams.runtime.remote_execution_environment.invoke_method"
        ) as invoke,
        pytest.raises(ValueError, match="Invalid trigger condition #1"),
    ):
        builder.apply(agent)

    invoke.assert_not_called()


def _verify_config(config: AgentConfiguration) -> None:
    assert config.get_str("database.host") == "localhost"
    assert config.get(ConfigOption("database.port", int)) == 5432
    assert config.get_str("api.endpoint") == "/api/v1"
    assert config.get(ConfigOption("api.timeout", float)) == 30.0
    assert config.get(ConfigOption("debug", bool)) is True


def test_to_datastream_submits_java_validated_plan_json() -> None:
    config = AgentConfiguration({"plan.version": "validated"})
    builder = RemoteAgentBuilder(
        input=MagicMock(), config=config, resources={}, agents={}
    )
    agent = _agent_with_conditions(["_input_event"])

    with (
        patch(
            "flink_agentic_streams.runtime.remote_execution_environment.invoke_method",
            side_effect=[None, MagicMock()],
        ) as invoke,
        patch("flink_agentic_streams.runtime.remote_execution_environment.DataStream"),
    ):
        builder.apply(agent)
        validated_plan_json = invoke.call_args_list[0].args[3][0]
        config.set_str("plan.version", "mutated")
        builder.to_datastream()

    submitted_plan_json = invoke.call_args_list[1].args[3][1]
    assert submitted_plan_json == validated_plan_json
    assert json.loads(submitted_plan_json)["config"]["conf_data"]["plan.version"] == (
        "validated"
    )


def _connect_to_agent_call(
    builder: RemoteAgentBuilder, apply_args: tuple, **kwargs: str
) -> tuple[list, list[str]]:
    """Apply, build the raw stream, and return the ``connectToAgent`` invocation."""
    with (
        patch(
            "flink_agentic_streams.runtime.remote_execution_environment.invoke_method",
            side_effect=[None, MagicMock()],
        ) as invoke,
        patch("flink_agentic_streams.runtime.remote_execution_environment.DataStream"),
    ):
        builder.apply(*apply_args, **kwargs)
        builder.to_datastream()
    connect_call = invoke.call_args_list[1]
    _, class_name, method_name, args, parameter_types = connect_call.args
    assert class_name == "org.apache.flink.agenticstreams.runtime.CompileUtils"
    assert method_name == "connectToAgent"
    assert args[2] is None
    return args, parameter_types


def test_apply_with_uid_passes_uid_to_java_connect_to_agent() -> None:
    builder = _remote_builder()

    args, parameter_types = _connect_to_agent_call(
        builder, (_agent_with_conditions(["_input_event"]),), uid="my-agent-uid"
    )

    assert args[3] == "my-agent-uid"
    assert parameter_types == [
        "org.apache.flink.streaming.api.datastream.KeyedStream",
        "java.lang.String",
        "org.apache.flink.api.common.typeinfo.TypeInformation",
        "java.lang.String",
    ]


def test_apply_by_name_with_uid_passes_uid_to_java_connect_to_agent() -> None:
    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
    ):
        remote_env = RemoteExecutionEnvironment(env=MagicMock())
    remote_env._agents["named"] = _agent_with_conditions(["_input_event"])
    builder = remote_env.from_datastream(
        input=MagicMock(), key_selector=lambda record: record["key"]
    )

    args, _ = _connect_to_agent_call(builder, ("named", "my-agent-uid"))

    assert args[3] == "my-agent-uid"


def test_yaml_loaded_agent_with_uid_passes_uid_to_java(tmp_path: Path) -> None:
    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
    ):
        remote_env = RemoteExecutionEnvironment(env=MagicMock())
    yaml_path = tmp_path / "agent.yaml"
    yaml_path.write_text(
        "agents:\n  - name: named\n    actions:\n      - name: handle\n"
        "        function: "
        "flink_agentic_streams.runtime.tests.test_remote_execution_environment:_action\n"
        "        trigger_conditions: [_input_event]\n"
    )
    remote_env.load_yaml(yaml_path)
    builder = remote_env.from_datastream(
        input=MagicMock(), key_selector=lambda record: record["key"]
    )

    args, _ = _connect_to_agent_call(builder, ("named",), uid="my-agent-uid")

    assert args[3] == "my-agent-uid"


def test_table_input_with_uid_passes_uid_to_java() -> None:
    env = StreamExecutionEnvironment.get_execution_environment()
    t_env = StreamTableEnvironment.create(env)
    remote_env = RemoteExecutionEnvironment(env=env, t_env=t_env)
    table = t_env.from_elements([("a",), ("b",)], ["id"])
    builder = remote_env.from_table(table, key_selector=lambda row: row[0])

    args, _ = _connect_to_agent_call(
        builder, (_agent_with_conditions(["_input_event"]),), uid="my-agent-uid"
    )

    assert args[3] == "my-agent-uid"


def test_apply_without_uid_passes_none_to_java_connect_to_agent() -> None:
    # Control: omitting the UID leaves it unset, so Java builds the graph as before.
    builder = _remote_builder()

    args, _ = _connect_to_agent_call(
        builder, (_agent_with_conditions(["_input_event"]),)
    )

    assert args[3] is None


@pytest.mark.parametrize("uid", ["", " ", "   ", "\t", "\n"])
def test_apply_rejects_blank_uid_before_java_validation(uid: str) -> None:
    builder = _remote_builder()

    with (
        patch(
            "flink_agentic_streams.runtime.remote_execution_environment.invoke_method"
        ) as invoke,
        pytest.raises(ValueError, match="must not be empty or blank"),
    ):
        builder.apply(_agent_with_conditions(["_input_event"]), uid=uid)

    invoke.assert_not_called()


def _output_schema() -> Schema:
    return (
        Schema.new_builder()
        .column("id", DataTypes.BIGINT())
        .column("label", DataTypes.STRING())
        .column("score", DataTypes.DOUBLE())
        .build()
    )


@contextmanager
def _applied_builder(t_env=None) -> Iterator[tuple]:
    """Yield an applied builder with a capturable raw output stream.

    ``invoke_method`` is patched so plan validation passes and ``connectToAgent``
    returns a stub; ``DataStream`` is patched so the cached raw stream is
    ``raw_mock``. A test then inspects each terminal's conversion operator through
    ``raw_mock.map.call_args_list`` without a Flink runtime.
    """
    if t_env is None:
        t_env = MagicMock()
    builder = RemoteAgentBuilder(
        input=MagicMock(),
        config=AgentConfiguration(),
        t_env=t_env,
        resources={},
        agents={},
    )
    agent = _agent_with_conditions(["_input_event"])
    raw_mock = MagicMock(name="raw_output")
    with (
        patch(
            "flink_agentic_streams.runtime.remote_execution_environment.invoke_method",
            side_effect=[None, MagicMock()],
        ) as invoke_mock,
        patch(
            "flink_agentic_streams.runtime.remote_execution_environment.DataStream",
            return_value=raw_mock,
        ),
    ):
        builder.apply(agent)
        yield builder, raw_mock, t_env, invoke_mock


def _last_map(raw_mock) -> tuple:
    """Return ``(func, output_type)`` of the most recent ``raw.map`` call."""
    call = raw_mock.map.call_args_list[-1]
    return call.args[0], call.kwargs.get("output_type")


def test_to_datastream_raw_view_is_untyped():
    with _applied_builder() as (builder, raw_mock, _, _):
        builder.to_datastream()
    func, output_type = _last_map(raw_mock)
    assert output_type is None
    assert func(cloudpickle.dumps({"id": 1})) == {"id": 1}


def test_to_datastream_scalar_type():
    long_ti = Types.LONG()
    with _applied_builder() as (builder, raw_mock, _, invoke):
        assert builder.to_datastream(long_ti) is raw_mock
        assert builder.to_datastream(Types.LONG()) is raw_mock
    raw_mock.map.assert_not_called()
    assert invoke.call_count == 2
    call = invoke.call_args.args
    assert call[2] == "connectToAgent"
    assert call[3][2] == long_ti.get_java_type_info()


def test_explicit_bytes_output_passes_type_instead_of_pickle_default():
    output_type = Types.PRIMITIVE_ARRAY(Types.BYTE())
    with _applied_builder() as (builder, raw_mock, _, invoke):
        assert builder.to_datastream(output_type) is raw_mock
    raw_mock.map.assert_not_called()
    assert invoke.call_args.args[2] == "connectToAgent"
    assert invoke.call_args.args[3][2] == output_type.get_java_type_info()


@pytest.mark.parametrize(
    "output_type",
    [Types.SQL_DATE(), Types.LIST(Types.SQL_DATE())],
)
def test_to_datastream_unsupported_bridge_types_keep_decode_map(output_type):
    with _applied_builder() as (builder, raw_mock, _, invoke):
        builder.to_datastream(output_type)
    assert invoke.call_args.args[2] == "connectToAgent"
    func, declared = _last_map(raw_mock)
    assert declared == output_type
    assert func(cloudpickle.dumps([1, 2])) == [1, 2]


@pytest.mark.parametrize(
    ("output_type", "unsafe_field"),
    [
        (Types.ROW([Types.SQL_DATE(), Types.LIST(Types.BIG_INT())]), "BIG_INT"),
        (Types.MAP(Types.CHAR(), Types.SQL_DATE()), "CHAR"),
    ],
)
def test_unsafe_mixed_types_fail_before_creating_python_output_map(
    output_type, unsafe_field
):
    with _applied_builder() as (builder, raw_mock, _, invoke):
        with pytest.raises(ValueError, match=unsafe_field):
            builder.to_datastream(output_type)
        # No output operator was bound. The untyped view is still available.
        assert invoke.call_count == 1
        raw_mock.map.assert_not_called()
        builder.to_datastream()


def test_python_row_fallback_keeps_native_row_type_for_decimal():
    schema = Types.ROW_NAMED(["price", "day"], [Types.BIG_DEC(), Types.SQL_DATE()])
    with _applied_builder() as (builder, raw_mock, _, _):
        builder.to_datastream(schema)
    _, declared = _last_map(raw_mock)
    assert declared == schema
    assert declared.get_java_type_info() == schema.get_java_type_info()


def test_to_datastream_structured_model_yields_instances():
    with _applied_builder() as (builder, raw_mock, _, _):
        builder.to_datastream(ModelOutput)
    func, output_type = _last_map(raw_mock)
    # A Pydantic model has no native Flink type: the stream stays pickle-typed.
    assert output_type is None
    payload = cloudpickle.dumps({"id": 1, "label": "a", "score": 1.5})
    assert func(payload) == ModelOutput(id=1, label="a", score=1.5)
    # The closure captures no py4j object, so it survives a pickle round-trip.
    restored = cloudpickle.loads(cloudpickle.dumps(func))
    assert restored(payload) == ModelOutput(id=1, label="a", score=1.5)


def test_to_datastream_row_type_info_yields_rows():
    row_ti = infer_row_type_info(ModelOutput)
    with _applied_builder() as (builder, raw_mock, _, invoke):
        assert builder.to_datastream(row_ti) is raw_mock
    raw_mock.map.assert_not_called()
    assert invoke.call_args.args[3][2] == row_ti.get_java_type_info()


def test_to_datastream_external_row_type_info_yields_rows():
    # An ExternalTypeInfo-wrapped RowTypeInfo (the form a Table terminal hands
    # back) is unwrapped to its inner row type before the row conversion.
    wrapped = ExternalTypeInfo(infer_row_type_info(ModelOutput))
    with _applied_builder() as (builder, raw_mock, _, invoke):
        assert builder.to_datastream(wrapped) is raw_mock
    raw_mock.map.assert_not_called()
    assert (
        invoke.call_args.args[3][2]
        == infer_row_type_info(ModelOutput).get_java_type_info()
    )


@pytest.mark.parametrize(
    ("first", "second"),
    [(None, Types.LONG()), (Types.LONG(), None), (Types.LONG(), Types.STRING())],
)
def test_to_datastream_rejects_conflicting_output_types(first, second):
    with _applied_builder() as (builder, raw_mock, _, invoke_mock):
        builder.to_datastream(first)
        with pytest.raises(ValueError, match="already declared"):
            builder.to_datastream(second)
    assert invoke_mock.call_count == 2
    assert raw_mock.map.call_count == (1 if first is None else 0)


@pytest.mark.parametrize(
    "wrap",
    [
        lambda row: row,
        lambda row: Types.ROW_NAMED(["outer"], [row]),
        lambda row: Types.TUPLE([row]),
        Types.LIST,
        Types.OBJECT_ARRAY,
        lambda row: Types.MAP(Types.STRING(), row),
        ExternalTypeInfo,
    ],
    ids=["row", "nested-row", "tuple", "list", "array", "map", "external-row"],
)
def test_builder_reuse_checks_nested_row_names(wrap):
    first = wrap(Types.ROW_NAMED(["left"], [Types.INT()]))
    same = wrap(Types.ROW_NAMED(["left"], [Types.INT()]))
    conflicting = wrap(Types.ROW_NAMED(["right"], [Types.INT()]))
    with _applied_builder() as (builder, raw_mock, _, invoke):
        assert builder.to_datastream(first) is raw_mock
        assert builder.to_datastream(same) is raw_mock
        with pytest.raises(ValueError, match="already declared"):
            builder.to_datastream(conflicting)
    assert invoke.call_count == 2
    raw_mock.map.assert_not_called()


@pytest.mark.parametrize("table_first", [False, True])
def test_stream_and_table_reuse_checks_row_names(table_first):
    first = Types.ROW_NAMED(["left"], [Types.INT()])
    conflicting = Types.ROW_NAMED(["right"], [Types.INT()])
    with _applied_builder() as (builder, _, _, invoke):
        if table_first:
            builder.to_table(output_type=first)
            with pytest.raises(ValueError, match="already declared"):
                builder.to_datastream(conflicting)
        else:
            builder.to_datastream(first)
            with pytest.raises(ValueError, match="already declared"):
                builder.to_table(output_type=conflicting)
    assert invoke.call_count == 2


def test_multiple_typed_datastreams_of_different_types_coexist():
    # With no single-declaration guard, one execution exposes several independent
    # typed streams. Each typed call binds its own type through a separate
    # conversion operator on the shared raw stream, and the unrestricted view
    # stays untyped.
    with _applied_builder() as (builder, raw_mock, _, _):
        builder.to_datastream()
        builder.to_datastream(ModelOutput)
        builder.to_datastream(DcOutput)
    # Raw view + two typed streams = three independent operators; no conflict.
    assert raw_mock.map.call_count == 3
    assert raw_mock.map.call_args_list[0].kwargs.get("output_type") is None


def test_to_table_rejects_type_declaration_in_schema_slot():
    # The builder's 'schema' slot is Schema-only; a type declaration must be
    # passed as output_type=... instead.
    with (
        _applied_builder() as (builder, _, _, _),
        pytest.raises(TypeError, match="accepts a Table Schema only"),
    ):
        builder.to_table(ModelOutput)


def test_to_table_schema_only_builds_row_stream():
    schema = _output_schema()
    with _applied_builder() as (builder, raw_mock, t_env, _):
        builder.to_table(schema)
    raw_mock.map.assert_not_called()
    assert t_env.from_data_stream.call_args.args[0] is raw_mock
    # The caller's Schema is passed through to preserve Table-domain information.
    assert t_env.from_data_stream.call_args.args[1] is schema


@pytest.mark.parametrize("use_schema", [False, True])
def test_scalar_table_view_rejects_conflicting_scalar_datastream(use_schema):
    schema = (
        Schema.new_builder()
        .column("result", DataTypes.INT())
        .column_by_expression("doubled", "result * 2")
        .build()
    )
    with _applied_builder() as (builder, raw_mock, _, _):
        builder.to_datastream(Types.INT())
        kwargs = (
            {"schema": schema}
            if use_schema
            else {"output_type": Types.ROW_NAMED(["result"], [Types.INT()])}
        )
        with pytest.raises(ValueError, match="already declared"):
            builder.to_table(**kwargs)
    raw_mock.map.assert_not_called()


def test_to_table_output_type_derives_schema():
    with _applied_builder() as (builder, _, t_env, _):
        builder.to_table(output_type=ModelOutput)
    derived = t_env.from_data_stream.call_args.args[1]
    assert isinstance(derived, Schema)
    assert _row_types_equal(
        schema_to_row_type_info(derived), infer_row_type_info(ModelOutput)
    )


def test_to_table_cross_check_matching():
    schema = _output_schema()
    output_type = ExternalTypeInfo(infer_row_type_info(ModelOutput))
    with _applied_builder() as (builder, _, t_env, _):
        builder.to_table(schema=schema, output_type=output_type)
    assert t_env.from_data_stream.call_args.args[1] is schema


def test_to_table_cross_check_mismatched():
    schema = _output_schema()
    output_type = ExternalTypeInfo(infer_row_type_info(DcOutput))
    with (
        _applied_builder() as (builder, _, _, _),
        pytest.raises(ValueError, match="different row types"),
    ):
        builder.to_table(schema=schema, output_type=output_type)


def test_to_table_requires_schema_or_output_type():
    # Neither a schema nor an output type: the terminal cannot derive a row type.
    with (
        _applied_builder() as (builder, _, _, _),
        pytest.raises(ValueError, match="at least one of 'schema' or 'output_type'"),
    ):
        builder.to_table()


def test_to_table_rejects_schema_in_output_type_slot():
    # The 'output_type' slot takes a type declaration; a Table Schema belongs in
    # the schema= slot, mirroring the schema-slot rejection above.
    with (
        _applied_builder() as (builder, _, _, _),
        pytest.raises(TypeError, match="pass a Table Schema as schema="),
    ):
        builder.to_table(output_type=_output_schema())


@pytest.mark.parametrize("provide_table_env", [False, True])
@pytest.mark.parametrize("use_schema", [False, True])
def test_datastream_to_table_uses_input_environment(provide_table_env, use_schema):
    """Build real Table views with and without an explicit TableEnvironment.

    Stub only agent execution: stream ownership, keying, row conversion and
    Table planning use PyFlink. This catches a missing environment on the lazy path.
    """
    env = StreamExecutionEnvironment.get_execution_environment()
    t_env = StreamTableEnvironment.create(env) if provide_table_env else None
    remote_env = RemoteExecutionEnvironment(env=env, t_env=t_env)
    raw = env.from_collection(
        [Row(1, "a", 1.5)], type_info=infer_row_type_info(ModelOutput)
    )
    builder = remote_env.from_datastream(raw, key_selector=lambda _: "key")
    with (
        patch.object(RemoteAgentBuilder, "_agent_output_stream", return_value=raw),
    ):
        if use_schema:
            table = builder.to_table(schema=_output_schema())
        else:
            table = builder.to_table(output_type=ModelOutput)
        cached_env = builder.t_env
        builder.to_table(output_type=ModelOutput)
    assert table.get_schema().get_field_names() == ["id", "label", "score"]
    assert builder.t_env is cached_env
    if provide_table_env:
        assert builder.t_env is t_env
    # The Table view belongs to the original job, rather than a new environment.
    output = builder.t_env.to_data_stream(table)
    assert output.get_execution_environment()._j_stream_execution_environment.equals(
        env._j_stream_execution_environment
    )


def test_key_selection_combinations() -> None:
    """Key selection follows the same rules as the Java runtime.

    An explicit selector always wins (even over the key of an already-keyed
    input), a keyed input without a selector keeps its key, and an unkeyed
    input without a selector is rejected with a clear error instead of being
    silently keyed by the whole record.
    """
    env = StreamExecutionEnvironment.get_execution_environment()
    unkeyed = env.from_collection(["same:first", "other:first"])
    keyed = unkeyed.key_by(lambda value: value.split(":")[0])
    process = (
        RemoteExecutionEnvironment._RemoteExecutionEnvironment__process_input_datastream
    )

    def session(value: str) -> str:
        return value.split(":")[0]

    # An explicit selector wins even on a keyed input: the pipeline is re-keyed
    # (a new stream) rather than silently keeping the input's own key.
    assert process(keyed, session) is not keyed
    # A keyed input without a selector keeps its key.
    assert process(keyed, None) is keyed
    # An unkeyed input with a selector is keyed by that selector.
    assert isinstance(process(unkeyed, session), KeyedStream)
    # An unkeyed input without a selector is rejected with a clear error.
    with pytest.raises(RuntimeError, match="key selector"):
        process(unkeyed, None)


@pytest.mark.parametrize("provide_selector", [False, True])
def test_table_requires_explicit_key_selector(provide_selector: bool) -> None:
    """Table input must be keyed explicitly, including when None is passed."""
    env = StreamExecutionEnvironment.get_execution_environment()
    t_env = StreamTableEnvironment.create(env)
    remote_env = RemoteExecutionEnvironment(env=env, t_env=t_env)
    table = t_env.from_elements([("same", "first"), ("same", "second")], ["id", "text"])

    if provide_selector:
        builder = remote_env.from_table(table, key_selector=lambda row: row[0])
        assert isinstance(builder._RemoteAgentBuilder__input, KeyedStream)
    else:
        with pytest.raises(RuntimeError, match="key selector.*Table input"):
            remote_env.from_table(table)
        with pytest.raises(RuntimeError, match="key selector.*Table input"):
            remote_env.from_table(table, key_selector=None)
