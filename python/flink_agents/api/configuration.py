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
import math
from abc import ABC, abstractmethod
from copy import deepcopy
from dataclasses import dataclass, field
from enum import Enum
from typing import Any, ClassVar, Generic, Iterable, Type, TypeGuard, TypeVar, final

from flink_agents.api.api_versions import V1_0_0
from flink_agents.api.stability import stable

T = TypeVar("T")


def _matches_type(value: Any, config_type: type[T]) -> TypeGuard[T]:
    return isinstance(value, config_type) and not (
        config_type in {int, float} and isinstance(value, bool)
    )


@dataclass(frozen=True)
class AllowedValues(Generic[T]):
    """Restrict an option to strings, integers, or members of its declared enum."""

    _SUPPORTED_SCALAR_TYPES: ClassVar[tuple[type, ...]] = (str, int)

    _values: tuple[T, ...]

    def __init__(self, values: Iterable[T]) -> None:
        """Copy choices so changes to the input do not alter the rule."""
        choices = tuple(values)
        if not choices:
            msg = "Allowed values must be nonempty"
            raise ValueError(msg)
        first = choices[0]
        if type(first) not in self._SUPPORTED_SCALAR_TYPES and not isinstance(
            first, Enum
        ):
            msg = "Expected a string, integer, or enum member"
            raise ValueError(msg)
        if any(type(choice) is not type(first) for choice in choices):
            msg = "Allowed values must have the same type"
            raise ValueError(msg)
        # Enum membership is defined by identity, even for enums with custom equality.
        unique = {
            id(choice) if isinstance(choice, Enum) else choice: choice
            for choice in choices
        }
        object.__setattr__(self, "_values", tuple(unique.values()))

    @property
    def values(self) -> tuple[T, ...]:
        """Return the allowed values for schema inspection."""
        return self._values

    def _check_type(self, key: str, config_type: type) -> None:
        if type(self._values[0]) is not config_type:
            msg = f"{key}: expected allowed values of type {config_type.__name__}"
            raise ValueError(msg)

    def _validate(self, key: str, value: T) -> None:
        if isinstance(value, Enum):
            permitted = any(value is choice for choice in self._values)
        else:
            permitted = type(value) is type(self._values[0]) and value in self._values
        if not permitted:
            allowed = ", ".join(
                str(choice.value if isinstance(choice, Enum) else choice)
                for choice in self._values
            )
            msg = f"{key}: expected one of [{allowed}]"
            raise ValueError(msg)


@stable(since=V1_0_0)
@dataclass(frozen=True)
class NonBlank:
    """Reject empty and whitespace-only strings without trimming the supplied value."""

    def _check_type(self, key: str, config_type: type) -> None:
        if config_type is not str:
            msg = f"{key}: NonBlank requires a string option"
            raise ValueError(msg)

    def _validate(self, key: str, value: str) -> None:
        if not value.strip():
            msg = f"{key}: value must not be blank"
            raise ValueError(msg)


