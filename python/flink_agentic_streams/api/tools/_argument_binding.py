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
"""Reversible conversion between Python tool calls and named arguments."""

import inspect
from collections.abc import Callable, Mapping
from copy import deepcopy
from dataclasses import dataclass
from typing import Any

from flink_agentic_streams.api.stability import internal

_UNNAMED = "Cannot map positional tool arguments to parameter names"


@internal
def _extract_dict_arguments(
    args: tuple, kwargs: Mapping[str, Any]
) -> Mapping[str, Any]:
    """Prefer keyword arguments, falling back to the first positional dictionary."""
    return kwargs if kwargs else (args[0] if args else {})


@internal
@dataclass(frozen=True)
class _BoundToolArguments:
    """Named values and the information needed to restore one call's shape."""

    arguments: dict[str, Any]
    positional_names: tuple[str, ...] = ()
    positional_only: tuple[inspect.Parameter, ...] = ()
    positional_dict: bool = False
    ignored_args: tuple = ()

    @classmethod
    def from_dict(cls, args: tuple, kwargs: Mapping[str, Any]) -> "_BoundToolArguments":
        """Bind the effective dictionary and remember unused positional arguments."""
        arguments = _extract_dict_arguments(args, kwargs)
        if not isinstance(arguments, Mapping):
            msg = "Expected a dictionary of tool arguments"
            raise TypeError(msg)
        if args and not kwargs:
            return cls(dict(arguments), positional_dict=True, ignored_args=args[1:])
        return cls(dict(arguments), ignored_args=args)

    @classmethod
    def from_positional(
        cls,
        positional: dict[str, Any],
        kwargs: Mapping[str, Any],
        positional_only: tuple[inspect.Parameter, ...] = (),
        *,
        ignored_args: tuple = (),
    ) -> "_BoundToolArguments":
        """Merge positional and keyword values without validating the full call."""
        for name in positional:
            if name in kwargs:
                msg = f"multiple values for argument {name!r}"
                raise TypeError(msg)
        return cls(
            {**positional, **kwargs},
            tuple(positional),
            positional_only,
            ignored_args=ignored_args,
        )

    @classmethod
    def single(
        cls, name: str, args: tuple, kwargs: Mapping[str, Any]
    ) -> "_BoundToolArguments":
        """Bind a tool whose first argument can also be supplied by name."""
        return cls.from_positional(
            {name: args[0]} if args else {}, kwargs, ignored_args=args[1:]
        )

    @classmethod
    def from_callable(
        cls, call: Callable, args: tuple, kwargs: Mapping[str, Any]
    ) -> "_BoundToolArguments":
        """Bind a custom tool using its call signature."""
        try:
            signature = inspect.signature(call)
        except (TypeError, ValueError) as error:
            if args:
                raise ValueError(_UNNAMED) from error
            return cls(dict(kwargs))

        positional_only = tuple(
            p for p in signature.parameters.values() if p.kind is p.POSITIONAL_ONLY
        )
        for param in positional_only:
            if param.name in kwargs:
                msg = (
                    f"keyword argument {param.name!r} conflicts with the "
                    "positional-only parameter of the same name."
                )
                raise ValueError(msg)
        # Later hooks may consume extra keywords or supply missing values.
        bound = signature.bind_partial(*args).arguments
        if any(
            signature.parameters[name].kind is inspect.Parameter.VAR_POSITIONAL
            for name in bound
        ):
            raise ValueError(_UNNAMED)
        return cls.from_positional(bound, kwargs, positional_only)

    def restore(self, updated: Mapping[str, Any]) -> tuple[tuple, dict[str, Any]]:
        """Restore the original positional prefix where the values still exist."""
        kwargs = dict(updated)
        if self.positional_dict:
            return (kwargs, *self.ignored_args), {}
        if self.ignored_args and not self.positional_names:
            # Clearing keywords must not activate a previously ignored dictionary.
            return (self.ignored_args if kwargs else ()), kwargs

        # Fill only gaps preceding a supplied positional-only argument.
        args = []
        for param in reversed(self.positional_only):
            if param.name in kwargs:
                args.append(kwargs.pop(param.name))
            elif args:
                if param.default is param.empty:
                    msg = f"Missing required positional-only argument: {param.name}"
                    raise TypeError(msg)
                args.append(deepcopy(param.default))
        args.reverse()
        if len(args) == len(self.positional_only):
            for name in self.positional_names[len(args) :]:
                if name not in kwargs:
                    break
                args.append(kwargs.pop(name))
        # Never promote an ignored value when a hook removes the first argument.
        if args:
            args.extend(self.ignored_args)
        return tuple(args), kwargs
