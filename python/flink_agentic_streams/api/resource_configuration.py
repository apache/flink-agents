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
"""Parsing for built-in Resource initialization arguments."""

from collections.abc import Collection, Mapping
from datetime import timedelta
from enum import Enum
from functools import cache, partial
from typing import Annotated, Any, ClassVar, TypeVar, cast, final

from pydantic import (
    AfterValidator,
    BaseModel,
    BeforeValidator,
    ConfigDict,
    Field,
    StrictStr,
    create_model,
)
from typing_extensions import Self

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.configuration import _parse_integer
from flink_agentic_streams.api.duration import parse_duration
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.stability import stable

T = TypeVar("T")


def _parse_boolean(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, str) and value.lower() in {"true", "false"}:
        return value.lower() == "true"
    msg = "Expected true or false"
    raise ValueError(msg)


def _parse_enum(enum_type: type[Enum], value: Any) -> Enum:
    if isinstance(value, str):
        for member in enum_type:
            if value.casefold() in {
                member.name.casefold(),
                str(member.value).casefold(),
            }:
                return member
    try:
        return enum_type(value)
    except (TypeError, ValueError):
        names = ", ".join(member.name for member in enum_type)
        msg = f"expected one of [{names}]"
        raise ValueError(msg) from None


def _parse_resource_duration(value: Any) -> timedelta:
    try:
        return parse_duration(value)
    except ValueError:
        msg = "expected a duration such as '30 s', '1000' (milliseconds), or 'PT30S'"
        raise ValueError(msg) from None


def _reject_boolean_number(value: Any) -> Any:
    if isinstance(value, bool):
        msg = "Expected a number"
        raise ValueError(msg)  # noqa: TRY004 - Pydantic validation failure
    return value


def _reject_none(value: Any) -> Any:
    if value is None:
        msg = "Explicit None is not allowed"
        raise ValueError(msg)
    return value


@cache
def _argument_model(
    cls: type,
    *,
    allow_partial: bool = False,
) -> tuple[type[BaseModel], dict[ResourceOption, str]]:
    fields = {}
    names = {}
    keys = set()
    for base in reversed(cls.__mro__):
        for option in vars(base).values():
            if not isinstance(option, ResourceOption):
                continue
            key = option.get_key()
            if key in keys:
                msg = f"Duplicate resource option: {key}"
                raise ValueError(msg)
            keys.add(key)
            value_type = option.get_type()
            if value_type is int:
                value_type = Annotated[int, BeforeValidator(_parse_integer)]
            elif value_type is float:
                value_type = Annotated[
                    value_type, BeforeValidator(_reject_boolean_number)
                ]
            elif value_type is bool:
                value_type = Annotated[bool, BeforeValidator(_parse_boolean)]
            elif value_type is str:
                value_type = StrictStr
            elif value_type is timedelta:
                value_type = Annotated[
                    timedelta, BeforeValidator(_parse_resource_duration)
                ]
            elif isinstance(value_type, type) and issubclass(value_type, Enum):
                value_type = Annotated[
                    value_type, BeforeValidator(partial(_parse_enum, value_type))
                ]
            default = option.get_default_value()
            if default is not None:
                value_type = Annotated[value_type, BeforeValidator(_reject_none)]
            elif not option.is_required():
                value_type = value_type | None
            # Aliases allow descriptor keys that aren't valid Python field names.
            name = f"option_{len(fields)}"
            names[option] = name
            field_default = ... if option.is_required() else default
            fields[name] = (
                Annotated[value_type, AfterValidator(option.validate)],
                Field(default=None if allow_partial else field_default, alias=key),
            )
    model = create_model(
        cls.__name__,
        __config__=ConfigDict(
            extra="forbid",
            arbitrary_types_allowed=True,
            hide_input_in_errors=True,
        ),
        **fields,
    )
    return model, names


@stable(since=V1_0_0)
class ResourceConfiguration:
    """Parsed values for the Resource identified by the subclass's RESOURCE_NAME.

    Declare ResourceOption class attributes on the configuration. Missing arguments
    use their defaults. Explicit None is accepted only for an optional option with
    no non-null default. String options require string inputs.
    """

    RESOURCE_NAME: ClassVar[str]

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Convert and validate the supplied constructor arguments."""
        model, names = _argument_model(type(self))
        parsed = model.model_validate(dict(arguments))
        self._values = {option: getattr(parsed, name) for option, name in names.items()}

    @classmethod
    def from_arguments(cls, arguments: Mapping[str, Any]) -> Self:
        """Build the concrete configuration from Resource initialization arguments."""
        return cls(arguments)

    @classmethod
    @cache
    def _option_keys(cls, options: tuple[ResourceOption[Any], ...]) -> tuple[str, ...]:
        """Resolve a subset of the options declared on this configuration."""
        _, declared = _argument_model(cls)
        for option in options:
            if not isinstance(option, ResourceOption):
                msg = f"{cls.__name__}.OPTIONS must contain ResourceOption instances."
                raise TypeError(msg)
            if option not in declared:
                msg = f"Undeclared resource option: {option.get_key()}"
                raise ValueError(msg)
        return tuple(option.get_key() for option in options)

    @classmethod
    def _parse_partial_arguments(cls, arguments: Mapping[str, Any]) -> dict[str, Any]:
        """Validate only supplied options, without filling in any missing fields."""
        model, names = _argument_model(cls, allow_partial=True)
        parsed = model.model_validate(dict(arguments))
        return {
            option.get_key(): getattr(parsed, name)
            for option, name in names.items()
            if name in parsed.model_fields_set
        }

    @classmethod
    def _parse_resource_arguments(
        cls, values: Any, *, passthrough_fields: Collection[str] = ()
    ) -> Any:
        """Parse options and keep the context and other resource fields for Pydantic."""
        if not isinstance(values, Mapping):
            return values
        arguments = dict(values)
        passthrough = {
            key: arguments.pop(key)
            for key in ("resource_context", *passthrough_fields)
            if key in arguments
        }
        return {**cls.from_arguments(arguments)._as_arguments(), **passthrough}

    def _as_arguments(self) -> dict[str, Any]:
        """Return parsed values, including defaults, keyed by resource option name."""
        return {option.get_key(): value for option, value in self._values.items()}

    @final
    def get(self, option: ResourceOption[T]) -> T | None:
        """Return the parsed value of a declared or inherited option.

        Pass the exact option instance declared on this class or a base class.

        Raises:
            ValueError: If the instance is undeclared, even if its key matches a
                declared option.
        """
        if option not in self._values:
            msg = f"Undeclared resource option: {option.get_key()}"
            raise ValueError(msg)
        return cast("T | None", self._values[option])
