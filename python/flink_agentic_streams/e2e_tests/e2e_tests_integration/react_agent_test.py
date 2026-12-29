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
import os
import sys
import sysconfig
from pathlib import Path

import pytest
from pyflink.common.typeinfo import BasicTypeInfo, ExternalTypeInfo, RowTypeInfo
from pyflink.datastream import StreamExecutionEnvironment
from pyflink.table import DataTypes, Schema, StreamTableEnvironment

from flink_agentic_streams.api.agents.react_agent import ReActAgent
from flink_agentic_streams.api.chat_message import ChatMessage, MessageRole
from flink_agentic_streams.api.core_options import AgentExecutionOptions
from flink_agentic_streams.api.execution_environment import AgentsExecutionEnvironment
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.resource import (
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.tools.tool import Tool
from flink_agentic_streams.e2e_tests.e2e_tests_integration.react_agent_native_structured_output import (
    RecordingOllamaChatModelConnection,
    StockResult,
)
from flink_agentic_streams.e2e_tests.e2e_tests_integration.react_agent_tools import (
    get_stock,
)
from flink_agentic_streams.e2e_tests.test_utils import (
    assert_tool_invoked,
    collect_tool_invocations,
    require_ollama_model,
)

OLLAMA_MODEL = os.environ.get("REACT_OLLAMA_MODEL", "qwen3.5:2b")
SKU = "AX-104"


@pytest.fixture
def inventory_env(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    require_ollama_model(OLLAMA_MODEL)
    monkeypatch.setenv("PYTHONPATH", sysconfig.get_paths()["purelib"])
    stream_env = StreamExecutionEnvironment.get_execution_environment()
    stream_env.set_python_executable(sys.executable)
    stream_env.set_parallelism(1)
    table_env = StreamTableEnvironment.create(stream_env)
    env = AgentsExecutionEnvironment.get_execution_environment(stream_env, table_env)
    env.get_config().set(AgentExecutionOptions.MODEL_MAX_RETRIES, 3)
    log_dir = tmp_path / "trace_logs"
    log_dir.mkdir()
    env.get_config().set_str("trace-log.base-dir", str(log_dir))

    connection = RecordingOllamaChatModelConnection
    env.add_resource(
        "ollama",
        ResourceType.CHAT_MODEL_CONNECTION,
        ResourceDescriptor(
            clazz=f"{connection.__module__}.{connection.__name__}",
            host="http://localhost:11434",
            timeout=240.0,
            record_file=str(tmp_path / "ollama_requests.jsonl"),
        ),
    )
    env.add_resource("get_stock", ResourceType.TOOL, Tool.from_callable(get_stock))
    return env, stream_env, table_env


def _inventory_agent(output_schema: RowTypeInfo | type[StockResult]) -> ReActAgent:
    question = "How many units of SKU {sku} are in stock?"
    if isinstance(output_schema, RowTypeInfo):
        question += (
            " After the tool returns, reply with only a JSON object. For example, if the"
            ' quantity is 42, reply with {"result":42}.'
        )
    return ReActAgent(
        chat_model=ResourceDescriptor(
            clazz=ResourceName.ChatModel.OLLAMA_SETUP,
            connection="ollama",
            model=OLLAMA_MODEL,
            think=False,
            keep_alive="5m",
            additional_kwargs={"seed": 42},
            tools=["get_stock"],
        ),
        prompt=Prompt.from_messages(
            messages=[
                ChatMessage.of(
                    MessageRole.SYSTEM,
                    "Use get_stock to look up the available quantity. Return the "
                    "quantity from the tool in the result field.",
                ),
                ChatMessage.of(MessageRole.USER, question),
            ],
        ),
        output_schema=output_schema,
    )


def _check_stock_lookup(tmp_path: Path) -> list[dict]:
    invocations = collect_tool_invocations(tmp_path / "trace_logs")
    assert_tool_invoked(invocations, "get_stock", {"sku": SKU})

    lines = (tmp_path / "ollama_requests.jsonl").read_text().splitlines()
    requests = [json.loads(line) for line in lines]
    loop = [request for request in requests if request["format"] is None]
    assert any("get_stock" in request["tool_calls"] for request in loop), requests
    assert any("137" in request["tool_results"] for request in loop), requests
    for request in loop:
        assert request["tools"] == ["get_stock"]
    return requests


def test_react_agent_on_remote_runner(inventory_env, tmp_path: Path) -> None:
    """A RowTypeInfo schema uses prompt-based output through the Table API."""
    env, _, table_env = inventory_env
    table = table_env.from_elements([(SKU,)], ["sku"])
    row_type = RowTypeInfo([BasicTypeInfo.INT_TYPE_INFO()], ["result"])
    schema = Schema.new_builder().column("result", DataTypes.INT()).build()
    output = (
        env.from_table(input=table, key_selector=lambda row: row[0])
        .apply(_inventory_agent(row_type))
        .to_table(schema=schema, output_type=ExternalTypeInfo(row_type))
    )

    with output.execute().collect() as results:
        assert [row[0] for row in results] == [137]
    requests = _check_stock_lookup(tmp_path)
    assert all(request["format"] is None for request in requests), requests


def test_react_agent_native_structured_output_on_remote_runner(
    inventory_env, tmp_path: Path
) -> None:
    """The last Ollama request converts the tool-loop answer using the native schema."""
    env, stream_env, _ = inventory_env
    source = stream_env.from_collection([{"sku": SKU}])
    output = (
        env.from_datastream(input=source, key_selector=lambda value: value["sku"])
        .apply(_inventory_agent(StockResult))
        .to_datastream(StockResult)
    )

    results = list(output.execute_and_collect())
    assert len(results) == 1
    assert isinstance(results[0], StockResult)
    assert results[0].result == 137

    requests = _check_stock_lookup(tmp_path)
    assert requests[-1]["format"] is not None, requests
    for request in requests:
        if request["format"] is not None:
            assert request["tools"] == []
            assert request["format"] == StockResult.model_json_schema()
