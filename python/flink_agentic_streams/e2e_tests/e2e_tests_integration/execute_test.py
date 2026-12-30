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
"""E2E tests for durable_execute() method in Flink execution environment."""

import json
import sysconfig
from pathlib import Path

import pytest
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
from flink_agentic_streams.e2e_tests.e2e_tests_integration.execute_test_agent import (
    ExecuteMultipleTestAgent,
    ExecuteTestAgent,
    ExecuteTestData,
    ExecuteTestKeySelector,
    ExecuteWithAsyncExceptionTestAgent,
    ExecuteWithAsyncTestAgent,
    ExecuteWithKwargsTestAgent,
    ExecuteWithSyncExceptionTestAgent,
)
from flink_agentic_streams.e2e_tests.test_utils import check_result

current_dir = Path(__file__).parent


@pytest.mark.parametrize(
    "scenarios",
    [
        pytest.param(
            [
                (ExecuteTestAgent, "basic"),
                (ExecuteMultipleTestAgent, "multiple"),
                (ExecuteWithKwargsTestAgent, "with_kwargs"),
            ],
            id="sync",
        ),
        pytest.param([(ExecuteWithAsyncTestAgent, "with_async")], id="async"),
        pytest.param(
            [(ExecuteWithAsyncExceptionTestAgent, "async_exception")],
            id="async-exception",
        ),
        pytest.param(
            [(ExecuteWithSyncExceptionTestAgent, "sync_exception")],
            id="sync-exception",
        ),
    ],
)
def test_durable_execute_flink(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, scenarios: list[tuple[type, str]]
) -> None:
    """Share a source and job for successful sync calls, with independent sinks."""
    monkeypatch.setenv("PYTHONPATH", sysconfig.get_paths()["purelib"])
    config = Configuration()
    config.set_string("state.backend.type", "rocksdb")
    config.set_string("execution.checkpointing.interval", "1s")
    config.set_string("restart-strategy.type", "disable")
    env = StreamExecutionEnvironment.get_execution_environment(config)
    env.set_runtime_mode(RuntimeExecutionMode.STREAMING)
    env.set_parallelism(1)

    input_datastream = env.from_source(
        source=FileSource.for_record_stream_format(
            StreamFormat.text_line_format(),
            f"file:///{current_dir}/../resources/execute_test_input",
        ).build(),
        watermark_strategy=WatermarkStrategy.no_watermarks(),
        source_name="execute_test_source",
    )

    deserialize_datastream = input_datastream.map(
        lambda x: ExecuteTestData.model_validate_json(x)
    )

    agents_env = AgentsExecutionEnvironment.get_execution_environment(env=env)
    for agent, name in scenarios:
        output = (
            agents_env.from_datastream(
                input=deserialize_datastream, key_selector=ExecuteTestKeySelector()
            )
            .apply(agent())
            .to_datastream()
        )
        output.map(json.dumps, Types.STRING()).add_sink(
            StreamingFileSink.for_row_format(
                base_path=str(tmp_path / name),
                encoder=Encoder.simple_string_encoder(),
            ).build()
        )

    agents_env.execute()
    for _, name in scenarios:
        check_result(
            result_dir=tmp_path / name,
            ground_truth_dir=current_dir.parent
            / "resources"
            / "ground_truth"
            / f"test_execute_{name}.txt",
        )