@dataclass(frozen=True)
class NumericRange(Generic[T]):
    """Range for int or float options. Endpoints are inclusive by default."""

    _SUPPORTED_BOUND_TYPES: ClassVar[tuple[type, ...]] = (int, float)

    minimum: T | None = None
    maximum: T | None = None
    minimum_inclusive: bool = field(default=True, kw_only=True)
    maximum_inclusive: bool = field(default=True, kw_only=True)

    def __post_init__(self) -> None:
        bounds = [v for v in (self.minimum, self.maximum) if v is not None]
        if not bounds or any(
            type(v) not in self._SUPPORTED_BOUND_TYPES for v in bounds
        ):
            msg = "Numeric ranges require at least one int or float bound"
            raise ValueError(msg)
        if not isinstance(self.minimum_inclusive, bool) or not isinstance(
            self.maximum_inclusive, bool
        ):
            msg = "Inclusive flags must be boolean"
            raise TypeError(msg)
        if (self.minimum is None and not self.minimum_inclusive) or (
            self.maximum is None and not self.maximum_inclusive
        ):
            msg = "Cannot exclude an absent bound"
            raise ValueError(msg)
        for bound in bounds:
            self._check_finite("bound", bound)
        if self.minimum is not None and self.maximum is not None:
            if type(self.minimum) is not type(self.maximum):
                msg = "Bounds must have the same type"
                raise ValueError(msg)
            if self.minimum > self.maximum:
                msg = "minimum exceeds maximum"
                raise ValueError(msg)
            if self.minimum == self.maximum and not (
                self.minimum_inclusive and self.maximum_inclusive
            ):
                msg = "Equal bounds must both be inclusive"
                raise ValueError(msg)

    @classmethod
    def closed(cls, minimum: T, maximum: T) -> "NumericRange[T]":
        """Return the range ``minimum <= x <= maximum``."""
        return cls._bounded(minimum, maximum)

    @classmethod
    def open(cls, minimum: T, maximum: T) -> "NumericRange[T]":
        """Return the range ``minimum < x < maximum``."""
        return cls._bounded(
            minimum, maximum, minimum_inclusive=False, maximum_inclusive=False
        )

    @classmethod
    def closed_open(cls, minimum: T, maximum: T) -> "NumericRange[T]":
        """Return the range ``minimum <= x < maximum``."""
        return cls._bounded(minimum, maximum, maximum_inclusive=False)

    @classmethod
    def open_closed(cls, minimum: T, maximum: T) -> "NumericRange[T]":
        """Return the range ``minimum < x <= maximum``."""
        return cls._bounded(minimum, maximum, minimum_inclusive=False)

    @classmethod
    def at_least(cls, minimum: T) -> "NumericRange[T]":
        """Return the range ``x >= minimum``."""
        return cls(minimum=minimum)

    @classmethod
    def greater_than(cls, minimum: T) -> "NumericRange[T]":
        """Return the range ``x > minimum``."""
        return cls(minimum=minimum, minimum_inclusive=False)

    @classmethod
    def at_most(cls, maximum: T) -> "NumericRange[T]":
        """Return the range ``x <= maximum``."""
        return cls(maximum=maximum)

    @classmethod
    def less_than(cls, maximum: T) -> "NumericRange[T]":
        """Return the range ``x < maximum``."""
        return cls(maximum=maximum, maximum_inclusive=False)

    @classmethod
    def _bounded(
        cls,
        minimum: T,
        maximum: T,
        *,
        minimum_inclusive: bool = True,
        maximum_inclusive: bool = True,
    ) -> "NumericRange[T]":
        if minimum is None or maximum is None:
            msg = "A two-sided range requires both bounds"
            raise ValueError(msg)
        return cls(
            minimum,
            maximum,
            minimum_inclusive=minimum_inclusive,
            maximum_inclusive=maximum_inclusive,
        )

    def _check_type(self, key: str, config_type: type) -> None:
        for bound in (self.minimum, self.maximum):
            if bound is not None and type(bound) is not config_type:
                msg = f"{key}: expected {config_type.__name__} bound"
                raise ValueError(msg)

    @staticmethod
    def _check_finite(key: str, value: T) -> None:
        if isinstance(value, float) and not math.isfinite(value):
            msg = f"{key}: bounded values must be finite"
            raise ValueError(msg)

    def _validate(self, key: str, value: T) -> None:
        self._check_finite(key, value)
        if self.minimum is not None and value < self.minimum:
            msg = f"{key}: value is below minimum {self.minimum}"
            raise ValueError(msg)
        if not self.minimum_inclusive and value == self.minimum:
            msg = f"{key}: value equals excluded minimum {self.minimum}"
            raise ValueError(msg)
        if self.maximum is not None and value > self.maximum:
            msg = f"{key}: value is above maximum {self.maximum}"
            raise ValueError(msg)
        if not self.maximum_inclusive and value == self.maximum:
            msg = f"{key}: value equals excluded maximum {self.maximum}"
            raise ValueError(msg)


