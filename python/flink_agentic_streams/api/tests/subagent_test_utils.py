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
################################################################################
"""Shared sub-agent test doubles."""

from pydantic import BaseModel

from flink_agentic_streams.api.subagent import SubagentSetup


class Review(BaseModel):
    """Arguments of the typed double below."""

    path: str
    lines: int = 0
    payload: bytes


class Verdict(BaseModel):
    """Result of the typed double below."""

    approved: bool
    note: str = ""


class Nested(BaseModel):
    """A value object one level down, mirroring the Java nested case."""

    name: str
    count: int = 0
    blob: bytes


class WithNested(BaseModel):
    """Holds a :class:`Nested` object one level in, mirroring the Java case."""

    id: str
    nested: Nested


class TestSubagentSetup(SubagentSetup):
    """Shared ``SubagentSetup`` test double, constructible directly or from a
    resource descriptor (the YAML shape).

    Invocation behavior is supplied by the runtime context.
    """

    endpoint_url: str | None = None
    fail_on_call: bool = False


class TypedTestSubagentSetup(TestSubagentSetup):
    """Types its arguments and its result instead of spelling out a schema."""

    @classmethod
    def input_type(cls) -> type:
        """Return the declared argument type."""
        return Review

    @classmethod
    def result_type(cls) -> type:
        """Return the declared result type."""
        return Verdict


class NestedTypedTestSubagentSetup(TestSubagentSetup):
    """Types its arguments as a model holding a nested object."""

    @classmethod
    def input_type(cls) -> type:
        """Return the declared argument type."""
        return WithNested
