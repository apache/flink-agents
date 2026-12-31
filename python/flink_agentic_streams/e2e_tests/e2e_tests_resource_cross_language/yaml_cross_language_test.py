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
"""Load Java actions, a Java tool and a Java chat model through the Python YAML loader."""

import sysconfig
from pathlib import Path

from pyflink.common import Configuration, Encoder
from pyflink.common.typeinfo import Types
from pyflink.datastream import RuntimeExecutionMode, StreamExecutionEnvironment
from pyflink.datastream.connectors.file_system import StreamingFileSink

from flink_agentic_streams.api.execution_environment import AgentsExecutionEnvironment
from flink_agentic_streams.e2e_tests.e2e_tests_resource_cross_language import (
    DEFAULT_OLLAMA_CHAT_MODEL,
)
from flink_agentic_streams.e2e_tests.test_utils import (
    assert_tool_invoked,
    collect_tool_invocations,
    require_ollama_model,
)

_RESOURCES = Path(__file__).parent.parent / "resources"


def test_yaml_python_host_with_java_actions(
    tmp_path: Path,
    cross_language_test_jar: Path,
) -> None:
    """Run YAML-declared Java actions with and without a tool call."""
    require_ollama_model(DEFAULT_OLLAMA_CHAT_MODEL)
    config = Configuration()
    config.set_string("python.pythonpath", sysconfig.get_paths()["purelib"])
    env = StreamExecutionEnvironment.get_execution_environment(config)
    env.set_runtime_mode(RuntimeExecutionMode.STREAMING)
    env.set_parallelism(1)
    env.add_jars(f"file://{cross_language_test_jar}")

    inputs = env.from_collection(
        [
            "Use the calculateBMI tool with weightKg=70 and heightM=1.75. "
            "Return just the BMI.",
            "Reply with just the word cat.",
        ],
        type_info=Types.STRING(),
    ).map(str)

    agents_env = AgentsExecutionEnvironment.get_execution_environment(env=env)
    log_dir = tmp_path / "trace_logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    agents_env.get_config().set_str("trace-log.base-dir", str(log_dir))
    agents_env.load_yaml(_RESOURCES / "yaml_cross_language_agent.yaml")

    output_datastream = (
        agents_env.from_datastream(input=inputs, key_selector=lambda x: "orderKey")
        .apply("yaml_cross_language_agent")
        .to_datastream()
    )

    result_dir = tmp_path / "results"
    result_dir.mkdir(parents=True, exist_ok=True)
    output_datastream.map(
        lambda x: str(x).replace("\n", "").replace("\r", ""), Types.STRING()
    ).add_sink(
        StreamingFileSink.for_row_format(
            base_path=str(result_dir.absolute()),
            encoder=Encoder.simple_string_encoder(),
        ).build()
    )

    agents_env.execute()

    responses = [
        line
        for file in result_dir.rglob("*")
        if file.is_file()
        for line in file.read_text().splitlines()
    ]
    assert len(responses) == 2, responses
    assert any("22" in answer for answer in responses), responses
    assert any("cat" in answer.lower() for answer in responses), responses
    assert_tool_invoked(
        collect_tool_invocations(log_dir),
        "calculateBMI",
        {"weightKg": 70, "heightM": 1.75},
    )
