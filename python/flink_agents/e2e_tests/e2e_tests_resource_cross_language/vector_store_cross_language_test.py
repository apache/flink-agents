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
import os
import sys
import sysconfig
import uuid
from pathlib import Path

import pytest
from pyflink.common import Encoder, WatermarkStrategy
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

from flink_agents.api.execution_environment import AgentsExecutionEnvironment
from flink_agents.e2e_tests.e2e_tests_resource_cross_language.vector_store_cross_language_agent import (
    VectorStoreCrossLanguageAgent,
)
from flink_agents.e2e_tests.test_utils import require_ollama_model

current_dir = Path(__file__).parent

OLLAMA_MODEL = os.environ.get("OLLAMA_EMBEDDING_MODEL", "nomic-embed-text:latest")

os.environ["PYTHONPATH"] = sysconfig.get_paths()["purelib"]


@pytest.mark.parametrize("embedding_type", ["JAVA", "PYTHON"])
@pytest.mark.parametrize(
    ("backend", "endpoint"),
    [("ELASTICSEARCH", "ES_HOST"), ("MILVUS", "MILVUS_URI")],
    ids=["elasticsearch", "milvus"],
)
def test_vector_store_integration(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    embedding_type: str,
    backend: str,
    endpoint: str,
) -> None:
    if not os.environ.get(endpoint):
        pytest.skip(f"{endpoint} is missing")
    require_ollama_model(OLLAMA_MODEL)
    monkeypatch.setenv("OLLAMA_EMBEDDING_MODEL", OLLAMA_MODEL)
    monkeypatch.setenv("EMBEDDING_TYPE", embedding_type)
    monkeypatch.setenv("VECTOR_STORE_BACKEND", backend)
    suffix = uuid.uuid4().hex
    monkeypatch.setenv("VECTOR_STORE_COLLECTION", f"my_documents_{suffix}")
    monkeypatch.setenv("VECTOR_STORE_TEST_COLLECTION", f"test_collection_{suffix}")

    env = StreamExecutionEnvironment.get_execution_environment()
    env.set_runtime_mode(RuntimeExecutionMode.STREAMING)
    env.set_parallelism(1)
    env.set_python_executable(sys.executable)

    # currently, bounded source is not supported due to runtime implementation, so
    # we use continuous file source here.
    input_datastream = env.from_source(
        source=FileSource.for_record_stream_format(
            StreamFormat.text_line_format(),
            f"file:///{current_dir}/../resources/java_chat_module_input",
        ).build(),
        watermark_strategy=WatermarkStrategy.no_watermarks(),
        source_name="streaming_agent_example",
    )

    deserialize_datastream = input_datastream.map(lambda x: str(x))

    agents_env = AgentsExecutionEnvironment.get_execution_environment(env=env)
    output_datastream = (
        agents_env.from_datastream(
            input=deserialize_datastream, key_selector=lambda x: "orderKey"
        )
        .apply(VectorStoreCrossLanguageAgent())
        .to_datastream()
    )

    result_dir = tmp_path / "results"
    result_dir.mkdir(parents=True, exist_ok=True)

    (
        output_datastream.map(
            lambda x: str(x).replace("\n", "").replace("\r", ""), Types.STRING()
        ).add_sink(
            StreamingFileSink.for_row_format(
                base_path=str(result_dir.absolute()),
                encoder=Encoder.simple_string_encoder(),
            ).build()
        )
    )

    agents_env.execute()

    actual_result = []
    for file in result_dir.iterdir():
        if file.is_dir():
            for child in file.iterdir():
                with child.open() as f:
                    actual_result.extend(f.readlines())
        if file.is_file():
            with file.open() as f:
                actual_result.extend(f.readlines())

    assert len(actual_result) >= 2
    assert "PASS" in actual_result[0]
    assert "PASS" in actual_result[1]
