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
"""Client-side Java/Python ConfigOption parity check.

Loads the Java API JAR into a PyFlink gateway process and compares each
explicitly declared Python ``ConfigOption`` against the Java definition.
Invoked by ``test_java_config_in_python.sh`` (not inside the Pemja worker), so
using ``get_gateway()`` here is intentional and separate from runtime import
safety.
"""

from contextlib import contextmanager
from datetime import timedelta
from enum import Enum
from pathlib import Path
from typing import Any, Iterator

from py4j.java_collections import JavaList, JavaMap
from py4j.java_gateway import JavaObject
from py4j.protocol import Py4JJavaError

from flink_agentic_streams.api.configuration import (
    AllowedValues,
    ConfigOption,
    NonBlank,
    NumericRange,
)
from flink_agentic_streams.api.core_options import (
    ActionStateReuseMode,
    ActionStateStoreOptions,
    AgentExecutionOptions,
    MemoryEventOptions,
    ReActLoopBudgetOptions,
    TraceLogLevel,
    TraceLogOptions,
    TraceLogScope,
)
from flink_agentic_streams.api.memory.long_term_memory import LongTermMemoryOptions
from flink_agentic_streams.api.memory.short_term_memory import (
    ShortTermMemoryOptions,
    ShortTermMemoryTtlUpdate,
    ShortTermMemoryTtlVisibility,
)
from flink_agentic_streams.api.skills import SkillOptions
from flink_agentic_streams.api.trace_log import TraceLogTarget, _serialize_targets

_JAVA_PRIMITIVE_TYPE_TO_PYTHON: dict[str, type] = {
    "java.lang.String": str,
    "java.lang.Integer": int,
    "java.lang.Long": int,
    "java.lang.Boolean": bool,
    "java.lang.Float": float,
    "java.lang.Double": float,
    "java.time.Duration": timedelta,
    "java.util.List": list,
    "java.util.Map": dict,
    "java.lang.Object": object,
}

_JAVA_TTL_ENUM_TO_PYTHON: dict[str, type[Enum]] = {
    "org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions$TtlUpdate": (
        ShortTermMemoryTtlUpdate
    ),
    "org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions$TtlVisibility": (
        ShortTermMemoryTtlVisibility
    ),
}


def collect_python_config_options(
    python_options_class: type,
) -> dict[str, ConfigOption]:
    """Return ``{FIELD_NAME: ConfigOption}`` declared on a Python options class."""
    return {
        name: value
        for name, value in vars(python_options_class).items()
        if not name.startswith("_") and isinstance(value, ConfigOption)
    }


def collect_java_config_options(java_options_class: Any, jvm: Any) -> dict[str, Any]:
    """Return ``{FIELD_NAME: ConfigOption}`` from Java static fields via reflection."""
    modifier = jvm.java.lang.reflect.Modifier
    class_loader = jvm.java.lang.Thread.currentThread().getContextClassLoader()
    java_config_option_class = class_loader.loadClass(
        "org.apache.flink.agenticstreams.api.configuration.ConfigOption"
    )
    options: dict[str, Any] = {}
    for field in java_options_class.getDeclaredFields():
        if not modifier.isStatic(field.getModifiers()):
            continue
        if not java_config_option_class.isAssignableFrom(field.getType()):
            continue
        field.setAccessible(True)
        options[field.getName()] = field.get(None)
    return options


def _java_type_matches_python(java_type_name: str, python_config_type: type) -> bool:
    if java_type_name in _JAVA_TTL_ENUM_TO_PYTHON:
        return python_config_type is _JAVA_TTL_ENUM_TO_PYTHON[java_type_name]
    expected_primitive = _JAVA_PRIMITIVE_TYPE_TO_PYTHON.get(java_type_name)
    java_simple_name = java_type_name.rsplit(".", maxsplit=1)[-1]
    if "$" in java_simple_name:
        java_simple_name = java_simple_name.split("$", maxsplit=1)[-1]

    if expected_primitive is not None:
        return python_config_type is expected_primitive

    return python_config_type.__name__ == java_simple_name


def _normalize_java_collection(value: Any) -> Any:
    if isinstance(value, JavaMap):
        return {key: _normalize_java_collection(item) for key, item in value.items()}
    if isinstance(value, JavaList):
        return [_normalize_java_collection(item) for item in value]
    if (
        isinstance(value, JavaObject)
        and value.getClass().getName()
        == "org.apache.flink.agenticstreams.api.logger.TraceLogTarget"
    ):
        return _normalize_java_collection(value.toConfig())
    return value