class ConfigOption(Generic[T]):
    """A configuration option defines a configuration key with its type and default
    value.

    Args:
        key: The configuration key name
        config_type: The expected Python type after conversion.
        default: The default value for this configuration option
        required: Require an explicit non-null value; incompatible with a default.
        description: Meaning, units and usage notes for reference documentation.
        constraint: A rule checked for non-null defaults at declaration and for
            converted values on option reads.
    """

    def __init__(
        self,
        key: str,
        config_type: Type[T],
        default: T | None = None,
        *,
        required: bool = False,
        description: str = "",
        constraint: AllowedValues[T] | NumericRange[T] | NonBlank | None = None,
    ) -> None:
        """Initialize a configuration option."""
        self._key = key
        self._type = config_type
        self._default_value = default
        self._required = required
        self._description = description
        self._constraint = constraint
        if required and default is not None:
            msg = f"{key}: required options cannot have defaults"
            raise ValueError(msg)
        if constraint is not None:
            if not isinstance(constraint, AllowedValues | NumericRange | NonBlank):
                msg = f"{key}: expected AllowedValues, NumericRange or NonBlank"
                raise TypeError(msg)
            constraint._check_type(key, config_type)
        if default is not None:
            ConfigOption.validate(self, default)

    def get_key(self) -> str:
        """Gets the configuration key."""
        return self._key

    def get_type(self) -> Type[T]:
        """Returns the type of the configuration value."""
        return self._type

    def get_default_value(self) -> T | None:
        """Return the default value without sharing mutable state between callers."""
        return deepcopy(self._default_value)

    def is_required(self) -> bool:
        """Return whether the option requires an explicit value."""
        return self._required

    def get_description(self) -> str:
        """Return the description of the option."""
        return self._description

    def get_constraint(self) -> AllowedValues[T] | NumericRange[T] | NonBlank | None:
        """Return the value constraint, if declared."""
        return self._constraint

    @final
    def validate(self, value: Any) -> T | None:
        """Check a converted value. Null is absent; required options have no default."""
        if value is None:
            if self._required:
                msg = f"{self._key}: required option is missing"
                raise ValueError(msg)
            return None
        if not _matches_type(value, self._type):
            msg = f"{self._key}: expected {self._type.__name__}"
            raise ValueError(msg)
        if self._constraint is not None:
            self._constraint._validate(self._key, value)
        return value


class WritableConfiguration(ABC):
    """Abstract base class providing write access to a configuration object.

    This class enables modification of configuration settings.
    """

    @abstractmethod
    def set_str(self, key: str, value: str) -> None:
        """Set the string configuration value using the key.

        Args:
            key: The configuration key to set
            value: The string value to set for the key
        """

    @abstractmethod
    def set_int(self, key: str, value: int) -> None:
        """Set the int configuration value using the key.

        Args:
            key: The configuration key to set
            value: The integer value to set for the key
        """

    @abstractmethod
    def set_float(self, key: str, value: float) -> None:
        """Set the float configuration value using the key.

        Args:
            key: The configuration key to set
            value: The float value to set for the key
        """

    @abstractmethod
    def set_bool(self, key: str, value: bool) -> None:  # noqa: FBT001
        """Set the boolean configuration value using the key.

        Args:
            key: The configuration key to set
            value: The boolean value to set for the key
        """

    @abstractmethod
    def set(self, option: ConfigOption, value: Any) -> None:
        """Set the configuration value using the ConfigOption.

        Args:
            option: The config option to set
            value: The value to set for the key
        """


class ReadableConfiguration(ABC):
    """Abstract base class providing read access to a configuration object.

    This class enables retrieval of configuration settings.
    """

    @abstractmethod
    def get_int(self, key: str, default: int | None = None) -> int:
        """Get the int configuration value by key.

        Args:
            key: The configuration key to retrieve
            default: The default value to return if key is not found

        Returns:
            The integer value associated with the key or the default value
        """

    @abstractmethod
    def get_float(self, key: str, default: float | None = None) -> float:
        """Get the float configuration value by key.

        Args:
            key: The configuration key to retrieve
            default: The default value to return if key is not found

        Returns:
            The float value associated with the key or the default value
        """

    @abstractmethod
    def get_bool(self, key: str, default: bool | None = None) -> bool:
        """Get the boolean configuration value by key.

        Args:
            key: The configuration key to retrieve
            default: The default value to return if key is not found

        Returns:
            The boolean value associated with the key or the default value
        """

    @abstractmethod
    def get_str(self, key: str, default: str | None = None) -> str:
        """Get the string configuration value by key.

        Args:
            key: The configuration key to retrieve
            default: The default value to return if key is not found

        Returns:
            The string value associated with the key or the default value
        """

    @abstractmethod
    def get(self, option: ConfigOption) -> Any:
        """Get the configuration value by ConfigOption.

        Args:
            option: The metadata of the option to read

        Returns:
            The value of the given option
        """


class Configuration(WritableConfiguration, ReadableConfiguration, ABC):
    """A configuration object that provides both read and write access to a
    configuration object.
    """
