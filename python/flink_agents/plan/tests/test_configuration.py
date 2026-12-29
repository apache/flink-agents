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

from datetime import timedelta
from enum import Enum

import pytest

from flink_agents.api.configuration import AllowedValues, ConfigOption, NumericRange
from flink_agents.api.core_options import (
    AgentExecutionOptions,
    LoggerType,
    TraceLogOptions,
)
from flink_agents.api.duration import is_positive
from flink_agents.api.memory.short_term_memory import ShortTermMemoryOptions
from flink_agents.api.trace_log import TraceLogLevel, TraceLogScope, TraceLogTarget
from flink_agents.plan.agent_plan import AgentPlan
from flink_agents.plan.configuration import AgentConfiguration


def test_get_checks_enum_subset_after_parsing() -> None:
    option = ConfigOption(
        "logger", LoggerType, constraint=AllowedValues([LoggerType.FILE])
    )
    config = AgentConfiguration({"logger": "file"})
    assert config.get(option) is LoggerType.FILE
    config.set_str("logger", "slf4j")
    with pytest.raises(ValueError, match="logger: expected one of \\[file\\]"):
        config.get(option)


def test_get_validates_converted_and_absent_values() -> None:
    count = ConfigOption("count", int, 1, constraint=NumericRange.closed(1, 3))
    mode = ConfigOption("mode", int, required=True, constraint=AllowedValues([1, 3]))
    config = AgentConfiguration()
    assert config.get(count) == 1
    assert config.get_str("count", "fallback") == "fallback"
    with pytest.raises(ValueError, match="mode: required"):
        config.get(mode)

    config.set(count, 0)
    assert config.get_str("count") == "0"
    with pytest.raises(ValueError, match="count: value is below minimum"):
        config.get(count)

    config.set_str("count", "3")
    assert config.get(count) == 3
    config.set_str("count", "0")
    with pytest.raises(ValueError, match="count: value is below minimum"):
        config.get(count)

    config.set_str("mode", "2")
    with pytest.raises(ValueError, match="mode: expected one of"):
        config.get(mode)


def test_map_values_remain_intact_through_plan_json() -> None:
    value = {"nested": {"value": 1}}
    data = {"custom.option": value}
    config = AgentConfiguration(data)
    data["custom.option"] = "changed"

    assert config.get_conf_data() == {"custom.option": value}
    plan = AgentPlan(actions={}, config=config)
    restored = AgentPlan.model_validate_json(
        plan.model_dump_json(serialize_as_any=True)
    )
    assert restored.config.get_conf_data() == config.get_conf_data()


def test_map_option_collects_flattened_entries_as_strings() -> None:
    option = ConfigOption("custom.properties", dict, {})
    config = AgentConfiguration(
        {
            "custom.properties.security.protocol": "SASL_SSL",
            "custom.properties.max.request.size": 1048576,
            "custom.properties.enabled": True,
        }
    )
    assert config.get(option) == {
        "security.protocol": "SASL_SSL",
        "max.request.size": "1048576",
        "enabled": "true",
    }


def test_map_option_reads_explicit_map_and_replaces_flattened_entries() -> None:
    option = ConfigOption("custom.properties", dict, {})
    config = AgentConfiguration({"custom.properties.old": "value"})
    config.set(option, {"security.protocol": "SASL_SSL"})
    assert config.get(option) == {"security.protocol": "SASL_SSL"}
    assert "custom.properties.old" not in config.get_conf_data()
    assert config.get_conf_data()["custom.properties"] == {
        "security.protocol": "SASL_SSL"
    }


def test_map_option_explicit_empty_map_overrides_default_and_rejects_non_map() -> None:
    option = ConfigOption("custom.properties", dict, {"security.protocol": "PLAINTEXT"})
    assert AgentConfiguration({"custom.properties": {}}).get(option) == {}
    config = AgentConfiguration({"custom.properties": "not-a-map"})
    with pytest.raises(ValueError, match="custom.properties: expected dict"):
        config.get(option)


def test_get_bool_converts_string_values() -> None:
    """String booleans convert on read, including values loaded from legacy files."""
    config = AgentConfiguration({"enabled": "true", "disabled": "false"})
    assert config.get(ConfigOption("enabled", bool)) is True
    assert config.get(ConfigOption("disabled", bool)) is False


