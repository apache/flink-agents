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

set -e

show_help() {
    cat <<EOF
Build Flink Agentic Streams Java and Python artifacts

Usage: $0 [options]

Options:
  -j, --java        Build only Java artifacts
  -p, --python      Build only Python artifacts
  -h, --help        Display this help message
EOF
}

# Parse command-line arguments
build_java=true
build_python=true
while [[ "$#" -gt 0 ]]; do
    case $1 in
        -p|--python)
            build_java=false
            ;;
        -j|--java)
            build_python=false
            ;;
        -h|--help)
            show_help
            exit 0
            ;;
        *)
            echo "Error: Unknown option '$1'" >&2
            show_help
            exit 1
            ;;
    esac
    shift
done

CURR_DIR=`pwd`
BASE_DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" >/dev/null && pwd )"
PROJECT_ROOT="${BASE_DIR}/../"

# Skip spotless code-style check when SKIP_SPOTLESS_CHECK is set.
# Style enforcement is owned by the dedicated `Code Style Check` CI job
# (and `tools/lint.sh` locally), so other CI jobs append this flag to
# every mvn invocation to avoid masking real test failures with style
# violations. Unset (default) preserves local-dev behavior.
SPOTLESS_FLAG=""
if [ "${SKIP_SPOTLESS_CHECK}" = "true" ] || [ "${SKIP_SPOTLESS_CHECK}" = "1" ]; then
    SPOTLESS_FLAG="-Dspotless.skip=true"
fi

# build java
if $build_java; then
    mvn --version
    mvn clean install -DskipTests -B ${SPOTLESS_FLAG}
fi

if $build_python; then
  # copy flink-agentic-streams-dist jars to python lib with version subdirectories
  PYTHON_LIB_DIR=${PROJECT_ROOT}/python/flink_agentic_streams/lib
  rm -rf ${PYTHON_LIB_DIR}
  mkdir -p ${PYTHON_LIB_DIR}

  PROJECT_VERSION=$(sed -n 's/.*<version>\(.*\)<\/version>.*/\1/p' pom.xml | head -n 2 | tail -n 1)

  DIST_DIR="${PROJECT_ROOT}/dist"

  # Copy common JAR (shared dependencies, ~110MB)
  echo "Processing common dependencies..."
  mkdir -p "${PYTHON_LIB_DIR}/common"
  common_jar="${DIST_DIR}/common/target/flink-agentic-streams-dist-common-${PROJECT_VERSION}.jar"
  if [ -f "$common_jar" ]; then
    cp "$common_jar" "${PYTHON_LIB_DIR}/common/"
    echo "  Copied: flink-agentic-streams-dist-common-${PROJECT_VERSION}.jar"
  else
    echo "  Warning: Common JAR file not found at $common_jar"
  fi

  # Copy thin JARs for each Flink version (only flink-agentic-streams code, ~1MB each)
  for version_dir in "${DIST_DIR}"/flink-*; do
    if [ -d "$version_dir" ]; then
      version_name=$(basename "$version_dir")
      echo "Processing $version_name..."

      # Create corresponding lib subdirectory
      mkdir -p "${PYTHON_LIB_DIR}/${version_name}"

      # Find and copy the thin JAR file
      thin_jar="${version_dir}/target/flink-agentic-streams-dist-${version_name}-${PROJECT_VERSION}-thin.jar"
      if [ -f "$thin_jar" ]; then
        cp "$thin_jar" "${PYTHON_LIB_DIR}/${version_name}/"
        echo "  Copied: flink-agentic-streams-dist-${version_name}-${PROJECT_VERSION}-thin.jar"
      else
        echo "  Warning: Thin JAR file not found at $thin_jar"
      fi
    fi
  done

  # build python
  cd python
  rm -rf dist/  # Clean old build artifacts before building
  python3 -m pip install uv==0.11.0
  python3 -m uv lock
  python3 -m uv sync --extra dev
  python3 -m uv run python -m ensurepip --default-pip
  python3 -m uv run python -m build
  # sync already installed this project's dependencies. Replace only the
  # editable project with the wheel containing the distribution JARs.
  python3 -m uv pip install --python .venv --no-deps dist/*.whl

  rm -rf ${PYTHON_LIB_DIR}
fi
