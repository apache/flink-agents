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
#  limitations under the License.
#################################################################################
"""Parsing for built-in Resource initialization arguments."""

import re
from collections.abc import Collection, Mapping
from datetime import timedelta
from enum import Enum
from functools import cache, partial
from typing import Annotated, Any, ClassVar, TypeVar, cast

from pydantic import (
    AfterValidator,
    BaseModel,
    BeforeValidator,
    ConfigDict,
    Field,
    ValidationError,
    create_model,
)
from typing_extensions import Self

from flink_agents.api.configuration import _ValueFreeError
from flink_agents.api.duration import parse_duration
from flink_agents.api.resource_option import ResourceOption

T = TypeVar("T")

_DURATION_ERROR_MESSAGE = (
    "expected a duration such as '30 s', '1000' (milliseconds), or 'PT30S'"
)
_SAFE_ERROR_CONTEXT_KEYS = frozenset(
    {
        "expected",
        "gt",
        "ge",
        "lt",
        "le",
        "min_length",
        "max_length",
        "pattern",
        "multiple_of",
        "discriminator",
        "expected_tags",
    }
)


def _parse_integer(value: Any) -> int:
    if isinstance(value, int) and not isinstance(value, bool):
        return value
    if isinstance(value, str):
        try:
            return int(value)
        except ValueError:
            pass
    msg = "Expected an integer or a decimal integer string"
    raise _ValueFreeError(msg) from None


def _parse_string(value: Any) -> str | None:
    return None if value is None else str(value)


def _parse_boolean(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, str) and value.lower() in {"true", "false"}:
        return value.lower() == "true"
    msg = "Expected true or false"
    raise _ValueFreeError(msg) from None


def _parse_enum(enum_type: type[Enum], value: Any) -> Enum:
    if isinstance(value, str):
        for member in enum_type:
            if value.casefold() in {
                member.name.casefold(),
                str(member.value).casefold(),
            }:
                return member
    if not isinstance(value, bool):
        try:
            return enum_type(value)
        except (TypeError, ValueError):
            pass
    names = ", ".join(member.name for member in enum_type)
    values = ", ".join(str(member.value) for member in enum_type)
    msg = f"expected one of [{names}]"
    if values != names:
        msg = f"{msg} (allowed values: {values})"
    raise _ValueFreeError(msg) from None


def _parse_resource_duration(value: Any) -> timedelta:
    try:
        return parse_duration(value)
    except ValueError:
        pass
    msg = _DURATION_ERROR_MESSAGE
    raise _ValueFreeError(msg) from None


def _reject_boolean_number(value: Any) -> Any:
    if isinstance(value, bool):
        msg = "Expected a number"
        raise _ValueFreeError(msg)
    return value


def _value_candidates(value: Any) -> list[str]:
    """Return string forms of a user-provided value, longest first."""
    candidates: list[str] = []

    def collect(item: Any, *, include_container: bool) -> None:
        if isinstance(item, Mapping):
            if include_container:
                candidates.extend([str(item), repr(item)])
            for nested in item.values():
                collect(nested, include_container=True)
        elif isinstance(item, list | tuple | set | frozenset):
            if include_container:
                candidates.extend([str(item), repr(item)])
            for nested in item:
                collect(nested, include_container=True)
        elif isinstance(item, bytes | bytearray):
            candidates.append(item.decode("utf-8", errors="ignore"))
        elif item is not None and not isinstance(item, bool):
            text = str(item)
            candidates.append(text)
            if isinstance(item, str):
                candidates.append(repr(item))

    collect(value, include_container=True)
    return sorted({text for text in candidates if text.strip()}, key=len, reverse=True)


_SUBSTRING_MATCH_LENGTH = 6


def _matches_candidate(message: str, text: str) -> bool:
    if len(text) >= _SUBSTRING_MATCH_LENGTH:
        return text in message
    return (
        re.search(rf"(?<![A-Za-z0-9_]){re.escape(text)}(?![A-Za-z0-9_])", message)
        is not None
    )


def _contains_value(message: str, value: Any) -> bool:
    """Return whether ``message`` appears to echo any user-provided value."""
    return any(_matches_candidate(message, text) for text in _value_candidates(value))