@pytest.mark.parametrize("value_type", [int, float])
def test_rejects_invalid_numeric_strings(value_type: type) -> None:
    config = AgentConfiguration()
    config.set_str("number", "invalid")
    with pytest.raises(ValueError, match="Invalid value for number"):
        config.get(ConfigOption("number", value_type))


@pytest.mark.parametrize("value", [True, False, 1.0, 1.9, "1.0"])
def test_integer_option_rejects_invalid_input_before_range_check(value: object) -> None:
    option = ConfigOption("count", int, constraint=NumericRange.at_least(0))
    config = AgentConfiguration({"count": value})
    with pytest.raises(
        ValueError, match="Invalid value for count: Expected an integer"
    ) as exc:
        config.get(option)
    assert str(value) not in str(exc.value)


@pytest.mark.parametrize(("value", "expected"), [(" 3 ", 3), ("1_000", 1000)])
def test_integer_option_accepts_python_integer_strings(
    value: str, expected: int
) -> None:
    config = AgentConfiguration()
    config.set_str("count", value)
    assert config.get(ConfigOption("count", int)) == expected


def test_get_str() -> None:
    config = AgentConfiguration({"str_key": "hello", "int_key": 42, "float_key": 3.14})

    assert config.get_str("str_key") == "hello"
    assert config.get_str("int_key") == "42"
    assert config.get_str("float_key") == "3.14"
    assert config.get_str("missing_key") is None
    assert config.get_str("missing_key", "default") == "default"


def test_get_with_config_option() -> None:
    data = {
        "config.str": "config.value",
        "config.int": 6789,
        "config.float": "45.5",
        "config.boolean": True,
    }

    config = AgentConfiguration(data)

    str_option = ConfigOption("config.str", str, "default_str")
    int_option = ConfigOption("config.int", int, 123)
    float_option = ConfigOption("config.float", float, 0.0)
    bool_option = ConfigOption("config.boolean", bool, False)

    assert config.get(str_option) == "config.value"
    assert config.get(int_option) == 6789
    assert config.get(float_option) == 45.5
    assert config.get(bool_option) is True

    missing_option = ConfigOption("missing.key1", int, 22)
    assert config.get(missing_option) == 22

    missing_key = ConfigOption("missing.key2", int, None)
    assert config.get(missing_key) is None


def test_get_with_default_value() -> None:
    default_str = ConfigOption("default.str", str, "default_value")
    default_int = ConfigOption("default.int", int, 100)
    default_double = ConfigOption("default.double", float, 2.5)
    default_targets = ConfigOption(
        "default.targets", list, [{"scope": "EVENT_ONLY", "level": "STANDARD"}]
    )

    config = AgentConfiguration()

    assert config.get(default_str) == "default_value"
    assert config.get(default_int) == 100
    assert config.get(default_double) == 2.5

    targets = config.get(default_targets)
    targets[0]["level"] = "OFF"
    targets.append({"scope": "ALL"})

    expected_targets = [{"scope": "EVENT_ONLY", "level": "STANDARD"}]
    assert config.get(default_targets) == expected_targets
    assert AgentConfiguration().get(default_targets) == expected_targets
    assert default_targets.get_default_value() == expected_targets


def test_get_with_null_and_default() -> None:
    nullable_str = ConfigOption("nullable.str", str, "default")

    config = AgentConfiguration({"nullable.str": None})

    assert config.get(nullable_str) == "default"
    assert config.get_str("nullable.str", "fallback") == "fallback"


@pytest.mark.parametrize("value", ["unknown", "", 123])
def test_trace_log_output_type_rejects_invalid_values(value: object) -> None:
    config = AgentConfiguration({"trace-log.output-type": value})
    with pytest.raises(ValueError, match="Invalid value for trace-log.output-type"):
        config.get(TraceLogOptions.OUTPUT_TYPE)


def test_trace_log_defaults_and_empty_targets_survive_json() -> None:
    config = AgentConfiguration()
    assert config.get(TraceLogOptions.TARGETS) == [
        TraceLogTarget.events(TraceLogLevel.STANDARD),
        TraceLogTarget.agent_runs(TraceLogLevel.STANDARD),
    ]
    assert config.get(TraceLogOptions.OUTPUT_TYPE) is LoggerType.SLF4J

    config.set(TraceLogOptions.TARGETS, [])
    config.set(TraceLogOptions.OUTPUT_TYPE, LoggerType.FILE)
    restored = AgentConfiguration.model_validate_json(config.model_dump_json())
    assert restored.get(TraceLogOptions.TARGETS) == []
    assert restored.get(TraceLogOptions.OUTPUT_TYPE) is LoggerType.FILE


