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
"""Tests for declaration discovery and Resource argument parsing."""

from datetime import timedelta
from enum import Enum
from pathlib import Path

import pytest
from pydantic import ValidationError

from flink_agentic_streams.api.configuration import NumericRange
from flink_agentic_streams.api.resource_configuration import ResourceConfiguration
from flink_agentic_streams.api.resource_option import ResourceOption


class Mode(Enum):
    FAST = "quick"


class Options(ResourceConfiguration):
    MODELS = ResourceOption("models", list)
    HOST = ResourceOption("host", str, required=True)
    COUNT = ResourceOption("count", int, 2, constraint=NumericRange(1))
    ENABLED = ResourceOption("enabled", bool)
    WEIGHT = ResourceOption("weight", float)
    MODE = ResourceOption("mode", Mode)
    TIMEOUT = ResourceOption("timeout", timedelta)
    LABEL = ResourceOption("optional-label", str)
    PAYLOAD = ResourceOption("payload", object, default="")


def test_resolves_inherited_and_declared_options() -> None:
    class ServerOptions(Options):
        PORT = ResourceOption("port", int, required=True)

    server = ServerOptions.from_arguments({"host": "demo", "port": "8080"})
    assert server.get(Options.HOST) == "demo"
    assert server.get(ServerOptions.PORT) == 8080


def test_partial_arguments_validate_only_supplied_values():
    assert Options._parse_partial_arguments({"count": "3", "optional-label": None}) == {
        "count": 3,
        "optional-label": None,
    }
    for arguments in ({"count": None}, {"host": None}, {"count": 0}, {"extra": 1}):
        with pytest.raises(ValidationError):
            Options._parse_partial_arguments(arguments)
    with pytest.raises(ValidationError, match="host"):
        Options.from_arguments({"count": 3})


def test_resolves_declared_values_and_defaults() -> None:
    defaults = Options.from_arguments({"host": "demo"})
    assert defaults.get(Options.HOST) == "demo"
    assert defaults.get(Options.COUNT) == 2
    assert defaults.get(Options.LABEL) is None
    explicit = Options.from_arguments(
        {"host": "demo", "count": "3", "optional-label": None}
    )
    assert explicit.get(Options.COUNT) == 3
    assert explicit.get(Options.LABEL) is None


def test_object_default_applies_only_to_missing_arguments() -> None:
    defaults = Options.from_arguments({"host": "demo"})
    assert defaults.get(Options.PAYLOAD) == ""
    explicit = Options.from_arguments({"host": "demo", "payload": False})
    assert explicit.get(Options.PAYLOAD) is False
    with pytest.raises(ValidationError, match="payload"):
        Options.from_arguments({"host": "demo", "payload": None})


def test_resource_arguments_keep_context_separate_from_options() -> None:
    context = object()
    arguments = {"host": "demo", "count": "3", "resource_context": context}
    parsed = Options._parse_resource_arguments(arguments)
    assert parsed["resource_context"] is context
    assert parsed["count"] == 3
    assert arguments == {"host": "demo", "count": "3", "resource_context": context}
    assert "resource_context" not in Options._parse_resource_arguments({"host": "demo"})
    with pytest.raises(ValidationError, match="resource_context"):
        Options.from_arguments(arguments)
    with pytest.raises(ValidationError, match="skills_sources"):
        Options._parse_resource_arguments({**arguments, "skills_sources": []})


@pytest.mark.parametrize("value", [None, False, 3.0, 1.5, "3.0", 0])
def test_rejects_invalid_values_before_reading(value: object) -> None:
    with pytest.raises(ValidationError, match="count"):
        Options.from_arguments({"host": "demo", "count": value})


def test_checks_missing_unknown_and_duplicate_keys() -> None:
    with pytest.raises(ValidationError, match="host"):
        Options.from_arguments({})
    with pytest.raises(ValidationError, match="typo"):
        Options.from_arguments({"host": "demo", "typo": 3})

    class Duplicate(Options):
        OTHER = ResourceOption("host", str)

    with pytest.raises(ValueError, match="Duplicate resource option: host"):
        Duplicate.from_arguments({})


def test_rejects_foreign_option_with_same_key() -> None:
    options = Options.from_arguments({"host": "demo"})
    foreign = ResourceOption("host", str, required=True)
    with pytest.raises(ValueError, match="host"):
        options.get(foreign)


@pytest.mark.parametrize(("value", "expected"), [(" 3 ", 3), ("1_000", 1000)])
def test_parses_integer_strings(value: str, expected: int) -> None:
    assert (
        Options.from_arguments({"host": "demo", "count": value}).get(Options.COUNT)
        == expected
    )


@pytest.mark.parametrize(
    "value", [True, 3, 1.2, {"a": 1}, ["demo"], b"demo", Path("demo")]
)
def test_rejects_non_string_inputs(value: object) -> None:
    for parse in (Options.from_arguments, Options._parse_partial_arguments):
        with pytest.raises(ValidationError, match="host") as exc:
            parse({"host": value})
        assert exc.value.errors()[0]["type"] == "string_type"


@pytest.mark.parametrize("mode", [Mode.FAST, "fAsT", "QuIcK"])
def test_parses_enum_names_and_values(mode: object) -> None:
    assert (
        Options.from_arguments({"host": "demo", "mode": mode}).get(Options.MODE)
        is Mode.FAST
    )


def test_converts_resource_arguments() -> None:
    args = Options.from_arguments(
        {"host": "3", "timeout": 3, "enabled": "tRuE", "weight": "1.5"}
    )
    assert args.get(Options.HOST) == "3"
    assert args.get(Options.TIMEOUT) == timedelta(milliseconds=3)
    assert args.get(Options.ENABLED) is True
    assert args.get(Options.WEIGHT) == 1.5
    args = Options.from_arguments(
        {"host": "demo", "timeout": "-1 s", "enabled": "FALSE"}
    )
    assert args.get(Options.TIMEOUT) == timedelta(seconds=-1)
    assert args.get(Options.ENABLED) is False


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("enabled", "yes"),
        ("enabled", "flase"),
        ("enabled", " true "),
        ("enabled", 1),
        ("timeout", "1 ns"),
        ("weight", True),
        ("mode", "unknown"),
        ("models", "abc"),
        ("host", None),
    ],
)
def test_rejects_invalid_conversions(key: str, value: object) -> None:
    with pytest.raises(ValidationError, match=key):
        Options.from_arguments({"host": "demo", key: value})


SECRET_INPUT = "resource-parameter-sentinel-value"


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("count", SECRET_INPUT),
        ("weight", SECRET_INPUT),
        ("mode", SECRET_INPUT),
        ("timeout", SECRET_INPUT),
        ("format", SECRET_INPUT),
    ],
)
def test_default_messages_omit_input_values(key: str, value: object) -> None:
    error = None
    try:
        Options.from_arguments({"host": "demo", key: value})
    except ValidationError as exc:
        error = exc
    assert error is not None
    assert SECRET_INPUT not in str(error)
    assert key in str(error)
    assert error.__cause__ is None
    assert error.__context__ is None


def test_default_messages_omit_nested_map_values() -> None:
    error = None
    try:
        Options.from_arguments(
            {"host": "demo", "default_headers": {"X-Secret": SECRET_INPUT}}
        )
    except ValidationError as exc:
        error = exc
    assert error is not None
    assert SECRET_INPUT not in str(error)
    assert "default_headers" in str(error)
