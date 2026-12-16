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
"""Compare the declared parameters of corresponding Java and Python Resources."""

from pathlib import Path
from typing import Any

from flink_agents.api.chat_models.chat_model import BaseChatModelSetupConfiguration
from flink_agents.api.configuration import ConfigOption, NumericRange
from flink_agents.api.embedding_models.embedding_model import (
    BaseEmbeddingModelSetupConfiguration,
)
from flink_agents.api.resource import ResourceName
from flink_agents.api.resource_option import ResourceOption
from flink_agents.integrations.chat_models.ollama_chat_model import (
    OllamaConnectionConfiguration,
    OllamaSetupConfiguration,
)
from flink_agents.integrations.embedding_models.local.ollama_embedding_model import (
    OllamaEmbeddingConnectionConfiguration,
    OllamaEmbeddingSetupConfiguration,
)
from flink_agents.plan.tests.compatibility.check_java_python_config_options_parity import (
    assert_python_option_matches_java,
    collect_java_config_options,
    collect_python_config_options,
)


def assert_resource_options_match_java(
    python_class: type,
    java_class: Any,
    jvm: Any,
    differences: dict[str, dict[str, tuple[Any, Any]]],
    python_only: frozenset[str] = frozenset(),
) -> None:
    """Compare all declarations, pinning both sides of intentional differences.

    Options named in ``python_only`` are declared only in Python and skipped.
    """
    python_options = collect_python_config_options(python_class)
    java_options = collect_java_config_options(java_class, jvm)
    assert python_only <= python_options.keys(), python_class.__name__
    assert python_only.isdisjoint(java_options.keys()), python_class.__name__
    assert python_options.keys() - python_only == java_options.keys(), (
        python_class.__name__
    )
    assert differences.keys() <= python_options.keys(), python_class.__name__
    for name, option in python_options.items():
        if name in python_only:
            continue
        assert isinstance(option, ResourceOption), name
        java_option = java_options[name]
        assert java_option.getClass().getName() == (
            "org.apache.flink.agents.api.configuration.ResourceOption"
        ), name
        metadata = {
            "key": option.get_key(),
            "config_type": option.get_type(),
            "default": option.get_default_value(),
            "description": option.get_description(),
            "required": option.is_required(),
            "constraint": option.get_constraint(),
        }
        for field, (python_value, java_value) in differences.get(name, {}).items():
            assert metadata[field] == python_value, (name, field)
            metadata[field] = java_value
        assert_python_option_matches_java(name, ConfigOption(**metadata), java_option)


def main() -> None:
    from pyflink.java_gateway import get_gateway
    from pyflink.util.java_utils import add_jars_to_context_class_loader

    root = Path(__file__).resolve().parents[5]
    jars = [
        *root.glob("api/target/flink-agents-api-*.jar"),
        *root.glob("integrations/chat-models/ollama/target/flink-agents-*.jar"),
        *root.glob("integrations/embedding-models/ollama/target/flink-agents-*.jar"),
    ]
    add_jars_to_context_class_loader([jar.as_uri() for jar in jars])
    jvm = get_gateway().jvm
    class_loader = jvm.java.lang.Thread.currentThread().getContextClassLoader()
    assert_resource_options_match_java(
        BaseChatModelSetupConfiguration,
        class_loader.loadClass(
            "org.apache.flink.agents.api.chat.model.BaseChatModelSetupConfiguration"
        ),
        jvm,
        {},
    )
    assert_resource_options_match_java(
        OllamaSetupConfiguration,
        class_loader.loadClass(
            "org.apache.flink.agents.integrations.chatmodels.ollama.OllamaSetupConfiguration"
        ),
        jvm,
        {},
    )
    java_configuration = class_loader.loadClass(
        "org.apache.flink.agents.integrations.chatmodels.ollama.OllamaConnectionConfiguration"
    )
    assert (
        OllamaConnectionConfiguration.RESOURCE_NAME
        == ResourceName.ChatModel.OLLAMA_CONNECTION
    )
    assert java_configuration.getDeclaredField("RESOURCE_NAME").get(None) == (
        ResourceName.ChatModel.Java.OLLAMA_CONNECTION
    )
    assert_resource_options_match_java(
        OllamaConnectionConfiguration,
        java_configuration,
        jvm,
        {
            "TIMEOUT": {
                "config_type": (float, int),
                "default": (60.0, 60),
                "constraint": (
                    NumericRange.greater_than(0.0),
                    NumericRange.greater_than(0),
                ),
            },
        },
    )

    _assert_ollama_embedding_options_match_java(class_loader, jvm)


def _assert_ollama_embedding_options_match_java(class_loader: Any, jvm: Any) -> None:
    """Compare the shared embedding setup and the Ollama embedding declarations."""
    java_package = "org.apache.flink.agents.integrations.embeddingmodels.ollama"
    assert_resource_options_match_java(
        BaseEmbeddingModelSetupConfiguration,
        class_loader.loadClass(
            "org.apache.flink.agents.api.embedding.model."
            "BaseEmbeddingModelSetupConfiguration"
        ),
        jvm,
        {},
    )
    # The Java connection has no timeout: ollama4j does not bound embedding requests.
    for python_configuration, resource_name, java_resource_name, python_only in (
        (
            OllamaEmbeddingConnectionConfiguration,
            ResourceName.EmbeddingModel.OLLAMA_CONNECTION,
            ResourceName.EmbeddingModel.Java.OLLAMA_CONNECTION,
            frozenset({"TIMEOUT"}),
        ),
        (
            OllamaEmbeddingSetupConfiguration,
            ResourceName.EmbeddingModel.OLLAMA_SETUP,
            ResourceName.EmbeddingModel.Java.OLLAMA_SETUP,
            frozenset(),
        ),
    ):
        java_configuration = class_loader.loadClass(
            f"{java_package}.{python_configuration.__name__}"
        )
        assert resource_name == python_configuration.RESOURCE_NAME
        assert (
            java_configuration.getDeclaredField("RESOURCE_NAME").get(None)
            == java_resource_name
        )
        assert_resource_options_match_java(
            python_configuration,
            java_configuration,
            jvm,
            {},
            python_only=python_only,
        )


if __name__ == "__main__":
    main()
