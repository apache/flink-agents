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

from decimal import Decimal
from enum import Enum, IntEnum

import pytest

from flink_agents.api.configuration import AllowedValues, ConfigOption, NumericRange


def test_constructor_checks_defaults_without_dispatching_to_subclass(
    monkeypatch,
) -> None:
    class DerivedOption(ConfigOption[int]):
        pass

    # Python permits runtime overrides even for methods marked @final.
    monkeypatch.setattr(DerivedOption, "validate", lambda self, value: value)
    with pytest.raises(ValueError, match="below minimum"):
        DerivedOption("count", int, 0, constraint=NumericRange(minimum=1))


def test_structured_bounds_and_defaults() -> None:
    option = ConfigOption(
        "limit", int, 5, description="Maximum requests.", constraint=NumericRange(1, 10)
    )
    assert option.get_description() == "Maximum requests."
    rule = option.get_constraint()
    assert isinstance(rule, NumericRange)
    assert type(rule.minimum) is int
    assert rule.minimum == 1
    assert type(rule.maximum) is int
    assert rule.maximum == 10
    assert option.validate(1) == 1
    assert option.validate(10) == 10
    for value in (0, 11):
        with pytest.raises(ValueError):
            option.validate(value)
    with pytest.raises(ValueError, match="below minimum"):
        ConfigOption("limit", int, 0, constraint=NumericRange(minimum=1))


@pytest.mark.parametrize("bound", [1.5, True, Decimal("1")])
def test_integer_bounds_require_integers(bound: object) -> None:
    with pytest.raises(ValueError, match="bound"):
        ConfigOption("count", int, constraint=NumericRange(minimum=bound))


def test_large_integer_bounds_preserve_precision() -> None:
    lower = 2**100 + 1
    count = ConfigOption("count", int, constraint=NumericRange(minimum=lower))
    assert count.validate(lower) == lower
    with pytest.raises(ValueError, match="below minimum"):
        count.validate(lower - 1)


def test_decimal_option_only_rejects_range_constraint() -> None:
    value = Decimal("1.0000000000000000001")
    assert ConfigOption("ratio", Decimal, value).validate(value) == value
    with pytest.raises(ValueError, match="int or float bound"):
        NumericRange(maximum=value)


def test_required_and_optional() -> None:
    option = ConfigOption("endpoint", str, required=True)
    assert option.is_required()
    with pytest.raises(ValueError, match="required"):
        option.validate(None)
    with pytest.raises(ValueError, match="defaults"):
        ConfigOption("endpoint", str, "url", required=True)
    assert ConfigOption("optional", str).validate(None) is None


def test_allowed_values_are_copied_and_checked() -> None:
    choices = ["fast", "safe", "fast"]
    option = ConfigOption("mode", str, "safe", constraint=AllowedValues(choices))
    choices.clear()
    assert option.get_constraint().values == ("fast", "safe")
    with pytest.raises(ValueError, match="allowed values"):
        option.validate("unknown")
    with pytest.raises(ValueError, match="allowed values"):
        ConfigOption("mode", str, "unknown", constraint=AllowedValues(["safe"]))


@pytest.mark.parametrize(
    "bounds",
    [
        {},
        {"minimum": 10, "maximum": 1},
        {"minimum": float("nan")},
        {"maximum": float("inf")},
    ],
)
def test_invalid_numeric_range(bounds: dict) -> None:
    with pytest.raises(ValueError):
        NumericRange(**bounds)


def test_allowed_values_declarations() -> None:
    with pytest.raises(ValueError, match="nonempty"):
        AllowedValues([])
    with pytest.raises(TypeError, match="expected AllowedValues or NumericRange"):
        ConfigOption("mode", int, constraint=[AllowedValues([1]), NumericRange(1, 2)])


@pytest.mark.parametrize("value", [None, True, 1.0, Decimal("1"), [1], {"a": 1}])
def test_unsupported_allowed_value_types(value: object) -> None:
    with pytest.raises(ValueError, match="Expected a string, integer, or enum member"):
        AllowedValues([value])


def test_enum_choices_require_exact_types() -> None:
    class Code(IntEnum):
        OK = 1

    class OtherCode(IntEnum):
        OK = 1

    class Name(str, Enum):
        OK = "ok"

    for primitive, enum in ((1, Code.OK), ("ok", Name.OK)):
        with pytest.raises(ValueError, match="same type"):
            AllowedValues([primitive, enum])
        with pytest.raises(ValueError, match="expected allowed values"):
            ConfigOption("key", type(enum), constraint=AllowedValues([primitive]))
        option = ConfigOption(
            "key", type(primitive), constraint=AllowedValues([primitive])
        )
        with pytest.raises(ValueError, match="allowed values"):
            option.validate(enum)
    with pytest.raises(ValueError, match="same type"):
        AllowedValues([Code.OK, OtherCode.OK])
    with pytest.raises(ValueError, match="expected allowed values"):
        ConfigOption("code", Code, constraint=AllowedValues([OtherCode.OK]))


def test_constraints_require_numeric_types_and_finite_values() -> None:
    with pytest.raises(ValueError, match="expected str bound"):
        ConfigOption("mode", str, constraint=NumericRange(minimum=1))
    bounded = ConfigOption("ratio", float, constraint=NumericRange(0.0, 1.0))
    for value in (float("nan"), float("inf"), True):
        with pytest.raises(ValueError):
            bounded.validate(value)


def test_deprecation_requires_a_stable_classification() -> None:
    with pytest.raises(ValueError, match="only stable options can be deprecated"):
        ConfigOption("old", int, deprecated_since="1.2.0")


def test_deprecated_option_can_omit_replacement() -> None:
    option = ConfigOption(
        "old", int, stability="stable", since="1.0.0", deprecated_since="1.2.0"
    )
    assert option.get_replacement() is None


@pytest.mark.parametrize("replacement", ["", " ", "\t\n"])
def test_deprecated_option_rejects_blank_replacement(replacement: str) -> None:
    with pytest.raises(ValueError, match="old: replacement must be a nonblank key"):
        ConfigOption(
            "old",
            int,
            stability="stable",
            since="1.0.0",
            deprecated_since="1.2.0",
            replacement=replacement,
        )


def test_stability_and_deprecation_versions_remain_separate() -> None:
    option = ConfigOption(
        "old",
        int,
        1,
        stability="stable",
        since="1.0.0",
        deprecated_since="1.2.0",
        replacement="new",
    )
    assert option.get_since() == "1.0.0"
    assert option.get_deprecated_since() == "1.2.0"
    assert option.get_replacement() == "new"
    assert option.get_stability() == "stable"
    assert not option.is_in_progress()
    experimental = ConfigOption("new", int, stability="experimental", in_progress=True)
    assert experimental.is_in_progress()
    assert experimental.get_since() is None


@pytest.mark.parametrize(
    "metadata",
    [
        {"stability": "stable"},
        {"stability": "experimental", "in_progress": True, "since": "1.0.0"},
        {"stability": "internal", "since": "1.0.0"},
        {"stability": "experimental", "since": "1.0.0", "deprecated_since": "1.2.0"},
        {"replacement": "new"},
    ],
)
def test_invalid_lifecycle(metadata: dict) -> None:
    with pytest.raises(ValueError):
        ConfigOption("option", str, **metadata)


def test_legacy_defaults_are_not_shared() -> None:
    option = ConfigOption("items", list, [])
    first = option.get_default_value()
    first.append("a")
    assert option.get_default_value() == []
    assert option.get_constraint() is None