def normalize_java_default(
    java_default: Any, java_type_name: str, python_config_type: type
) -> Any:
    """Convert a Java default value into a Python-comparable form.

    The caller has already checked that the Java and Python option types match.
    A Python ``Enum`` subclass is converted from ``java_default.name()``.
    """
    if java_default is None:
        return None

    if python_config_type is list:
        return [_normalize_java_collection(item) for item in java_default]
    if python_config_type is dict:
        return _normalize_java_collection(java_default)

    # A negative Duration is a negative second count plus a non-negative
    # nano-of-second; ``-1 ms`` is -1s + 999_000_000ns. timedelta normalizes
    # that pair to the same value Python stores.
    if java_type_name == "java.time.Duration":
        return timedelta(
            seconds=int(java_default.getSeconds()),
            microseconds=int(java_default.getNano()) // 1000,
        )

    if isinstance(python_config_type, type) and issubclass(python_config_type, Enum):
        return python_config_type[java_default.name()]

    if python_config_type is int and isinstance(java_default, int | float):
        return int(java_default)

    return java_default


def assert_python_option_matches_java(
    option_name: str,
    python_option: ConfigOption,
    java_option: Any,
) -> None:
    """Compare option metadata, including requiredness and structured constraints."""
    python_config_type = python_option.get_type()
    java_type_name = java_option.getType().getTypeName()

    assert python_option.get_key() == java_option.getKey(), (
        f"{option_name}: key mismatch "
        f"(python={python_option.get_key()!r}, java={java_option.getKey()!r})"
    )
    assert _java_type_matches_python(java_type_name, python_config_type), (
        f"{option_name}: type mismatch "
        f"(python={python_config_type!r}, java={java_type_name!r})"
    )

    python_default = python_option.get_default_value()
    if python_option.get_key() == TraceLogOptions.TARGETS.get_key():
        python_default = _serialize_targets(python_default)
    java_default = normalize_java_default(
        java_option.getDefaultValue(),
        java_type_name,
        python_config_type,
    )
    assert python_default == java_default, (
        f"{option_name}: default mismatch "
        f"(python={python_default!r}, java={java_default!r})"
    )

    assert python_option.is_required() == java_option.isRequired(), option_name
    assert python_option.get_description() == java_option.getDescription(), option_name
    rule = python_option.get_constraint()
    java_rule = java_option.getConstraint()
    if rule is None:
        assert java_rule is None, option_name
    else:
        assert java_rule is not None, option_name
        assert java_rule.getClass().getSimpleName() == type(rule).__name__, option_name
        if isinstance(rule, NumericRange):
            assert (rule.minimum, rule.maximum) == (
                java_rule.getMinimum(),
                java_rule.getMaximum(),
            ), option_name
            assert rule.minimum_inclusive == java_rule.isMinimumInclusive(), option_name
            assert rule.maximum_inclusive == java_rule.isMaximumInclusive(), option_name
        elif isinstance(rule, AllowedValues):
            choices = [
                normalize_java_default(value, java_type_name, python_config_type)
                for value in java_rule.getValues()
            ]
            assert len(choices) == len(rule.values), option_name
            assert all(value in choices for value in rule.values), option_name


def assert_options_class_matches_java(
    python_options_class: type,
    java_options_class: Any,
    jvm: Any,
) -> None:
    """Compare Python and Java ConfigOption declarations in both directions."""
    python_options = collect_python_config_options(python_options_class)
    java_options = collect_java_config_options(java_options_class, jvm)

    python_names = set(python_options)
    java_names = set(java_options)
    assert python_names == java_names, (
        f"{python_options_class.__name__}: option field name mismatch "
        f"(python-only={sorted(python_names - java_names)!r}, "
        f"java-only={sorted(java_names - python_names)!r})"
    )

    for option_name in sorted(python_names):
        assert_python_option_matches_java(
            option_name,
            python_options[option_name],
            java_options[option_name],
        )


def assert_enum_matches_java(python_enum: type[Enum], java_enum_class: Any) -> None:
    """Compare enum names used inside trace log targets."""
    java_names = {value.name() for value in java_enum_class.getEnumConstants()}
    assert set(python_enum.__members__) == java_names, (
        f"{python_enum.__name__}: enum values differ "
        f"(python={sorted(python_enum.__members__)!r}, java={sorted(java_names)!r})"
    )