@pytest.mark.parametrize(
    "category", ["event", "agent_run", "action", "tool", "llm", "parser", "subagent"]
)
def test_shorthand_matches_generic_scope_and_wildcard(category: str) -> None:
    option = TraceLogOptions.TARGETS
    for name in ("named", "com.foo.*", "*"):
        config = AgentConfiguration({option.get_key(): [{"scope": {category: name}}]})
        expected = TraceLogTarget.entity(category, None if name == "*" else name)
        assert config.get(option) == [expected]
        generic = AgentConfiguration()
        generic.set(option, [expected])
        assert config.get_conf_data() == generic.get_conf_data()


def test_trace_log_targets_preserve_omitted_level_and_custom_categories() -> None:
    option = TraceLogOptions.TARGETS
    config = AgentConfiguration()
    config.set(
        option,
        [
            TraceLogTarget.all(TraceLogLevel.OFF),
            TraceLogTarget.events(),
            TraceLogTarget.entity("embedding", "search", TraceLogLevel.VERBOSE),
        ],
    )
    assert config.get_conf_data()[option.get_key()] == [
        {"scope": "ALL", "level": "OFF"},
        {"scope": "EVENT_ONLY"},
        {
            "scope": {"entityType": "embedding", "entityName": "search"},
            "level": "VERBOSE",
        },
    ]
    config.get(option).clear()
    assert len(config.get(option)) == 3


def test_trace_log_maps_accept_enums_case_insensitive_presets_and_null_level() -> None:
    option = TraceLogOptions.TARGETS
    config = AgentConfiguration(
        {
            option.get_key(): [
                {"scope": TraceLogScope.ALL, "level": TraceLogLevel.VERBOSE},
                {"scope": "event_only", "level": "standard"},
                {"scope": {"entityType": "tool", "entityName": None}, "level": None},
            ]
        }
    )
    assert config.get(option) == [
        TraceLogTarget.all(TraceLogLevel.VERBOSE),
        TraceLogTarget.events(TraceLogLevel.STANDARD),
        TraceLogTarget.tools(),
    ]
    assert config.get_conf_data()[option.get_key()] == [
        {"scope": "ALL", "level": "VERBOSE"},
        {"scope": "EVENT_ONLY", "level": "STANDARD"},
        {"scope": {"entityType": "tool"}},
    ]


def test_trace_log_duplicate_aliases_preserve_levels_for_runtime_resolution() -> None:
    option = TraceLogOptions.TARGETS
    config = AgentConfiguration()
    config.set(
        option,
        [
            TraceLogTarget.events(),
            {"scope": {"event": "*"}, "level": "OFF"},
            {"scope": {"entityType": "event"}, "level": "STANDARD"},
        ],
    )
    assert config.get_conf_data()[option.get_key()] == [
        {"scope": "EVENT_ONLY"},
        {"scope": "EVENT_ONLY", "level": "OFF"},
        {"scope": "EVENT_ONLY", "level": "STANDARD"},
    ]


@pytest.mark.parametrize(
    "targets",
    [
        None,
        {},
        "ALL",
        [None],
        [{}],
        [{"scope": "ALL", "unknown": True}],
        [{"scope": "ALL", "level": "DEBUG"}],
        [{"scope": {"event": "created", "tool": "search"}}],
        [{"scope": {"event": "created", "entityType": "event"}}],
        [{"scope": {"event": None}}],
        [{"scope": {"event": " "}}],
        [{"scope": {"event": 1}}],
        [{"scope": {"event": "com.*.foo"}}],
        [{"scope": {"embedding": "search"}}],
        [{"scope": {"entityType": "event", "entityName": "*"}}],
    ],
)
def test_trace_log_targets_reject_malformed_configuration(targets) -> None:
    option = TraceLogOptions.TARGETS
    with pytest.raises(ValueError, match="Invalid trace-log.targets"):
        AgentConfiguration().set(option, targets)
    with pytest.raises(ValueError, match="Invalid trace-log.targets"):
        AgentConfiguration({option.get_key(): targets})
    config = AgentConfiguration()
    config.conf_data[option.get_key()] = targets
    with pytest.raises(ValueError, match="Invalid trace-log.targets"):
        config.get(option)


