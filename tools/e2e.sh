#!/usr/bin/env bash
#    Licensed to the Apache Software Foundation (ASF) under one
#   or more contributor license agreements.  See the NOTICE file
#   distributed with this work for additional information
#   regarding copyright ownership.  The ASF licenses this file
#   to you under the Apache License, Version 2.0 (the
#   "License"); you may not use this file except in compliance
#   with the License.  You may obtain a copy of the License at
#
#       http://www.apache.org/licenses/LICENSE-2.0
#
#   Unless required by applicable law or agreed to in writing, software
#   distributed under the License is distributed on an "AS IS" BASIS,
#   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
#   See the License for the specific language governing permissions and
#  limitations under the License.
#

DEFAULT_FLINK_VERSION="2.3"

function require_jar {
  local module="flink-agentic-streams-end-to-end-tests-$1"
  local classifier="${2:-}"
  local jars=("$project_root/e2e-test/$module/target/$module-"*"$classifier.jar")
  if [[ ${#jars[@]} -ne 1 || ! -s "${jars[0]}" ]]; then
    echo "Expected one non-empty $module JAR in target/. Run tools/build.sh first." >&2
    return 1
  fi
  echo "${jars[0]}"
}

function run_test {
  local description="$1"
  local command="$2"

  printf "\n==============================================================================\n"
  printf "Running '${description}'\n"
  printf "==============================================================================\n"

  TOTAL=`expr $TOTAL + 1`

  ${command}
  exit_code="$?"

  if [[ ${exit_code} == 0 ]]; then
      printf "\n[PASS] '${description}' passed! Test exited with exit code 0.\n\n"
      PASSED=`expr $PASSED + 1`
  else
      printf "\n[FAIL] '${description}' failed! Test exited with exit code ${exit_code}\n\n"
  fi
}


function run_agent_plan_compatibility_test {
  if [[ ! -d "$python_dir" ]]; then
    echo "Error: Python directory '$python_dir' does not exist. Skipping test."
    return 1
  fi

  cd "$python_dir" && "${UV[@]}" run --no-sync bash ../e2e-test/test-scripts/test_agent_plan_compatibility.sh "$tempdir" "$jar_path"
}

function run_cross_language_config_test {
  if [[ ! -d "$python_dir" ]]; then
    echo "Error: Python directory '$python_dir' does not exist. Skipping test."
    return 1
  fi

  cd "$python_dir" && "${UV[@]}" run --no-sync bash ../e2e-test/test-scripts/test_java_config_in_python.sh
}

function run_resource_cross_language_test_in_java {
  if [[ ! -d "$python_dir" ]]; then
    echo "Error: Python directory '$python_dir' does not exist. Skipping test."
    return 1
  fi

  cd "$python_dir"

  # Get Python version from uv's virtual environment and set PYTHONPATH
  local python_version=$("${UV[@]}" run --no-sync python -c "import sys; print(f'python{sys.version_info.major}.{sys.version_info.minor}')" 2>/dev/null)
  if [[ -n "$python_version" ]]; then
    export PYTHONPATH="$python_dir/.venv/lib/$python_version/site-packages:$PYTHONPATH"
    echo "PYTHONPATH set to: $PYTHONPATH"
  fi

  "${UV[@]}" run --no-sync bash ../e2e-test/test-scripts/test_resource_cross_language.sh
}

function run_resource_cross_language_test_in_python {
  if [[ ! -d "$python_dir" ]]; then
      echo "Error: Python directory '$python_dir' does not exist. Skipping test."
      return 1
    fi

    cd "$python_dir" && "${UV[@]}" run --no-sync pytest flink_agentic_streams/e2e_tests/e2e_tests_resource_cross_language -s --reruns 2 --reruns-delay 5
}

function run_yaml_alias_parity_check {
  cd "$python_dir" && "${UV[@]}" run --no-sync python \
    flink_agentic_streams/plan/tests/compatibility/check_java_python_yaml_aliases_parity.py
}

function run_resource_consistency_check {
  if [[ ! -d "$python_dir" ]]; then
    echo "Error: Python directory '$python_dir' does not exist. Skipping test."
    return 1
  fi

  cd "$python_dir" && "${UV[@]}" run --no-sync python ../e2e-test/test-scripts/check_resource_consistency.py
}

export TOTAL=0
export PASSED=0

project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)" || exit 1
cd "$project_root" || exit 1

if [[ $# -eq 0 ]]; then
  bash tools/build.sh || exit 1
elif [[ $# -ne 1 || "$1" != "--skip-build" ]]; then
  echo "Usage: $0 [--skip-build]" >&2
  exit 2
fi

jar_path=$(require_jar agent-plan-compatibility) || exit 1
require_jar resource-cross-language -tests >/dev/null || exit 1

python_dir="$project_root/python"
if [[ ! -x "$python_dir/.venv/bin/python" ]]; then
  echo "Missing Python virtual environment. Run tools/build.sh first." >&2
  exit 1
fi

if command -v uv >/dev/null 2>&1; then
  UV=(uv)
elif python3 -m uv --version >/dev/null 2>&1; then
  UV=(python3 -m uv)
else
  echo "Error: uv not found. Run tools/build.sh first, or install uv." >&2
  exit 1
fi

cd "$python_dir" || exit 1
"${UV[@]}" pip install --python .venv "apache-flink~=${DEFAULT_FLINK_VERSION}.0" || exit 1

# Create temporary directory with better cross-platform compatibility
if command -v mktemp >/dev/null 2>&1; then
  tempdir=$(mktemp -d)
else
  # Fallback for systems without mktemp
  tempdir="/tmp/flink_agents_e2e_$$_$(date +%s)"
  mkdir -p "$tempdir"
fi
echo "tmpdir：$tempdir"

export JVM_ARGS="${JVM_ARGS} --add-exports java.base/jdk.internal.vm=ALL-UNNAMED"

run_test "Resource Cross-Language end-to-end test in Java" "run_resource_cross_language_test_in_java"
run_test "Resource Cross-Language end-to-end test in Python" "run_resource_cross_language_test_in_python"
run_test "Agent plan compatibility end-to-end test" "run_agent_plan_compatibility_test"
run_test "Cross-Language Config Option end-to-end test" "run_cross_language_config_test"
run_test "ResourceName and ResourceType Java vs Python consistency check" "run_resource_consistency_check"
run_test "YAML resource and event alias Java vs Python parity" "run_yaml_alias_parity_check"

# Clean up temporary directory
if [[ -d "$tempdir" ]]; then
  rm -rf "$tempdir"
fi

printf "\n$PASSED/$TOTAL bash e2e-tests passed\n"

if [[ "$PASSED" != "$TOTAL" ]]; then
    exit 1
fi
