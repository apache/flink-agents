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
"""Output schema and recording Ollama connection for the ReAct e2e tests.

Both live outside the test module because the agent runs in an interpreter inside
the Flink job: it restores the output schema and instantiates the connection by
module path, so this module must import without side effects.
"""

import json
import threading
from pathlib import Path
from typing import Any, ClassVar

from ollama import ChatResponse, Client
from pydantic import BaseModel, Field

from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.integrations.chat_models.ollama_chat_model import (
    OllamaChatModelConnection,
    OllamaConnectionConfiguration,
)

_RECORD_LOCK = threading.Lock()


class StockResult(BaseModel):
    """The available quantity for a product SKU."""

    result: int


class _RecordingClient:
    """Forwards ``chat`` to the Ollama client and appends one JSON line per request.

    The test reads the tool calls, returned observations and schema from a
    file because the client runs in the Flink worker process.
    """

    def __init__(self, delegate: Client, record_file: Path) -> None:
        self._delegate = delegate
        self._record_file = record_file

    def chat(self, **kwargs: Any) -> ChatResponse:
        response = self._delegate.chat(**kwargs)
        tools = kwargs.get("tools")
        tool_names = None if tools is None else [t["function"]["name"] for t in tools]
        record = {
            "tools": tool_names,
            "format": kwargs.get("format"),
            "tool_results": [
                message.content
                for message in kwargs["messages"]
                if message.role == "tool"
            ],
            "tool_calls": [
                call.function.name for call in response.message.tool_calls or []
            ],
        }
        with _RECORD_LOCK, self._record_file.open("a") as f:
            f.write(json.dumps(record) + "\n")
        return response


class RecordingOllamaConnectionConfiguration(OllamaConnectionConfiguration):
    """Add a request log to the standard Ollama connection options."""

    RESOURCE_NAME: ClassVar[str] = f"{__name__}.RecordingOllamaChatModelConnection"
    RECORD_FILE: ClassVar[ResourceOption[str]] = ResourceOption(
        "record_file",
        str,
        required=True,
        description="JSONL file each Ollama chat request is appended to.",
    )


class RecordingOllamaChatModelConnection(OllamaChatModelConnection):
    """Ollama connection that records every request it sends to the server."""

    _configuration = RecordingOllamaConnectionConfiguration

    record_file: str = Field(
        description=RecordingOllamaConnectionConfiguration.RECORD_FILE.get_description()
    )

    @property
    def client(self) -> _RecordingClient:
        """Return the Ollama client wrapped in a recorder."""
        return _RecordingClient(super().client, Path(self.record_file))
