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
"""Fixtures for Python cross-language end-to-end tests."""

from pathlib import Path

import pytest


@pytest.fixture(scope="module")
def cross_language_test_jar() -> Path:
    """Find the module test JAR, rejecting missing or ambiguous builds."""
    repo_root = Path(__file__).resolve().parents[4]
    jar_dir = (
        repo_root
        / "e2e-test"
        / "flink-agentic-streams-end-to-end-tests-resource-cross-language"
        / "target"
    )
    test_jars = sorted(
        jar_dir.glob(
            "flink-agentic-streams-end-to-end-tests-resource-cross-language-*-tests.jar"
        )
    )
    if len(test_jars) > 1:
        message = (
            "Multiple cross-language test JARs found; remove stale JARs or run "
            "'mvn clean package -DskipTests -pl "
            "e2e-test/flink-agentic-streams-end-to-end-tests-resource-cross-language'. "
            f"Found: {', '.join(jar.name for jar in test_jars)}"
        )
        raise RuntimeError(message)
    if not test_jars:
        pytest.skip(
            "Cross-language test-jar is missing; run "
            "'mvn package -DskipTests -pl e2e-test/"
            "flink-agentic-streams-end-to-end-tests-resource-cross-language' first."
        )
    return test_jars[0]
