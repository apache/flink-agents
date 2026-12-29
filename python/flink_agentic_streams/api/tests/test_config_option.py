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

from flink_agentic_streams.api.configuration import (
    AllowedValues,
    ConfigOption,
    NonBlank,
    NumericRange,
)
from flink_agentic_streams.api.resource_configuration import ResourceConfiguration
from flink_agentic_streams.api.resource_option import ResourceOption


def test_non_blank_checks_strings_without_trimming() -> None:
    class Options(ResourceConfiguration):
        NAME = ResourceOption("name", str, constraint=NonBlank())

    for raw, expected in [(None, None), ("42", "42"), ("  value  ", "  value  ")]:
        assert Options.from_arguments({"name": raw}).get(Options.NAME) == expected
    for blank in ("", " ", "\t\n", "\u00a0\u0085\u2007\u202f\u3000"):
        with pytest.raises(ValueError, match="name: value must not be blank"):
            Options.from_arguments({"name": blank})


def test_non_blank_rejects_invalid_declarations() -> None:
    with pytest.raises(ValueError, match="count: NonBlank requires a string option"):
        ConfigOption("count", int, constraint=NonBlank())
    with pytest.raises(ValueError, match="name: value must not be blank"):
        ConfigOption("name", str, " ", constraint=NonBlank())


def test_constructor_checks_defaults_without_dispatching_to_subclass(
    monkeypatch,
) -> None:
    class DerivedOption(ConfigOption[int]):
        pass

    # Python permits runtime overrides even for methods marked @final.
    monkeypatch.setattr(DerivedOption, "validate", lambda self, value: value)
    with pytest.raises(ValueError, match="below minimum"):
        DerivedOption("count", int, 0, constraint=NumericRange.at_least(1))


def test_structured_bounds_and_defaults() -> None:
    option = ConfigOption(
        "limit",
        int,
        5,
        description="Maximum requests.",
        constraint=NumericRange.closed(1, 10),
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
        ConfigOption("limit", int, 0, constraint=NumericRange.at_least(1))


@pytest.mark.parametrize("bound", [1.5, True, Decimal("1")])
def test_integer_bounds_require_integers(bound: object) -> None:
    with pytest.raises(ValueError, match="bound"):
        ConfigOption("count", int, constraint=NumericRange.at_least(bound))


def test_large_integer_bounds_preserve_precision() -> None:
    lower = 2**100 + 1
    count = ConfigOption("count", int, constraint=NumericRange.at_least(lower))
    assert count.validate(lower) == lower
    with pytest.raises(ValueError, match="below minimum"):
        count.validate(lower - 1)


def test_decimal_option_only_rejects_range_constraint() -> None:
    value = Decimal("1.0000000000000000001")
    assert ConfigOption("ratio", Decimal, value).validate(value) == value
    with pytest.raises(ValueError, match="int or float bound"):
        NumericRange.at_most(value)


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
    with pytest.raises(ValueError, match="expected one of \\[fast, safe\\]"):
        option.validate("unknown")
    with pytest.raises(ValueError, match="expected one of \\[safe\\]"):
        ConfigOption("mode", str, "unknown", constraint=AllowedValues(["safe"]))


@pytest.mark.parametrize(
    ("factory", "bounds"),
    [
        (NumericRange.closed, (10, 1)),
        (NumericRange.closed, (1, 2.0)),
        (NumericRange.at_least, (float("nan"),)),
        (NumericRange.at_most, (float("inf"),)),
        (NumericRange.closed, (None, 3)),
        (NumericRange.open_closed, (1, None)),
        (NumericRange.at_most, (None,)),
        (NumericRange.closed_open, (3, 3)),
    ],
)
def test_invalid_numeric_range(factory, bounds: tuple) -> None:
    with pytest.raises(ValueError):
        factory(*bounds)


def test_closed_range_with_equal_bounds() -> None:
    option = ConfigOption("count", int, constraint=NumericRange.closed(3, 3))
    assert option.validate(3) == 3
    for value in (2, 4):
        with pytest.raises(ValueError):
            option.validate(value)


def test_allowed_values_declarations() -> None:
    with pytest.raises(ValueError, match="nonempty"):
        AllowedValues([])
    with pytest.raises(
        TypeError, match="expected AllowedValues, NumericRange or NonBlank"
    ):
        ConfigOption(
            "mode", int, constraint=[AllowedValues([1]), NumericRange.closed(1, 2)]
        )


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
        with pytest.raises(ValueError, match="expected one of"):
            option.validate(enum)
    with pytest.raises(ValueError, match="same type"):
        AllowedValues([Code.OK, OtherCode.OK])
    with pytest.raises(ValueError, match="expected allowed values"):
        ConfigOption("code", Code, constraint=AllowedValues([OtherCode.OK]))


def test_constraints_require_numeric_types_and_finite_values() -> None:
    with pytest.raises(ValueError, match="expected str bound"):
        ConfigOption("mode", str, constraint=NumericRange.at_least(1))
    bounded = ConfigOption("ratio", float, constraint=NumericRange.closed(0.0, 1.0))
    for value in (float("nan"), float("inf"), True):
        with pytest.raises(ValueError):
            bounded.validate(value)


def test_legacy_defaults_are_not_shared() -> None:
    option = ConfigOption("items", list, [])
    first = option.get_default_value()
    first.append("a")
    assert option.get_default_value() == []
    assert option.get_constraint() is None


def test_exclusive_float_bounds() -> None:
    option = ConfigOption(
        "ratio",
        float,
        constraint=NumericRange.open(0.0, 1.0),
    )
    assert option.validate(0.5) == 0.5
    for endpoint in (-0.0, 0.0, 1.0):
        with pytest.raises(ValueError, match="excluded"):
            option.validate(endpoint)


def test_direct_numeric_range_construction() -> None:
    assert NumericRange(1, 3) == NumericRange.closed(1, 3)
    assert NumericRange(minimum=1) == NumericRange.at_least(1)
    assert NumericRange(maximum=3) == NumericRange.at_most(3)
    with pytest.raises(ValueError, match="at least one"):
        NumericRange()
    with pytest.raises(TypeError, match="boolean"):
        NumericRange(1, minimum_inclusive="false")
    with pytest.raises(ValueError, match="absent bound"):
        NumericRange(maximum=3, minimum_inclusive=False)
