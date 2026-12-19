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

from collections.abc import Callable
from datetime import timedelta
from enum import Enum
from typing import Any

import pytest
from pydantic import ConfigDict, ValidationError, field_validator, model_validator

from flink_agents.api.configuration import AllowedValues, NumericRange
from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.resource_configuration import ResourceConfiguration
from flink_agents.api.resource_option import ResourceOption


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
    with pytest.raises(ValueError, match="count"):
        options.get(ResourceOption("count", str))


@pytest.mark.parametrize(("value", "expected"), [(" 3 ", 3), ("1_000", 1000)])
def test_parses_integer_strings(value: str, expected: int) -> None:
    assert (
        Options.from_arguments({"host": "demo", "count": value}).get(Options.COUNT)
        == expected
    )


@pytest.mark.parametrize(
    ("value", "expected"), [(True, "True"), ({"a": 1}, "{'a': 1}")]
)
def test_stringifies_non_null_inputs(value: object, expected: str) -> None:
    assert Options.from_arguments({"host": value}).get(Options.HOST) == expected


@pytest.mark.parametrize("mode", [Mode.FAST, "fAsT", "QuIcK"])
def test_parses_enum_names_and_values(mode: object) -> None:
    assert (
        Options.from_arguments({"host": "demo", "mode": mode}).get(Options.MODE)
        is Mode.FAST
    )


def test_converts_resource_arguments() -> None:
    args = Options.from_arguments(
        {"host": 3, "timeout": 3, "enabled": "tRuE", "weight": "1.5"}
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


SECRET = "sentinel-secret-value-1633"


class _DetailedOptions(ResourceConfiguration):
    API_KEY = ResourceOption("api_key", str, required=True)
    COUNT = ResourceOption("count", int, constraint=NumericRange(1))
    WEIGHT = ResourceOption("weight", float)
    ENABLED = ResourceOption("enabled", bool)
    MODE = ResourceOption("mode", Mode)
    TIMEOUT = ResourceOption("timeout", timedelta)
    HEADERS = ResourceOption("default_headers", dict)
    FORMAT = ResourceOption(
        "format", str, constraint=AllowedValues(("query", "document"))
    )


class _ValidatedResource(Resource):
    model_config = ConfigDict(arbitrary_types_allowed=True, extra="forbid")

    api_key: str
    headers: dict[str, str] | None = None

    @classmethod
    def resource_type(cls) -> ResourceType:
        return ResourceType.CHAT_MODEL

    @field_validator("api_key")
    @classmethod
    def _check_api_key(cls, value: str) -> str:
        if not value.strip():
            msg = f"api_key: invalid key {value}"
            raise ValueError(msg)
        return value

    @model_validator(mode="after")
    def _check_headers(self) -> "_ValidatedResource":
        if self.headers and "X-Secret" in self.headers:
            msg = f"headers: invalid value {self.headers['X-Secret']}"
            raise ValueError(msg)
        return self


def _assert_value_free_error(
    error: BaseException, key: str, expected: str | None = None
) -> None:
    assert isinstance(error, ValidationError)
    rendered = (
        str(error),
        repr(error.errors()),
        error.json(),
        repr(error.__cause__),
        repr(error.__context__),
    )
    assert all(SECRET not in text for text in rendered)
    assert error.__cause__ is None
    assert error.__context__ is None
    assert key in str(error)
    if expected is not None:
        assert expected.lower() in str(error).lower()
    assert all(detail.get("input") is None for detail in error.errors())


def _expect_validation_error(call: Callable[[], object]) -> ValidationError:
    with pytest.raises(ValidationError) as caught:
        call()
    return caught.value


@pytest.mark.parametrize(
    ("key", "value", "expected"),
    [
        ("count", SECRET, "expected an integer"),
        ("weight", SECRET, "valid number"),
        ("enabled", SECRET, "true or false"),
        ("mode", SECRET, "expected one of [fast]"),
        ("timeout", SECRET, "duration"),
        ("timeout", f"5 {SECRET}", "duration"),
        ("default_headers", SECRET, "dictionary"),
        ("format", SECRET, "expected one of [query, document]"),
    ],
)
def test_validation_errors_hide_values_and_explain_expected_types(
    key: str, value: Any, expected: str
) -> None:
    error = _expect_validation_error(
        lambda: _DetailedOptions.from_arguments({"api_key": SECRET, key: value})
    )
    _assert_value_free_error(error, key, expected)


def test_validation_errors_cover_constraints_missing_and_unknown_keys() -> None:
    constraint = _expect_validation_error(
        lambda: _DetailedOptions.from_arguments({"api_key": SECRET, "count": 0})
    )
    _assert_value_free_error(constraint, "count", "below minimum 1")

    missing = _expect_validation_error(
        lambda: _DetailedOptions.from_arguments({"default_headers": {"X": SECRET}})
    )
    _assert_value_free_error(missing, "api_key", "required option is missing")

    unknown = _expect_validation_error(
        lambda: _DetailedOptions.from_arguments({"api_key": SECRET, "api_keey": SECRET})
    )
    _assert_value_free_error(
        unknown, "api_keey", "Unknown resource parameter: api_keey"
    )


def test_nested_map_values_and_outer_resource_validators_hide_values() -> None:
    model_error = _expect_validation_error(
        lambda: _ValidatedResource.model_validate(
            {"api_key": SECRET, "headers": {"X-Secret": SECRET}}
        )
    )
    _assert_value_free_error(model_error, "headers", "<redacted>")
    assert model_error.errors()[0]["loc"] == ()

    nested_error = _expect_validation_error(
        lambda: _ValidatedResource.model_validate(
            {"api_key": SECRET, "headers": {"X-Key": {"token": SECRET}}}
        )
    )
    _assert_value_free_error(nested_error, "headers", "string")
    assert nested_error.errors()[0]["loc"] == ("headers", "X-Key")

    for construct in (
        lambda: _ValidatedResource(api_key=" "),
        lambda: _ValidatedResource(api_key=SECRET, bogus=SECRET),
        lambda: _ValidatedResource.model_validate_json(
            f'{{"api_key": "{SECRET}", "bogus": "{SECRET}"}}'
        ),
    ):
        error = _expect_validation_error(construct)
        key = "bogus" if "bogus" in str(error) else "api_key"
        _assert_value_free_error(error, key)

    class _CustomValidatorResource(Resource):
        api_key: str

        @classmethod
        def resource_type(cls) -> ResourceType:
            return ResourceType.CHAT_MODEL

        @field_validator("api_key")
        @classmethod
        def _reject(cls, value: str) -> str:
            msg = f"api_key: invalid{value}"
            raise ValueError(msg)

    custom_error = _expect_validation_error(
        lambda: _CustomValidatorResource(api_key=SECRET)
    )
    _assert_value_free_error(custom_error, "api_key", "<redacted>")
