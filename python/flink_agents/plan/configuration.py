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
from typing import Any, Dict, Type, TypeVar

from pydantic import BaseModel
from typing_extensions import override

from flink_agents.api.configuration import (
    ConfigOption,
    Configuration,
    _parse_integer,
)
from flink_agents.api.duration import (
    format_duration,
    parse_duration,
)
from flink_agents.api.trace_log import _parse_targets, _serialize_targets

T = TypeVar("T")

_TRACE_LOG_TARGETS_KEY = "trace-log.targets"


def _normalize_conf_data(conf_data: Dict[str, Any]) -> Dict[str, Any]:
    normalized = {
        key: format_duration(value) if isinstance(value, timedelta) else value
        for key, value in conf_data.items()
    }
    if _TRACE_LOG_TARGETS_KEY not in normalized:
        return normalized
    return {
        **normalized,
        _TRACE_LOG_TARGETS_KEY: _serialize_targets(normalized[_TRACE_LOG_TARGETS_KEY]),
    }


class AgentConfiguration(BaseModel, Configuration):
    """Configuration entries keyed by their full option names.

    Map and list values remain option values. YAML key expansion belongs to the
    configuration loader.
    """

    conf_data: Dict[str, Any]

    def __init__(self, conf_data: Dict[str, Any] | None = None) -> None:
        """Initialize with optional configuration data."""
        if conf_data is None:
            super().__init__(conf_data={})
        else:
            super().__init__(conf_data=_normalize_conf_data(conf_data))

    def _get_value_with_type(
        self, key: str, config_type: Type[Any], default: Any
    ) -> Any:
        """Convert a stored value or return the supplied default.

        Args:
            key: The configuration key to retrieve
            config_type: The expected type of the configuration value (int, float, str,
            bool, timedelta, or an enum)
            default: The default value to return if key is not found

        Returns:
            The value associated with the key or the default value
        """
        value = self.conf_data.get(key)
        if value is None:
            return default

        if config_type is int:
            try:
                return _parse_integer(value)
            except ValueError as error:
                msg = f"Invalid value for {key}: {error}"
                raise ValueError(msg) from error
        if config_type is bool and isinstance(value, str):
            # The legacy flink-conf.yaml keeps values as strings and Flink
            # converts them when an option is read, accepting "true"
            # case-insensitively, so "false" must not stay truthy.
            return value.strip().lower() == "true"
        if config_type is timedelta:
            return _parse_duration_option(key, value)

        try:
            if issubclass(config_type, Enum) and isinstance(value, str):
                for member in config_type:
                    if value.casefold() in {
                        member.name.casefold(),
                        str(member.value).casefold(),
                    }:
                        return member
            return config_type(value)
        except (ValueError, TypeError) as e:
            msg = f"Invalid value for {key}: {value}"
            raise ValueError(msg) from e

    @override
    def get_str(self, key: str, default: str | None = None) -> str | None:
        return self._get_value_with_type(key, str, default)

    @override
    def get(self, option: ConfigOption[T]) -> T | None:
        if option.get_key() == _TRACE_LOG_TARGETS_KEY:
            value = _parse_targets(
                self.conf_data.get(option.get_key(), option.get_default_value())
            )
        elif option.get_type() is dict:
            value = self._get_map_value(option)
        else:
            value = self._get_value_with_type(
                option.get_key(), option.get_type(), option.get_default_value()
            )
        return option.validate(value)

    def _get_map_value(self, option: ConfigOption) -> dict[str, str | None] | None:
        """Read a map option from an explicit map or flattened prefixed entries."""
        key = option.get_key()
        exact = self.conf_data.get(key)
        if exact is not None:
            if not isinstance(exact, dict):
                msg = f"{key}: expected dict"
                raise ValueError(msg)
            return {
                _map_key(key, name): _map_string_value(value)
                for name, value in exact.items()
            }
        prefix = f"{key}."
        collected = {
            name[len(prefix) :]: _map_string_value(value)
            for name, value in self.conf_data.items()
            if isinstance(name, str) and name.startswith(prefix)
        }
        if collected:
            return collected
        return option.get_default_value()

    @override
    def set_str(self, key: str, value: str) -> None:
        self.conf_data[key] = value

    @override
    def set(self, option: ConfigOption[T], value: T) -> None:
        if option.get_key() == _TRACE_LOG_TARGETS_KEY:
            stored = _serialize_targets(value)
        elif option.get_type() is dict and isinstance(value, dict):
            key = option.get_key()
            prefix = f"{key}."
            for existing in [
                name
                for name in self.conf_data
                if isinstance(name, str) and name.startswith(prefix)
            ]:
                del self.conf_data[existing]
            stored = {
                _map_key(key, name): _map_string_value(item)
                for name, item in value.items()
            }
        elif option.get_type() is timedelta:
            stored = format_duration(_parse_duration_option(option.get_key(), value))
        else:
            stored = value.value if isinstance(value, Enum) else value
        self.conf_data[option.get_key()] = stored

    def get_conf_data(self) -> dict:
        """Get the configuration data dictionary.

        Returns:
            dict: A dictionary containing all configuration items
        """
        return self.conf_data

    def get_config_data_by_prefix(self, prefix: str) -> dict:
        """Extract configuration items for a specific prefix from the configuration
        data.

        Parameters:
            prefix: The prefix for the key of configuration items.

        Returns:
            dict: A dictionary contains the configuration items for the specified
            key with the prefix. The keys are the configuration item names with
            the prefix removed, and the values are the corresponding configuration
            values.
        """
        prefix = f"{prefix}."
        result = {}
        for key, value in self.conf_data.items():
            if key.startswith(prefix):
                sub_key = key[len(prefix) :]
                result[sub_key] = value
        return result


def _map_key(option_key: str, name: Any) -> str:
    if name is None:
        msg = f"{option_key}: map keys must not be null"
        raise ValueError(msg)
    return str(name)


def _map_string_value(value: Any) -> str | None:
    if value is None:
        return None
    if isinstance(value, bool):
        return "true" if value else "false"
    return str(value)


def _parse_duration_option(key: str, value: Any) -> timedelta:
    """Parse one duration option.

    The getter returns this timedelta. The setter formats it before storing it.
    """
    try:
        return parse_duration(value)
    except ValueError as error:
        msg = f"Invalid duration for '{key}': {error}"
        raise ValueError(msg) from error