def test_trace_log_typed_constructor_input_is_json_native() -> None:
    option = TraceLogOptions.TARGETS
    config = AgentConfiguration({option.get_key(): [TraceLogTarget.tool("search")]})
    restored = AgentConfiguration.model_validate_json(config.model_dump_json())
    assert restored.get(option) == [TraceLogTarget.tool("search")]
    assert restored.get_conf_data()[option.get_key()] == [
        {"scope": {"entityType": "tool", "entityName": "search"}}
    ]


def test_duration_options_round_trip_through_plan_json() -> None:
    config = AgentConfiguration()
    assert config.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL) == timedelta(
        seconds=1
    )
    assert config.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT) == timedelta(
        milliseconds=-1
    )
    assert config.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL) == timedelta(
        0
    )
    assert is_positive(config.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT)) is False

    config.set(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL, timedelta(seconds=30))
    config.set(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT, timedelta(minutes=5))
    config.set(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL, timedelta(0))
    assert config.get_conf_data()["model.retry-wait-interval"] == "30 s"
    assert config.get_conf_data()["async.batch.timeout"] == "5 min"
    assert config.get_conf_data()["short-term-memory.state-ttl"] == "0 ms"
    assert config.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT) == timedelta(minutes=5)

    plan = AgentPlan(actions={}, config=config)
    restored = AgentPlan.model_validate_json(plan.model_dump_json())
    assert restored.config.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT) == timedelta(
        minutes=5
    )
    assert restored.config.get_conf_data() == config.get_conf_data()


def test_duration_strings_keep_disable_sentinels_and_reject_floating_point_values() -> (
    None
):
    disabled = AgentConfiguration(
        {
            "async.batch.timeout": "-1 ms",
            "short-term-memory.state-ttl": "0 s",
            "model.retry-wait-interval": "0 s",
        }
    )
    assert is_positive(disabled.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT)) is False
    assert (
        is_positive(disabled.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL))
        is False
    )
    assert disabled.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL) == timedelta(0)
    enabled = AgentConfiguration({"async.batch.timeout": "100 ms"})
    assert enabled.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT) == timedelta(
        milliseconds=100
    )

    with pytest.raises(ValueError, match="model.retry-wait-interval") as error:
        AgentConfiguration({"model.retry-wait-interval": 1.5}).get(
            AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL
        )
    assert "an integer" in str(error.value)


def test_duration_options_keep_microseconds_on_read_and_write() -> None:
    timeout = AgentConfiguration({"async.batch.timeout": "1500 us"})
    assert timeout.get(AgentExecutionOptions.ASYNC_BATCH_TIMEOUT) == timedelta(
        microseconds=1500
    )
    retry = AgentConfiguration({"model.retry-wait-interval": "1500 us"})
    assert retry.get(AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL) == timedelta(
        microseconds=1500
    )
    assert AgentConfiguration({"model.retry-wait-interval": "1500 ms"}).get(
        AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL
    ) == timedelta(milliseconds=1500)
    ttl = AgentConfiguration({"short-term-memory.state-ttl": "1500 us"})
    assert ttl.get(ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL) == timedelta(
        microseconds=1500
    )
    assert AgentConfiguration({"short-term-memory.state-ttl": "500 us"}).get(
        ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL
    ) == timedelta(microseconds=500)
    assert AgentConfiguration({"short-term-memory.state-ttl": "1000 us"}).get(
        ShortTermMemoryOptions.SHORT_TERM_MEMORY_STATE_TTL
    ) == timedelta(milliseconds=1)
    stored = AgentConfiguration()
    stored.set(
        AgentExecutionOptions.MODEL_RETRY_WAIT_INTERVAL, timedelta(microseconds=1500)
    )
    assert stored.get_conf_data()["model.retry-wait-interval"] == "1500 us"


def test_trace_log_target_error_identifies_list_entry() -> None:
    with pytest.raises(ValueError, match="trace-log.targets: target 1: unknown field"):
        AgentConfiguration().set(
            TraceLogOptions.TARGETS,
            [TraceLogTarget.all(), {"scope": {"unknown": "search"}}],
        )


class _TestMode(Enum):
    ENABLED = "enabled"


@pytest.mark.parametrize("value", [_TestMode.ENABLED, "ENABLED", "enabled"])
def test_generic_enum_configuration(value):
    option = ConfigOption("custom.mode", _TestMode)
    config = AgentConfiguration()
    config.set(option, value)
    restored = AgentConfiguration.model_validate_json(config.model_dump_json())
    assert restored.get(option) is _TestMode.ENABLED