def assert_trace_log_target_factories_match_java(jvm: Any) -> None:
    """Compare canonical wire values from typed factories across both languages."""
    java_target = jvm.org.apache.flink.agenticstreams.api.logger.TraceLogTarget
    java_level = jvm.org.apache.flink.agenticstreams.api.logger.TraceLogLevel
    factories = (
        ("all", None),
        ("events", "event"),
        ("agent_runs", "agent_run"),
        ("actions", "action"),
        ("tools", "tool"),
        ("llms", "llm"),
        ("model_routers", "model_router"),
        ("parsers", "parser"),
        ("subagents", "subagent"),
    )

    def java_factory(name: str) -> Any:
        first, *rest = name.split("_")
        return getattr(java_target, first + "".join(word.title() for word in rest))

    for plural, singular in factories:
        for level in (None, *TraceLogLevel):
            python_args = [] if level is None else [level]
            java_args = [] if level is None else [getattr(java_level, level.name)]
            python_target = getattr(TraceLogTarget, plural)(*python_args)
            target = java_factory(plural)(*java_args)
            assert _serialize_targets([python_target])[0] == _normalize_java_collection(
                target
            ), (plural, level)
            if singular is not None:
                for name in ("named", "com.example.*"):
                    python_target = getattr(TraceLogTarget, singular)(
                        name, *python_args
                    )
                    target = java_factory(singular)(name, *java_args)
                    assert _serialize_targets([python_target])[0] == (
                        _normalize_java_collection(target)
                    ), (singular, name, level)
    for name in (None, "search"):
        python_target = TraceLogTarget.entity("embedding", name, TraceLogLevel.VERBOSE)
        target = java_target.entity("embedding", name, java_level.VERBOSE)
        assert _serialize_targets([python_target])[0] == _normalize_java_collection(
            target
        )


def _java_config_value(value: Any, jvm: Any) -> Any:
    if isinstance(value, dict):
        result = jvm.java.util.LinkedHashMap()
        for key, item in value.items():
            result.put(key, _java_config_value(item, jvm))
        return result
    if isinstance(value, list):
        result = jvm.java.util.ArrayList()
        for item in value:
            result.add(_java_config_value(item, jvm))
        return result
    return value


def assert_trace_log_target_validation_matches_java(jvm: Any) -> None:
    """Run raw configuration examples through both shared target codecs."""
    java_target = jvm.org.apache.flink.agenticstreams.api.logger.TraceLogTarget
    examples = [
        [],
        [{"scope": "all", "level": "verbose"}],
        [{"scope": "EVENT_ONLY", "level": None}],
        [{"scope": {"entityType": "embedding", "entityName": "search"}}],
        [{"scope": {"entityType": "tool", "entityName": None}}],
        [
            {"scope": "EVENT_ONLY"},
            {"scope": {"entityType": "event"}, "level": "OFF"},
            {"scope": {"event": "*"}, "level": "STANDARD"},
        ],
        None,
        {},
        "ALL",
        [None],
        [{}],
        [{"scope": "ALL", "unknown": True}],
        [{"scope": "ALL", "level": "DEBUG"}],
        [{"scope": "ALL", "level": 1}],
        [{"scope": {"event": "created", "tool": "search"}}],
        [{"scope": {"event": "created", "entityType": "event"}}],
        [{"scope": {"event": None}}],
        [{"scope": {"event": " "}}],
        [{"scope": {"event": 1}}],
        [{"scope": {"event": "com.*.foo"}}],
        [{"scope": {"embedding": "search"}}],
        [{"scope": {"entityType": "event", "entityName": "*"}}],
    ]
    for category in (
        "event",
        "agent_run",
        "action",
        "tool",
        "llm",
        "model_router",
        "parser",
        "subagent",
    ):
        examples.extend(
            [{"scope": {category: name}}] for name in ("named", "com.example.*", "*")
        )
    for raw in examples:
        python_result = None
        python_error = False
        try:
            python_result = _serialize_targets(raw)
        except ValueError:
            python_error = True
        java_result = None
        java_error = False
        try:
            java_result = _normalize_java_collection(
                java_target.parseTargets(_java_config_value(raw, jvm))
            )
        except Py4JJavaError as error:
            if (
                error.java_exception.getClass().getName()
                != "java.lang.IllegalArgumentException"
            ):
                raise
            java_error = True
        assert python_error == java_error, (raw, python_error, java_error)
        if not python_error:
            assert python_result == java_result, (raw, python_result, java_result)