def _redact_values(message: str, value: Any) -> str:
    """Replace any echoed user-provided values in ``message`` with a placeholder."""
    redacted = message
    for text in _value_candidates(value):
        if len(text) >= _SUBSTRING_MATCH_LENGTH:
            if text in redacted:
                redacted = redacted.replace(text, "<redacted>")
        elif _matches_candidate(redacted, text):
            redacted = re.sub(
                rf"(?<![A-Za-z0-9_]){re.escape(text)}(?![A-Za-z0-9_])",
                "<redacted>",
                redacted,
            )
    return redacted


def _leaking_key(message: str, value: Any) -> str | None:
    """Name the top-level mapping entry whose value the message appears to echo."""
    if not isinstance(value, Mapping):
        return None
    for key, item in value.items():
        if isinstance(key, str) and _contains_value(message, item):
            return key
    return None


def _sanitize_message(message: str, value: Any) -> str:
    """Redact any echoed user-provided values from ``message``."""
    if not _contains_value(message, value):
        return message
    redacted = _redact_values(message, value)
    if _contains_value(redacted, value) or not redacted.strip():
        return "invalid value"
    return redacted


def _value_line_error(loc: tuple[Any, ...], message: str) -> dict[str, Any]:
    return {
        "type": "value_error",
        "loc": loc,
        "input": None,
        "ctx": {"error": message},
    }


def _value_error_message(detail: Mapping[str, Any], loc: tuple[Any, ...]) -> str:
    ctx = detail.get("ctx")
    raw_error = ctx.get("error") if isinstance(ctx, Mapping) else None
    if raw_error is not None:
        message = str(raw_error)
    else:
        message = str(detail.get("msg", ""))
        if message.startswith("Value error, "):
            message = message[len("Value error, ") :]
    path = ".".join(str(part) for part in loc)
    input_value = detail.get("input")
    trusted = isinstance(raw_error, _ValueFreeError)
    if not trusted and _contains_value(message, input_value):
        key = None if path else _leaking_key(message, input_value)
        redacted = _sanitize_message(message, input_value)
        if key is not None and not redacted.startswith(f"{key}:"):
            redacted = f"{key}: {redacted}"
        if path and not redacted.startswith((f"{path}:", f"{loc[0]}:")):
            redacted = f"{path}: {redacted}"
        return redacted or "invalid value"
    if path and not message.startswith((f"{path}:", f"{loc[0]}:")):
        message = f"{path}: {message}" if message else f"{path}: invalid value"
    return message or "invalid value"


def _detail_to_line_error(
    detail: Mapping[str, Any],
    loc_prefix: tuple[Any, ...],
    *,
    resource_parameters: bool,
) -> dict[str, Any]:
    loc = (*loc_prefix, *tuple(detail.get("loc", ())))
    error_type = detail.get("type", "value_error")
    path = ".".join(str(part) for part in loc)
    if error_type == "extra_forbidden" and resource_parameters and len(loc) == 1:
        key = str(loc[-1])
        message = f"Unknown resource parameter: {key}"
        if path and not message.startswith(f"{path}:"):
            message = f"{path}: {message}"
        return _value_line_error(loc, message)
    if error_type == "missing":
        message = (
            f"{path}: required option is missing"
            if path
            else "required option is missing"
        )
        return _value_line_error(loc, message)
    if error_type == "union_tag_invalid":
        ctx = detail.get("ctx") if isinstance(detail.get("ctx"), Mapping) else {}
        discriminator = ctx.get("discriminator")
        expected_tags = ctx.get("expected_tags")
        if isinstance(discriminator, str) and isinstance(expected_tags, str):
            message = (
                f"{discriminator} does not match any of the expected tags:"
                f" {expected_tags}"
            )
        else:
            message = "does not match any of the expected tags"
        if path:
            message = f"{path}: {message}"
        return _value_line_error(loc, message)
    if error_type == "value_error":
        return _value_line_error(loc, _value_error_message(detail, loc))

    input_value = detail.get("input")
    raw_message = _sanitize_message(
        str(detail.get("msg", "invalid value")), input_value
    )
    if len(loc) == 1:
        return _value_line_error(loc, f"{path}: {raw_message}")
    ctx = detail.get("ctx")
    safe_ctx = {}
    for key, value in ctx.items() if isinstance(ctx, Mapping) else ():
        if key not in _SAFE_ERROR_CONTEXT_KEYS or isinstance(value, BaseException):
            continue
        if _contains_value(str(value), input_value) or _contains_value(
            repr(value), input_value
        ):
            continue
        safe_ctx[key] = value
    line: dict[str, Any] = {"type": error_type, "loc": loc, "input": None}
    if safe_ctx:
        line["ctx"] = safe_ctx
    try:
        ValidationError.from_exception_data("validation", [line], hide_input=True)
    except (TypeError, KeyError, ValueError):
        message = raw_message
        if path and not message.startswith((f"{path}:", f"{loc[0]}:")):
            message = f"{path}: {message}"
        return _value_line_error(loc, message)
    return line


