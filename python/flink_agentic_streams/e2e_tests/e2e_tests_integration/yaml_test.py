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
"""Run YAML-declared agents by name through the Flink remote runner."""

import os
import sysconfig
from pathlib import Path

from pyflink.common import Configuration, Encoder, WatermarkStrategy
from pyflink.common.typeinfo import Types
from pyflink.datastream import (
    RuntimeExecutionMode,
    StreamExecutionEnvironment,
)
from pyflink.datastream.connectors.file_system import (
    FileSource,
    StreamFormat,
    StreamingFileSink,
)

from flink_agentic_streams.api.execution_environment import AgentsExecutionEnvironment
from flink_agentic_streams.e2e_tests.e2e_tests_integration.tool_parameter_injection_agent import (
    OrderKeySelector,
)
from flink_agentic_streams.e2e_tests.e2e_tests_integration.yaml_test_actions import (
    YamlChatInput,
    YamlChatKeySelector,
    YamlChatOutput,
)
from flink_agentic_streams.e2e_tests.test_utils import (
    assert_tool_invoked,
    check_result,
    collect_tool_invocations,
    require_ollama_model,
)

current_dir = Path(__file__).parent
_RESOURCES = current_dir.parent / "resources"
_PYTHON_PATH = os.pathsep.join(
    [str(current_dir.parents[2]), sysconfig.get_paths()["purelib"]]
)

os.environ["PYTHONPATH"] = _PYTHON_PATH


def _stream_env() -> StreamExecutionEnvironment:
    config = Configuration()
    config.set_string("python.pythonpath", _PYTHON_PATH)
    env = StreamExecutionEnvironment.get_execution_environment(config)
    env.set_runtime_mode(RuntimeExecutionMode.STREAMING)
    env.set_parallelism(1)
    return env


def test_single_yaml_agent(tmp_path: Path) -> None:
    """Route the inventory and plain requests to different YAML chat models."""
    require_ollama_model("qwen3.5:2b")
    env = _stream_env()
    agents_env = AgentsExecutionEnvironment.get_execution_environment(env=env)
    log_dir = tmp_path / "trace_logs"
    log_dir.mkdir()
    agents_env.get_config().set_str("trace-log.base-dir", str(log_dir))
    agents_env.load_yaml(_RESOURCES / "yaml_test_agent.yaml")

    inputs = env.from_collection(
        [
            YamlChatInput(
                id=1,
                text=(
                    "Use get_stock to look up the stock quantity for SKU AX-104. "
                    "Reply with the quantity only."
                ),
            ),
            YamlChatInput(id=2, text="Reply with just the word cat."),
        ]
    )
    output = (
        agents_env.from_datastream(inputs, key_selector=YamlChatKeySelector())
        .apply("yaml_test_agent")
        .to_datastream()
    )

    with output.execute_and_collect() as results:
        answers = sorted((item["id"], item["answer"].strip()) for item in results)
    assert_tool_invoked(
        collect_tool_invocations(log_dir), "get_stock", {"sku": "AX-104"}
    )
    assert answers == [(1, "137"), (2, "cat")]


def test_chained_yaml_agents() -> None:
    """Both stages share the connection and response action declared at file scope."""
    require_ollama_model("qwen3.5:2b")
    env = _stream_env()
    agents_env = AgentsExecutionEnvironment.get_execution_environment(env=env)
    agents_env.load_yaml(_RESOURCES / "yaml_multi_agent.yaml")

    inputs = env.from_collection(
        [
            YamlChatInput(
                id=1,
                text=(
                    "Extract the order number from 'Please track order 4827.' "
                    "Reply with digits only."
                ),
            )
        ]
    )
    extracted = (
        agents_env.from_datastream(inputs, key_selector=YamlChatKeySelector())
        .apply("extractor_agent")
        .to_datastream()
        .map(lambda item: YamlChatOutput.model_validate(item))
    )
    formatted = (
        agents_env.from_datastream(extracted, key_selector=YamlChatKeySelector())
        .apply("formatter_agent")
        .to_datastream()
    )

    with formatted.execute_and_collect() as results:
        assert [(item["id"], item["answer"].strip()) for item in results] == [
            (1, "ORD-4827")
        ]


def test_yaml_tool_parameter_injection_agent(tmp_path: Path) -> None:
    """YAML ``injected_args`` hides tenant_id from schema and injects it at call time."""
    env = _stream_env()

    input_datastream = env.from_source(
        source=FileSource.for_record_stream_format(
            StreamFormat.text_line_format(),
            f"file:///{_RESOURCES}/tool_parameter_injection_input",
        ).build(),
        watermark_strategy=WatermarkStrategy.no_watermarks(),
        source_name="yaml_tool_parameter_injection_source",
    ).map(lambda x: str(x))

    agents_env = AgentsExecutionEnvironment.get_execution_environment(env=env)
    agents_env.get_config().set_str("tenant_id", "tenant-yaml")
    agents_env.load_yaml(_RESOURCES / "yaml_tool_parameter_injection_agent.yaml")

    output_datastream = (
        agents_env.from_datastream(input_datastream, key_selector=OrderKeySelector())
        .apply("yaml_tool_parameter_injection_agent")
        .to_datastream()
    )

    result_dir = tmp_path / "results"
    result_dir.mkdir(parents=True, exist_ok=True)

    output_datastream.map(lambda x: str(x), Types.STRING()).add_sink(
        StreamingFileSink.for_row_format(
            base_path=str(result_dir.absolute()),
            encoder=Encoder.simple_string_encoder(),
        ).build()
    )

    agents_env.execute()

    check_result(
        result_dir=result_dir,
        ground_truth_dir=_RESOURCES
        / "ground_truth"
        / "test_yaml_tool_parameter_injection.txt",
    )
