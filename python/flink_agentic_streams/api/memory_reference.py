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
from __future__ import annotations

from typing import TYPE_CHECKING, Annotated, Any, ClassVar

from pydantic import BaseModel, ConfigDict, model_serializer

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.memory_object import MemoryType
from flink_agentic_streams.api.stability import Internal, stable

if TYPE_CHECKING:
    from flink_agentic_streams.api.runner_context import RunnerContext


@stable(since=V1_0_0)
class MemoryRef(BaseModel):
    """Reference to a specific data item in the Short-Term Memory."""

    TYPE_FIELD: Annotated[ClassVar[str], Internal()] = "@type"
    TYPE_VALUE: Annotated[ClassVar[str], Internal()] = "memory_ref"

    memory_type: MemoryType = MemoryType.SHORT_TERM
    path: str

    model_config: Annotated[ClassVar[ConfigDict], Internal()] = ConfigDict(frozen=True)

    @staticmethod
    def create(memory_type: MemoryType, path: str) -> MemoryRef:
        """Create a new MemoryRef instance based on the given path.

        Parameters
        ----------
        path: str
            The absolute path of the data in the Short-Term Memory.
        memory_type:
            The type of the memory object this reference points to.

        Returns:
        -------
        MemoryRef
            A new MemoryRef instance.
        """
        return MemoryRef(memory_type=memory_type, path=path)

    @model_serializer(mode="wrap")
    def _serialize_with_discriminator(self, handler: Any) -> dict[str, Any]:
        """Serialize this reference with its language-neutral type discriminator."""
        return {self.TYPE_FIELD: self.TYPE_VALUE, **handler(self)}

    def resolve(self, ctx: RunnerContext) -> Any:
        """Resolve the reference to get the actual data.

        Parameters
        ----------
        ctx: RunnerContext
            The current execution context, used to access Short-Term Memory.

        Returns:
        -------
        Any
            The deserialized, original data object.
        """
        if self.memory_type == MemoryType.SENSORY:
            return ctx.sensory_memory.get(self)
        elif self.memory_type == MemoryType.SHORT_TERM:
            return ctx.short_term_memory.get(self)
        else:
            msg = f"Unknown memory type: {self.memory_type}"
            raise RuntimeError(msg)
