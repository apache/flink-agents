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
#  limitations under the License.
#################################################################################
"""E2E tests: a Python-driven agent whose YAML declares a Java MCP server.

Companion to ``YamlJavaMCPCrossLanguageTest`` (Java entry point) — these cover
the Python entry point. ``load_yaml`` parses the agent YAML; the plan carries
the bundled Java MCP server (``clazz: mcp`` with ``type: java``) as a
``JavaResourceProvider`` across the cross-language JSON plan, and the
operator's Java resource cache discovers the ``add`` tool and ``ask_sum``
prompt against a real FastMCP endpoint.

Two consumers are covered: the YAML-declared ``type: java`` action uses them
from the Java side of the same job, and the ``type: python`` action resolves
them by name after Python discovery registered them, executing the tool over
the bridge.

Skipped when the cross-language test-jar (which ships the Java action class)
or the shared FastMCP server script is missing.
"""

import os
import subprocess
import sys
import sysconfig
import time
from pathlib import Path

import pytest
from pyflink.common import Configuration, Encoder
from pyflink.common.typeinfo import Types
from pyflink.datastream import StreamExecutionEnvironment
from pyflink.datastream.connectors.file_system import StreamingFileSink

from flink_agentic_streams.api.execution_environment import AgentsExecutionEnvironment

current_dir = Path(__file__).parent
_RESOURCES = current_dir.parent / "resources"
_REPO_ROOT = current_dir.parent.parent.parent.parent
# The tests jar ships the Java action class; match any project version instead
# of hardcoding one, so the test survives version bumps.
_CROSS_LANGUAGE_TARGET = (
    _REPO_ROOT
    / "e2e-test"
    / "flink-agentic-streams-end-to-end-tests-resource-cross-language"
    / "target"
)
_TEST_JARS = sorted(
    _CROSS_LANGUAGE_TARGET.glob(
        "flink-agentic-streams-end-to-end-tests-resource-cross-language-*-tests.jar"
    )
)
_TEST_JAR = (
    _TEST_JARS[0] if _TEST_JARS else _CROSS_LANGUAGE_TARGET / "missing-tests.jar"
)
# The same FastMCP fixture the Java-driven MCP e2e tests use: it advertises the
# `add` tool, the `fail_with_recovery_hint` tool, and the `ask_sum` prompt.
_MCP_SERVER_SCRIPT = (
    _REPO_ROOT
    / "e2e-test"
    / "flink-agentic-streams-end-to-end-tests-resource-cross-language"
    / "src"
    / "test"
    / "resources"
    / "mcp_server.py"
)

os.environ["PYTHONPATH"] = sysconfig.get_paths()["purelib"]


def _run_agent(yaml_file: str, agent_name: str, tmp_path: Path) -> None:
    """Run one YAML agent against the shared FastMCP endpoint and collect output."""
    server_process = subprocess.Popen([sys.executable, str(_MCP_SERVER_SCRIPT)])
    try:
        time.sleep(5)

        config = Configuration()
        config.set_string("python.pythonpath", sysconfig.get_paths()["purelib"])
        env = StreamExecutionEnvironment.get_execution_environment(config)
        env.set_parallelism(1)
        # Make the Java action class (and its helpers) visible to the Flink classpath.
        env.add_jars(f"file://{_TEST_JAR}")

        input_stream = env.from_collection(
            ["An input message"], type_info=Types.STRING()
        ).map(lambda x: x)

        agents_env = AgentsExecutionEnvironment.get_execution_environment(env=env)
        agents_env.load_yaml(_RESOURCES / yaml_file)
        output_datastream = (
            agents_env.from_datastream(input=input_stream, key_selector=lambda x: 0)
            .apply(agent_name)
            .to_datastream(Types.STRING())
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

        actual: list[str] = []
        for file in result_dir.iterdir():
            if file.is_dir():
                for child in file.iterdir():
                    with child.open() as f:
                        actual.extend(line.strip() for line in f if line.strip())
            elif file.is_file():
                with file.open() as f:
                    actual.extend(line.strip() for line in f if line.strip())

        joined = "\n".join(actual)
        assert "PASSED" in joined, f"expected a PASSED output record, got: {actual!r}"
        assert "FAILED" not in joined, f"the agent reported a failure: {actual!r}"
    finally:
        server_process.terminate()
        try:
            server_process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            server_process.kill()
            server_process.wait()


@pytest.mark.skipif(
    not _TEST_JAR.is_file(),
    reason=(
        "Cross-language test-jar is missing; run "
        "'mvn package -DskipTests -pl e2e-test/"
        "flink-agentic-streams-end-to-end-tests-resource-cross-language' first."
    ),
)
@pytest.mark.skipif(
    not _MCP_SERVER_SCRIPT.is_file(),
    reason="FastMCP server script is missing; build the e2e-test sources first.",
)
def test_yaml_java_mcp_cross_language_agent(tmp_path: Path) -> None:
    """``load_yaml`` → Java MCP discovery → Java action uses tool and prompt."""
    _run_agent(
        "yaml_java_mcp_cross_language_agent.yaml",
        "yaml_java_mcp_cross_language_agent",
        tmp_path,
    )


@pytest.mark.skipif(
    not _TEST_JAR.is_file(),
    reason=(
        "Cross-language test-jar is missing; run "
        "'mvn package -DskipTests -pl e2e-test/"
        "flink-agentic-streams-end-to-end-tests-resource-cross-language' first."
    ),
)
@pytest.mark.skipif(
    not _MCP_SERVER_SCRIPT.is_file(),
    reason="FastMCP server script is missing; build the e2e-test sources first.",
)
def test_yaml_java_mcp_python_consumer_agent(tmp_path: Path) -> None:
    """A Python action resolves and calls the Java MCP tool and prompt."""
    _run_agent(
        "yaml_java_mcp_python_consumer_agent.yaml",
        "yaml_java_mcp_python_consumer_agent",
        tmp_path,
    )