def _value_free_validation_error(
    title: str, line_errors: list[dict[str, Any]]
) -> ValidationError:
    """Build a sanitized ValidationError shaped like one raised by pydantic itself.

    ``from_exception_data`` exposes ``(title, line_errors, ...)`` through ``args``
    while natively raised validation errors carry an empty ``args``. Bridges such
    as pemja format ``args[0]`` when present, which would drop the message and
    report only the title, so the sanitized error is normalized to native shape.
    """
    error = ValidationError.from_exception_data(title, line_errors, hide_input=True)
    error.args = ()
    return error


def sanitize_validation_error(
    exc: ValidationError,
    *,
    title: str | None = None,
    loc_prefix: tuple[Any, ...] = (),
    resource_parameters: bool = False,
) -> ValidationError:
    """Rebuild a validation error without any user-provided input values."""
    line_errors = [
        _detail_to_line_error(
            detail, loc_prefix, resource_parameters=resource_parameters
        )
        for detail in exc.errors(include_url=False)
    ]
    return _value_free_validation_error(title or exc.title or "Validation", line_errors)


_sanitize_validation_error = sanitize_validation_error


def _validation_error(
    title: str, loc: tuple[Any, ...], message: str
) -> ValidationError:
    """Build a value-free validation error with a parameter location."""
    return _value_free_validation_error(title, [_value_line_error(loc, message)])


@cache
def _argument_model(
    cls: type,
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
                value_type = Annotated[str, BeforeValidator(_parse_string)]
            elif value_type is timedelta:
                value_type = Annotated[
                    timedelta, BeforeValidator(_parse_resource_duration)
                ]
            elif isinstance(value_type, type) and issubclass(value_type, Enum):
                value_type = Annotated[
                    value_type, BeforeValidator(partial(_parse_enum, value_type))
                ]
            default = option.get_default_value()
            if default is None and not option.is_required():
                value_type = value_type | None
            # Aliases allow descriptor keys that aren't valid Python field names.
            name = f"option_{len(fields)}"
            names[option] = name
            fields[name] = (
                Annotated[value_type, AfterValidator(option.validate)],
                Field(default=... if option.is_required() else default, alias=key),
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


class ResourceConfiguration:
    """Parsed values for the Resource identified by the subclass's RESOURCE_NAME.

    Declare ResourceOption class attributes on the configuration. Missing arguments
    use their defaults. Explicit None is accepted only for an optional option with
    no non-null default.
    """

    RESOURCE_NAME: ClassVar[str]

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Convert and validate the supplied constructor arguments."""
        model, names = _argument_model(type(self))
        parsed = None
        error = None
        try:
            parsed = model.model_validate(dict(arguments))
        except ValidationError as exc:
            error = _sanitize_validation_error(exc, resource_parameters=True)
        if error is not None:
            raise error from None
        self._values = {option: getattr(parsed, name) for option, name in names.items()}

    @classmethod
    def from_arguments(cls, arguments: Mapping[str, Any]) -> Self:
        """Build the concrete configuration from Resource initialization arguments."""
        error = None
        try:
            return cls(arguments)
        except ValidationError as exc:
            error = _sanitize_validation_error(exc, resource_parameters=True)
        raise error from None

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

    def get(self, option: ResourceOption[T]) -> T | None:
        """Return the parsed value for an option declared on this configuration."""
        if option not in self._values:
            msg = f"Undeclared resource option: {option.get_key()}"
            raise ValueError(msg)
        return cast("T | None", self._values[option])
