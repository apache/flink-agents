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
"""Compare the declared parameters of shared Java and Python resource abstractions."""

from pathlib import Path
from typing import Any

from flink_agentic_streams.api.chat_models.chat_model import (
    BaseChatModelSetupConfiguration,
)
from flink_agentic_streams.api.embedding_models.embedding_model import (
    BaseEmbeddingModelSetupConfiguration,
)
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.tests.compatibility.check_java_python_config_options_parity import (
    assert_python_option_matches_java,
    collect_java_config_options,
    collect_python_config_options,
)


def assert_resource_options_match_java(
    python_class: type,
    java_class: Any,
    jvm: Any,
) -> None:
    """Compare all declared resource options and their metadata."""
    python_options = collect_python_config_options(python_class)
    java_options = collect_java_config_options(java_class, jvm)
    assert python_options.keys() == java_options.keys(), python_class.__name__
    for name, option in python_options.items():
        assert isinstance(option, ResourceOption), name
        java_option = java_options[name]
        assert java_option.getClass().getName() == (
            "org.apache.flink.agenticstreams.api.configuration.ResourceOption"
        ), name
        assert_python_option_matches_java(name, option, java_option)


def main() -> None:
    from pyflink.java_gateway import get_gateway
    from pyflink.util.java_utils import add_jars_to_context_class_loader

    root = Path(__file__).resolve().parents[5]
    jars = root.glob("api/target/flink-agentic-streams-api-*.jar")
    add_jars_to_context_class_loader([jar.as_uri() for jar in jars])
    jvm = get_gateway().jvm
    class_loader = jvm.java.lang.Thread.currentThread().getContextClassLoader()
    assert_resource_options_match_java(
        BaseChatModelSetupConfiguration,
        class_loader.loadClass(
            "org.apache.flink.agenticstreams.api.chat.model.BaseChatModelSetupConfiguration"
        ),
        jvm,
    )
    assert_resource_options_match_java(
        BaseEmbeddingModelSetupConfiguration,
        class_loader.loadClass(
            "org.apache.flink.agenticstreams.api.embedding.model."
            "BaseEmbeddingModelSetupConfiguration"
        ),
        jvm,
    )


if __name__ == "__main__":
    main()