@contextmanager
def _expect_option_error(error_type: type[Exception], key: str) -> Iterator[None]:
    try:
        yield
    except error_type as error:
        if isinstance(error, Py4JJavaError):
            cause = error.java_exception
            assert cause.getClass().getName() == "java.lang.IllegalArgumentException"
            message = cause.getMessage()
        else:
            message = str(error)
    else:
        message = f"Expected invalid configuration for {key}"
        raise AssertionError(message)
    assert message.startswith(f"{key}:"), message


def assert_option_contracts_match_java(jvm: Any) -> None:
    """Compare declarations and validation of converted values in both languages."""
    api = jvm.org.apache.flink.agenticstreams.api.configuration
    integer = jvm.java.lang.Class.forName("java.lang.Integer")
    choices = jvm.java.util.HashSet()
    choices.add(3)
    choices.add(1)
    cases = (
        (
            "choice",
            AllowedValues([1, 3]),
            api.AllowedValues(choices),
            True,
            None,
            (1, 3),
            (2,),
        ),
        (
            "closed",
            NumericRange.closed(1, 3),
            api.NumericRange.closed(1, 3),
            False,
            2,
            (1, 2, 3),
            (0, 4),
        ),
        (
            "closed-open",
            NumericRange.closed_open(1, 3),
            api.NumericRange.closedOpen(1, 3),
            False,
            2,
            (1, 2),
            (3,),
        ),
        (
            "open",
            NumericRange.open(1, 3),
            api.NumericRange.open(1, 3),
            False,
            None,
            (2,),
            (1, 3),
        ),
        (
            "open-closed",
            NumericRange.open_closed(1, 3),
            api.NumericRange.openClosed(1, 3),
            False,
            None,
            (2, 3),
            (1, 4),
        ),
        (
            "strict-lower",
            NumericRange.greater_than(1),
            api.NumericRange.greaterThan(1),
            False,
            None,
            (2, 4),
            (0, 1),
        ),
        (
            "strict-upper",
            NumericRange.less_than(3),
            api.NumericRange.lessThan(3),
            False,
            None,
            (0, 2),
            (3, 4),
        ),
        (
            "lower",
            NumericRange.at_least(1),
            api.NumericRange.atLeast(1),
            False,
            None,
            (1, 4),
            (0,),
        ),
        (
            "upper",
            NumericRange.at_most(3),
            api.NumericRange.atMost(3),
            False,
            None,
            (0, 3),
            (4,),
        ),
    )
    for key, rule, java_rule, required, default, accepted, rejected in cases:
        option = ConfigOption(
            key,
            int,
            default,
            required=required,
            description="Number of attempts",
            constraint=rule,
        )
        builder = api.ConfigOption.builder(key, integer).description(
            "Number of attempts"
        )
        if required:
            builder.required()
        java_option = builder.constraint(java_rule).defaultValue(default).build()
        assert_python_option_matches_java(key, option, java_option)
        if required:
            with _expect_option_error(ValueError, key):
                option.validate(None)
            with _expect_option_error(Py4JJavaError, key):
                java_option.validate(None)
        else:
            assert option.validate(None) is java_option.validate(None) is None

        for value in accepted:
            assert option.validate(value) == java_option.validate(value) == value
        for value in rejected:
            with _expect_option_error(ValueError, key):
                option.validate(value)
            with _expect_option_error(Py4JJavaError, key):
                java_option.validate(value)

        invalid_default = rejected[0]
        with _expect_option_error(ValueError, key):
            ConfigOption(key, int, invalid_default, constraint=rule)
        with _expect_option_error(Py4JJavaError, key):
            api.ConfigOption.builder(key, integer).constraint(java_rule).defaultValue(
                invalid_default
            ).build()

    with _expect_option_error(ValueError, "limit"):
        ConfigOption("limit", int, constraint=NumericRange.at_most(1.0))
    with _expect_option_error(Py4JJavaError, "limit"):
        api.ConfigOption.builder("limit", integer).constraint(
            api.NumericRange.atMost(1.0)
        ).build()

    with _expect_option_error(ValueError, "required"):
        ConfigOption("required", int, 1, required=True)
    with _expect_option_error(Py4JJavaError, "required"):
        api.ConfigOption.builder("required", integer).required().defaultValue(1).build()

    string = jvm.java.lang.Class.forName("java.lang.String")
    option = ConfigOption("name", str, constraint=NonBlank())
    java_option = (
        api.ConfigOption.builder("name", string).constraint(api.NonBlank()).build()
    )
    assert_python_option_matches_java("name", option, java_option)
    assert option.validate("  x  ") == java_option.validate("  x  ") == "  x  "
    for blank in ("", " \t\n", "\u3000"):
        with _expect_option_error(ValueError, "name"):
            option.validate(blank)
        with _expect_option_error(Py4JJavaError, "name"):
            java_option.validate(blank)

    java_level = jvm.org.apache.flink.agenticstreams.api.logger.TraceLogLevel
    levels = jvm.java.util.HashSet()
    levels.add(java_level.STANDARD)
    option = ConfigOption(
        "level", TraceLogLevel, constraint=AllowedValues([TraceLogLevel.STANDARD])
    )
    java_option = (
        api.ConfigOption.builder("level", java_level.STANDARD.getDeclaringClass())
        .constraint(api.AllowedValues(levels))
        .build()
    )
    assert_python_option_matches_java("level", option, java_option)
    assert (
        option.validate(TraceLogLevel.STANDARD).name
        == java_option.validate(java_level.STANDARD).name()
    )
    with _expect_option_error(ValueError, "level"):
        option.validate(TraceLogLevel.OFF)
    with _expect_option_error(Py4JJavaError, "level"):
        java_option.validate(java_level.OFF)


