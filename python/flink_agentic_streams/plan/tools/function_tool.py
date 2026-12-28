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
import json
from collections.abc import Mapping
from typing import Any

from pydantic import Field, PrivateAttr, field_validator, model_validator
from typing_extensions import override

from flink_agentic_streams.api.tools._argument_binding import _BoundToolArguments
from flink_agentic_streams.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agentic_streams.api.tools.tool_parameter_injection import (
    InjectedArg,
    merge_injected_args,
    normalize_injected_args,
    validate_injected_arg_names,
)
from flink_agentic_streams.plan.function import (
    JavaFunction,
    PythonFunction,
    read_function,
)
from flink_agentic_streams.plan.resource.java.java_resource_wrapper import (
    read_java_tool_metadata,
)
from flink_agentic_streams.plan.tools.function_schema import FunctionSchema


class FunctionTool(Tool):
    """Executable function tool.

    Registered tools carry the resource name in their metadata. The JVM
    supplies the description and schema for Java functions at first lookup.
    """

    func: PythonFunction | JavaFunction
    resource_name: str | None = Field(default=None, exclude=True)
    injected_args: dict[str, InjectedArg] = Field(default_factory=dict)
    _schema: FunctionSchema | None = PrivateAttr(default=None)

    @classmethod
    def from_java(cls, data: dict[str, Any]) -> "FunctionTool":
        """Restore a Java plan tool, deriving Python metadata from the callable."""
        func = read_function(data["function"])
        metadata = None
        if isinstance(func, JavaFunction):
            # Java writes placeholder metadata for Python functions.
            metadata = read_java_tool_metadata(data["metadata"])
        return cls(
            resource_name=data["metadata"]["name"] if metadata is None else None,
            func=func,
            metadata=metadata,
            injected_args=data.get("injected_args", {}),
        )

    @field_validator("func")
    @classmethod
    def _isolate_java_binding(
        cls, func: PythonFunction | JavaFunction
    ) -> PythonFunction | JavaFunction:
        # Tools sharing one descriptor can hide different injected arguments.
        if isinstance(func, JavaFunction):
            func = func.model_copy()
            func.set_java_resource_adapter(None)
        return func

    @model_validator(mode="before")
    @classmethod
    def _normalize_injected_args(cls, data: dict) -> dict:
        if isinstance(data, dict) and "injected_args" in data:
            data = dict(data)
            data["injected_args"] = normalize_injected_args(data["injected_args"])
        return data

    @model_validator(mode="after")
    def _bind_function(self) -> "FunctionTool":
        name = self.resource_name
        if name is None and self.metadata is not None:
            name = self.metadata.name
        if isinstance(self.func, PythonFunction):
            callable_ = self.func.as_callable()
            if name is None:
                name = callable_.__name__
            self.injected_args = merge_injected_args(
                getattr(callable_, "_injected_args", None),
                self.injected_args,
                tool_name=name,
            )
            validate_injected_arg_names(callable_, self.injected_args)
            self._schema = FunctionSchema(
                callable_,
                list(self.injected_args),
                tool_name=name,
                tool_description=self.metadata.description if self.metadata else None,
            )
            self.metadata = self._schema.metadata
        elif self.resource_name is not None:
            # A Python plan can name a Java function before the JVM supplies its schema.
            self.metadata = ToolMetadata(
                name=self.resource_name, description="", args_schema={}
            )
        return self

    def set_java_resource_adapter(self, adapter: Any) -> None:
        """Bind the JVM adapter and resolve the signature once per tool instance."""
        if not isinstance(self.func, JavaFunction):
            return
        if not self.func.is_bound:
            self._resolve_java_metadata(adapter, self.func)
        self.func.set_java_resource_adapter(adapter)

    def _resolve_java_metadata(self, adapter: Any, func: JavaFunction) -> None:
        flat = adapter.getJavaToolMetadata(
            func.qualname,
            func.method_name,
            func.parameter_types,
            list(self.injected_args),
        )
        name = self.metadata.name if self.metadata is not None else func.method_name
        self.injected_args = merge_injected_args(
            _parse_injected_args_json(flat.get("injectedArgs")),
            self.injected_args,
            tool_name=name,
        )
        self.metadata = ToolMetadata(
            name=name,
            description=flat.get("description", ""),
            args_schema=json.loads(flat.get("inputSchema", "{}")),
        )

    @classmethod
    @override
    def tool_type(cls) -> ToolType:
        """Get the tool type."""
        return ToolType.FUNCTION

    @override
    def _bind_arguments(
        self, args: tuple, kwargs: Mapping[str, Any]
    ) -> _BoundToolArguments:
        # Keep all-keyword calls intact since the schema accepts them.
        positional_only = ()
        if args and self._schema is not None:
            positional_only = tuple(
                p
                for p in self._schema.signature.parameters.values()
                if p.kind is p.POSITIONAL_ONLY
            )
        return _BoundToolArguments.from_positional(
            self._named_arguments(args, {}), kwargs, positional_only
        )

    def _named_arguments(self, args: tuple, kwargs: dict) -> dict:
        """Name the supplied arguments without validating or filling defaults."""
        if not args:
            return kwargs
        if self._schema is None:
            msg = "Java tools require named arguments"
            raise TypeError(msg)
        return self._schema.signature.bind_partial(*args, **kwargs).arguments

    @override
    def call(self, *args: Any, **kwargs: Any) -> Any:
        """Validate and execute the complete arguments supplied by the caller."""
        kwargs = self._named_arguments(args, kwargs)
        if self._schema is not None:
            values = self._schema.bind(kwargs)
            positional = []
            for name, parameter in self._schema.signature.parameters.items():
                if parameter.kind is parameter.POSITIONAL_ONLY:
                    positional.append(values.pop(name))
            return self.func(*positional, **values)
        if not self.func.is_bound:
            return self.func(**kwargs)
        return self.func.invoke_tool(kwargs, list(self.injected_args))


def _parse_injected_args_json(payload: str | None) -> dict[str, InjectedArg]:
    if not payload:
        return {}
    raw = json.loads(payload)
    return normalize_injected_args(raw)