def main() -> None:
    # Deferred so unit tests can import the comparer without a PyFlink gateway.
    from pyflink.java_gateway import get_gateway
    from pyflink.util.java_utils import add_jars_to_context_class_loader

    current_dir = Path(__file__).parent

    jars = Path(current_dir).glob("../../../../../api/target/flink-agentic-streams-api-*.jar")
    jar_urls = [f"file:///{jar.resolve()}" for jar in jars]
    add_jars_to_context_class_loader(jar_urls)

    jvm = get_gateway().jvm
    class_loader = jvm.java.lang.Thread.currentThread().getContextClassLoader()
    java_action_state_options = class_loader.loadClass(
        "org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions"
    )
    assert_options_class_matches_java(
        TraceLogOptions,
        class_loader.loadClass("org.apache.flink.agenticstreams.api.logger.TraceLogOptions"),
        jvm,
    )
    java_agent_execution_options = class_loader.loadClass(
        "org.apache.flink.agenticstreams.api.agents.AgentExecutionOptions"
    )
    java_memory_event_options = class_loader.loadClass(
        "org.apache.flink.agenticstreams.api.configuration.MemoryEventOptions"
    )
    java_skill_options = class_loader.loadClass(
        "org.apache.flink.agenticstreams.api.skills.SkillOptions"
    )

    assert_options_class_matches_java(
        ActionStateStoreOptions, java_action_state_options, jvm
    )
    assert_options_class_matches_java(
        AgentExecutionOptions, java_agent_execution_options, jvm
    )
    assert_options_class_matches_java(
        MemoryEventOptions, java_memory_event_options, jvm
    )
    assert_options_class_matches_java(
        ReActLoopBudgetOptions,
        class_loader.loadClass(
            "org.apache.flink.agenticstreams.api.agents.ReActLoopBudgetOptions"
        ),
        jvm,
    )
    assert_options_class_matches_java(SkillOptions, java_skill_options, jvm)
    assert_options_class_matches_java(
        ShortTermMemoryOptions,
        class_loader.loadClass(
            "org.apache.flink.agenticstreams.api.memory.ShortTermMemoryOptions"
        ),
        jvm,
    )
    assert_options_class_matches_java(
        LongTermMemoryOptions.Mem0,
        class_loader.loadClass(
            "org.apache.flink.agenticstreams.api.memory.LongTermMemoryOptions$Mem0"
        ),
        jvm,
    )
    for java_enum_name, python_enum in _JAVA_TTL_ENUM_TO_PYTHON.items():
        assert_enum_matches_java(
            python_enum,
            class_loader.loadClass(java_enum_name),
        )
    assert_enum_matches_java(
        ActionStateReuseMode,
        class_loader.loadClass(
            "org.apache.flink.agenticstreams.api.configuration."
            "ActionStateStoreOptions$ActionStateReuseMode"
        ),
    )
    assert_option_contracts_match_java(jvm)
    assert_trace_log_target_factories_match_java(jvm)
    assert_trace_log_target_validation_matches_java(jvm)
    for python_enum in (TraceLogLevel, TraceLogScope):
        assert_enum_matches_java(
            python_enum,
            class_loader.loadClass(
                f"org.apache.flink.agenticstreams.api.logger.{python_enum.__name__}"
            ),
        )


if __name__ == "__main__":
    main()
