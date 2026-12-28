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
from importlib import import_module
from pathlib import Path
from unittest.mock import MagicMock, patch

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_message import ImageBlock, MessageRole, TextBlock
from flink_agentic_streams.api.events.chat_event import ChatResponseEvent
from flink_agentic_streams.api.events.event import InputEvent
from flink_agentic_streams.api.function import JavaFunction, PythonFunction
from flink_agentic_streams.api.prompts.prompt import LocalPrompt
from flink_agentic_streams.api.resource import (
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.resource_configuration import ResourceConfiguration
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.skills import Skills, SkillSourceSpec
from flink_agentic_streams.api.tools import InjectedArg
from flink_agentic_streams.api.tools.function_tool import FunctionTool
from flink_agentic_streams.api.yaml.loader import (
    _build_skills,
    build_agents,
    load_yaml,
    resolve_function,
)
from flink_agentic_streams.api.yaml.specs import SkillsSpec
from flink_agentic_streams.api.yaml.tests.fixtures import loader_targets
from flink_agentic_streams.runtime.remote_execution_environment import (
    RemoteExecutionEnvironment,
)

_FIXTURES = Path(__file__).parent / "fixtures"

_TARGETS_MODULE = "flink_agentic_streams.api.yaml.tests.fixtures.loader_targets"


def _registration_env() -> RemoteExecutionEnvironment:
    """Return an env for registering and inspecting YAML-loaded agents.

    These tests only call ``load_yaml`` and read back ``_agents`` / ``resources``;
    they never submit a job, so the Flink environment is mocked and no cluster or
    ``flink_agentic_streams.lib`` jar is needed.
    """
    with patch(
        "flink_agentic_streams.runtime.remote_execution_environment.StreamExecutionEnvironment"
    ):
        return RemoteExecutionEnvironment(env=MagicMock())


def test_resolve_function_python_with_module_attr() -> None:
    func = resolve_function(name="anything", function=f"{_TARGETS_MODULE}:increment")
    assert isinstance(func, PythonFunction)
    assert func.module == _TARGETS_MODULE
    assert func.qualname == "increment"
    # still callable
    assert func.as_callable() is loader_targets.increment


def test_resolve_function_python_with_class_method() -> None:
    # ``module:Class.method`` — the right side becomes
    # ``PythonFunction.qualname`` verbatim and ``as_callable`` does the
    # ``Class.method`` split internally.
    func = resolve_function(name="bump", function=f"{_TARGETS_MODULE}:Counter.bump")
    assert isinstance(func, PythonFunction)
    assert func.module == _TARGETS_MODULE
    assert func.qualname == "Counter.bump"
    assert func.as_callable() is loader_targets.Counter.bump


def test_resolve_function_no_function_fails() -> None:
    with pytest.raises(ValueError, match="'function' is required"):
        resolve_function(name="x", function=None)


def test_resolve_function_missing_colon_fails() -> None:
    # The dotted form used to be valid; under the new ``:`` syntax it
    # must be rejected so the user gets a clear "use module:qualname"
    # hint instead of a deep import failure.
    with pytest.raises(ValueError, match="module-or-class.:.qualname"):
        resolve_function(name="x", function=f"{_TARGETS_MODULE}.increment")


def test_resolve_function_multiple_colons_fails() -> None:
    with pytest.raises(ValueError, match="module-or-class.:.qualname"):
        resolve_function(name="x", function="a:b:c")


def test_resolve_function_empty_module_fails() -> None:
    with pytest.raises(ValueError, match="module-or-class.:.qualname"):
        resolve_function(name="x", function=":increment")


def test_resolve_function_empty_qualname_fails() -> None:
    with pytest.raises(ValueError, match="module-or-class.:.qualname"):
        resolve_function(name="x", function=f"{_TARGETS_MODULE}:")


def test_resolve_function_missing_target_raises_importerror() -> None:
    # PythonFunction loads lazily; trigger the import via as_callable().
    func = resolve_function(
        name="x",
        function=f"{_TARGETS_MODULE}:does_not_exist",
    )
    with pytest.raises((ImportError, AttributeError)):
        func.as_callable()


def test_build_agents_rejects_duplicate_agent_within_file(tmp_path: Path) -> None:
    yaml_text = (
        "agents:\n"
        "  - name: dup\n"
        "    actions:\n"
        "      - name: increment\n"
        f"        function: {_TARGETS_MODULE}:increment\n"
        "        trigger_conditions: [input]\n"
        "  - name: dup\n"
        "    actions:\n"
        "      - name: decrement\n"
        f"        function: {_TARGETS_MODULE}:decrement\n"
        "        trigger_conditions: [input]\n"
    )
    p = tmp_path / "dup.yaml"
    p.write_text(yaml_text)
    with pytest.raises(ValueError, match="dup"):
        build_agents(p)


@pytest.mark.parametrize("provider", ["typesafe", "openai"])
def test_decision_model_declarations_at_both_scopes(
    tmp_path: Path, provider: str
) -> None:
    source = tmp_path / "decisions.yaml"
    source.write_text(
        f"""decision_model_connections:
  - name: shared_connection
    clazz: {provider}
    api_key: test-key
decision_model_setups:
  - name: shared_model
    clazz: {provider}
    connection: shared_connection
    model: test-model
agents:
  - name: decisions
    decision_model_connections:
      - name: local_connection
        clazz: {provider}
        api_key: test-key
    decision_model_setups:
      - name: local_model
        clazz: {provider}
        connection: local_connection
        model: test-model
"""
    )

    agents, shared_resources, _ = build_agents(source)

    for resources, prefix in [
        (shared_resources, "shared"),
        (agents["decisions"].resources, "local"),
    ]:
        connection = resources[ResourceType.DECISION_MODEL_CONNECTION][
            f"{prefix}_connection"
        ]
        setup = resources[ResourceType.DECISION_MODEL][f"{prefix}_model"]
        assert connection.language == setup.language == "python"
        assert f"{connection.target_module}.{connection.target_clazz}" == getattr(
            ResourceName.DecisionModel, f"{provider.upper()}_CONNECTION"
        )
        assert f"{setup.target_module}.{setup.target_clazz}" == getattr(
            ResourceName.DecisionModel, f"{provider.upper()}_SETUP"
        )
        assert connection.arguments == {"api_key": "test-key"}
        assert setup.arguments == {
            "connection": f"{prefix}_connection",
            "model": "test-model",
        }


@pytest.mark.parametrize(
    "section", ["decision_model_connections", "decision_model_setups"]
)
def test_decision_model_yaml_rejects_java_implementations(
    tmp_path: Path, section: str
) -> None:
    source = tmp_path / "java-decision.yaml"
    source.write_text(
        f"{section}:\n  - name: unsupported\n    clazz: example.Decision\n    type: java\n"
    )

    with pytest.raises(
        ValueError, match="type='java' is not supported for decision_model"
    ):
        build_agents(source)


def test_build_agents_from_single_agent_yaml() -> None:
    agents, shared_resources, shared_actions = build_agents(
        _FIXTURES / "single_agent.yaml"
    )
    assert list(agents) == ["incrementer"]
    agent = agents["incrementer"]
    assert isinstance(agent, Agent)
    assert "increment" in agent.actions
    events, func, config = agent.actions["increment"]
    assert events == [InputEvent.EVENT_TYPE]
    assert isinstance(func, PythonFunction)
    assert func.qualname == "increment"
    assert config is None
    assert shared_resources == {t: {} for t in shared_resources}
    assert shared_actions == {}


def test_loader_resolves_exact_event_aliases(tmp_path: Path) -> None:
    yaml_text = (
        "agents:\n"
        "  - name: a\n"
        "    actions:\n"
        "      - name: mixed\n"
        f"        function: {_TARGETS_MODULE}:increment\n"
        "        trigger_conditions:\n"
        "          - input\n"
        "          - \"attributes.kind == 'input'\"\n"
        "          - \"'input'\"\n"
    )
    path = tmp_path / "mixed_selectors.yaml"
    path.write_text(yaml_text)

    agents, _, _ = build_agents(path)

    trigger_conditions, _, _ = agents["a"].actions["mixed"]
    assert trigger_conditions == [
        InputEvent.EVENT_TYPE,
        "attributes.kind == 'input'",
        "'input'",
    ]


def test_action_config_keeps_keys_named_like_add_action_parameters(
    tmp_path: Path,
) -> None:
    action = (
        f"function: {_TARGETS_MODULE}:increment, trigger_conditions: [input], "
        "config: {self: s, name: n, trigger_conditions: t, func: f, other: o}"
    )
    path = tmp_path / "config_keys.yaml"
    path.write_text(
        "agents:\n"
        "  - name: a\n"
        "    actions:\n"
        f"      - {{name: inline, {action}}}\n"
        "      - shared\n"
        "actions:\n"
        f"  - {{name: shared, {action}}}\n"
    )
    env = _registration_env()

    load_yaml(env, path)

    actions = env._agents["a"].actions
    expected = {
        "self": "s",
        "name": "n",
        "trigger_conditions": "t",
        "func": "f",
        "other": "o",
    }
    assert actions["inline"][2] == expected
    assert actions["shared"][2] == expected


@pytest.mark.parametrize("language", ["python", "java"])
def test_descriptor_keeps_keys_named_like_constructor_parameters(
    tmp_path: Path, language: str
) -> None:
    path = tmp_path / "descriptor_keys.yaml"
    path.write_text(
        "chat_model_setups:\n"
        "  - name: custom\n"
        "    clazz: example.Custom\n"
        f"    type: {language}\n"
        "    language: en\n"
        "    arguments: {a: b}\n"
        "    target_module: m\n"
        "    target_clazz: c\n"
    )

    _, shared_resources, _ = build_agents(path)

    descriptor = shared_resources[ResourceType.CHAT_MODEL]["custom"]
    assert descriptor.language == language
    assert descriptor.arguments == {
        "language": "en",
        "arguments": {"a": "b"},
        "target_module": "m",
        "target_clazz": "c",
    }


@pytest.mark.parametrize("language", ["python", "java"])
def test_descriptor_reads_dates_and_base_60_integers_as_strings(
    tmp_path: Path, language: str
) -> None:
    class Connection(ResourceConfiguration):
        RESOURCE_NAME = "test_connection"
        API_VERSION = ResourceOption("api_version", str, required=True)
        RELEASED = ResourceOption("released", str)
        WINDOW = ResourceOption("window", str)

    path = tmp_path / "scalars.yaml"
    path.write_text(
        "chat_model_connections:\n"
        "  - name: custom\n"
        "    clazz: example.Custom\n"
        f"    type: {language}\n"
        "    api_version: 2024-02-01\n"
        "    released: 2024-02-01T10:00:00Z\n"
        "    window: 12:30\n"
        "    count: 0x1F\n"
        "    weight: 0.5\n"
        "    enabled: true\n"
    )

    _, shared_resources, _ = build_agents(path)

    arguments = shared_resources[ResourceType.CHAT_MODEL_CONNECTION]["custom"].arguments
    assert arguments == {
        "api_version": "2024-02-01",
        "released": "2024-02-01T10:00:00Z",
        "window": "12:30",
        "count": 31,
        "weight": 0.5,
        "enabled": True,
    }
    string_options = {
        key: arguments[key] for key in ("api_version", "released", "window")
    }
    connection = Connection.from_arguments(string_options)
    assert connection.get(Connection.API_VERSION) == "2024-02-01"


def test_build_agents_resolves_event_alias_and_clazz_alias() -> None:
    agents, _, _ = build_agents(_FIXTURES / "with_descriptors.yaml")
    agent = agents["chat_agent"]

    inc_events, _, _ = agent.actions["increment"]
    dec_events, _, _ = agent.actions["decrement"]
    assert inc_events == [InputEvent.EVENT_TYPE]
    assert dec_events == [ChatResponseEvent.EVENT_TYPE]

    conn = agent.resources[ResourceType.CHAT_MODEL_CONNECTION]["ollama_conn"]
    assert isinstance(conn, ResourceDescriptor)
    expected_module, _, expected_class = (
        ResourceName.ChatModel.OLLAMA_CONNECTION.rpartition(".")
    )
    assert conn.target_module == expected_module
    assert conn.target_clazz == expected_class
    assert conn.arguments == {
        "host": "http://localhost:11434",
        "timeout": 30,
    }


def test_litellm_router_descriptors_survive_serialization(tmp_path) -> None:
    path = tmp_path / "pool.yaml"
    path.write_text("""
agents:
  - name: assistant
    chat_model_connections:
      - name: pool
        clazz: litellm_router
        model_list:
          - model_name: primary
            litellm_params:
              model: openai/gpt-4o
    chat_model_setups:
      - name: chat
        clazz: litellm_router
        connection: pool
        model: primary
""")
    agents, _, _ = build_agents(path)
    resources = agents["assistant"].resources
    for kind, name in (
        (ResourceType.CHAT_MODEL_CONNECTION, "pool"),
        (ResourceType.CHAT_MODEL, "chat"),
    ):
        descriptor = resources[kind][name]
        restored = ResourceDescriptor.model_validate_json(descriptor.model_dump_json())
        module = import_module(restored.target_module)
        resource = getattr(module, restored.target_clazz)(**restored.arguments)
        assert resource.resource_type() == kind
        if name == "pool":
            assert resource.model_list[0]["litellm_params"]["model"] == "openai/gpt-4o"
        else:
            assert resource.connection == "pool"
            assert resource.model == "primary"


def test_build_agents_loads_tools_and_prompts() -> None:
    agents, _, _ = build_agents(_FIXTURES / "with_tools_and_prompts.yaml")
    agent = agents["tool_agent"]
    assert not agent.hook_bindings

    tool = agent.resources[ResourceType.TOOL]["notify"]
    assert isinstance(tool, FunctionTool)
    assert isinstance(tool.func, PythonFunction)
    assert tool.func.qualname == "notify"

    text_prompt = agent.resources[ResourceType.PROMPT]["text_prompt"]
    assert isinstance(text_prompt, LocalPrompt)
    assert text_prompt.template == "hello {name}"

    msg_prompt = agent.resources[ResourceType.PROMPT]["messages_prompt"]
    assert isinstance(msg_prompt, LocalPrompt)
    assert len(msg_prompt.template) == 2
    assert msg_prompt.template[0].role == MessageRole.SYSTEM
    assert msg_prompt.template[1].text == "{q}"


@pytest.mark.parametrize(
    "text_field", ["", "        text: null\n", '        text: ""\n']
)
def test_build_agents_preserves_prompt_messages_with_unset_text(
    tmp_path: Path, text_field: str
) -> None:
    path = tmp_path / "prompt.yaml"
    path.write_text(
        "agents:\n"
        "  - name: chat_agent\n"
        "    prompts:\n"
        "      - name: greeting\n"
        f"{text_field}"
        "        messages:\n"
        "          - {role: system, content: 'Hello {name}'}\n"
        "          - {role: user, content: '{question}'}\n"
    )
    agents, _, _ = build_agents(path)
    prompt = agents["chat_agent"].resources[ResourceType.PROMPT]["greeting"]
    messages = prompt.format_messages(
        variables={"name": "Alice", "question": "How are you?"}
    )
    assert [message.role for message in messages] == [
        MessageRole.SYSTEM,
        MessageRole.USER,
    ]
    assert [message.text for message in messages] == ["Hello Alice", "How are you?"]


def test_build_agents_loads_prompt_media_blocks(tmp_path: Path) -> None:
    path = tmp_path / "prompt.yaml"
    path.write_text(
        "agents:\n"
        "  - name: vision_agent\n"
        "    prompts:\n"
        "      - name: describe\n"
        "        messages:\n"
        "          - {role: system, content: 'You describe {kind}.'}\n"
        "          - role: user\n"
        "            content:\n"
        "              - {type: text, text: 'Describe {subject}.'}\n"
        "              - type: image\n"
        "                media_type: image/png\n"
        "                source: {type: base64, data: aGVsbG8=}\n"
    )
    agents, _, _ = build_agents(path)
    prompt = agents["vision_agent"].resources[ResourceType.PROMPT]["describe"]
    messages = prompt.format_messages(
        variables={"kind": "images", "subject": "the cat"}
    )

    assert messages[0].text == "You describe images."
    assert list(messages[1].blocks) == [
        TextBlock(text="Describe the cat."),
        ImageBlock.from_base64("image/png", "aGVsbG8="),
    ]


def test_build_agents_rejects_media_in_system_prompt_messages(tmp_path: Path) -> None:
    path = tmp_path / "prompt.yaml"
    path.write_text(
        "agents:\n"
        "  - name: vision_agent\n"
        "    prompts:\n"
        "      - name: describe\n"
        "        messages:\n"
        "          - role: system\n"
        "            content:\n"
        "              - type: image\n"
        "                media_type: image/png\n"
        "                source: {type: url, url: 'https://example.com/a.png'}\n"
    )
    with pytest.raises(ValueError, match="SYSTEM messages accept only text"):
        build_agents(path)


def test_build_agents_handles_shared_resources_and_actions() -> None:
    agents, shared_resources, shared_actions = build_agents(
        _FIXTURES / "with_shared.yaml"
    )

    # shared resources surfaced to caller
    assert "shared_conn" in shared_resources[ResourceType.CHAT_MODEL_CONNECTION]
    # shared actions stored as ActionSpec for cross-agent reference resolution
    assert "shared_inc" in shared_actions

    # both a1 and a2 own a copy of shared_inc after caller-side merge?
    # NO — build_agents only handles in-file. The merge happens in load_yaml.
    # Here we assert build_agents leaves string refs *unresolved* for the caller:
    a1 = agents["a1"]
    a2 = agents["a2"]
    assert "shared_inc" not in a1.actions  # not yet merged in
    assert "own_dec" in a1.actions
    assert "shared_inc" not in a2.actions


def test_load_yaml_registers_single_agent_on_env() -> None:
    env = _registration_env()
    load_yaml(env, _FIXTURES / "single_agent.yaml")
    assert "incrementer" in env._agents


def test_load_yaml_registers_multiple_agents() -> None:
    env = _registration_env()
    load_yaml(env, _FIXTURES / "multi_agent.yaml")
    assert set(env._agents.keys()) == {"a1", "a2"}


def test_load_yaml_merges_shared_action_into_agents() -> None:
    env = _registration_env()
    load_yaml(env, _FIXTURES / "with_shared.yaml")
    a1 = env._agents["a1"]
    a2 = env._agents["a2"]
    assert list(a1.actions) == ["shared_inc", "own_dec"]
    assert list(a2.actions) == ["shared_inc"]
    events_a1, func_a1, _ = a1.actions["shared_inc"]
    events_a2, func_a2, _ = a2.actions["shared_inc"]
    assert events_a1 == [InputEvent.EVENT_TYPE]
    assert events_a2 == [InputEvent.EVENT_TYPE]
    assert isinstance(func_a1, PythonFunction)
    assert func_a1.qualname == "increment"
    assert isinstance(func_a2, PythonFunction)
    assert func_a2.qualname == "increment"


def test_load_yaml_preserves_interleaved_action_order(tmp_path: Path) -> None:
    path = tmp_path / "interleaved.yaml"
    path.write_text(
        f"""agents:
  - name: counter
    actions:
      - name: first
        function: {_TARGETS_MODULE}:increment
        trigger_conditions: [input]
      - shared
      - name: last
        function: {_TARGETS_MODULE}:decrement
        trigger_conditions: [input]
actions:
  - name: shared
    function: {_TARGETS_MODULE}:Counter.bump
    trigger_conditions: [input]
"""
    )
    env = _registration_env()
    env.load_yaml(path)
    assert list(env._agents["counter"].actions) == ["first", "shared", "last"]


def test_load_yaml_rejects_duplicate_action_reference_before_registration(
    tmp_path: Path,
) -> None:
    path = tmp_path / "duplicate.yaml"
    path.write_text(
        f"""agents:
  - name: counter
    actions: [shared, shared]
actions:
  - name: shared
    function: {_TARGETS_MODULE}:increment
    trigger_conditions: [input]
"""
    )
    env = _registration_env()
    with pytest.raises(ValueError, match="Action shared already defined"):
        env.load_yaml(path)
    assert "counter" not in env._agents


def test_load_yaml_registers_shared_resources_on_env() -> None:
    env = _registration_env()
    load_yaml(env, _FIXTURES / "with_shared.yaml")
    assert "shared_conn" in env.resources[ResourceType.CHAT_MODEL_CONNECTION]


def test_load_yaml_registers_shared_hook_and_rejects_duplicates(tmp_path: Path) -> None:
    env = _registration_env()
    path = tmp_path / "hooks.yaml"
    hook = "  - {name: audit, type: python, function: 'example:audit'}\n"
    path.write_text("hooks:\n" + hook + hook)
    with pytest.raises(ValueError, match="Duplicate shared hook name 'audit'"):
        load_yaml(env, path)
    path.write_text("hooks:\n" + hook)
    load_yaml(env, path)
    assert set(env.resources[ResourceType.HOOK]) == {"audit"}
    with pytest.raises(ValueError, match="Duplicate shared hook 'audit'"):
        load_yaml(env, path)


def test_load_yaml_string_ref_to_missing_shared_action_errors(tmp_path: Path) -> None:
    env = _registration_env()
    bad = tmp_path / "bad_missing_shared_action.yaml"
    bad.write_text("agents:\n  - name: a\n    actions:\n      - undefined_action\n")
    with pytest.raises(ValueError, match="undefined_action"):
        load_yaml(env, bad)


def test_load_yaml_multi_call_merges() -> None:
    env = _registration_env()
    load_yaml(env, _FIXTURES / "multi_file_a.yaml")
    load_yaml(env, _FIXTURES / "multi_file_b.yaml")
    assert {"file_a_agent", "file_b_agent"} <= set(env._agents.keys())
    assert "conn_from_a" in env.resources[ResourceType.CHAT_MODEL_CONNECTION]
    assert "conn_from_b" in env.resources[ResourceType.CHAT_MODEL_CONNECTION]


def test_load_yaml_accepts_list_of_paths() -> None:
    env = _registration_env()
    load_yaml(env, [_FIXTURES / "multi_file_a.yaml", _FIXTURES / "multi_file_b.yaml"])
    assert {"file_a_agent", "file_b_agent"} <= set(env._agents.keys())


def test_load_yaml_duplicate_agent_across_calls_errors() -> None:
    env = _registration_env()
    load_yaml(env, _FIXTURES / "multi_file_a.yaml")
    with pytest.raises(ValueError, match="file_a_agent"):
        load_yaml(env, _FIXTURES / "multi_file_a.yaml")


def test_load_yaml_duplicate_shared_resource_within_file_errors(tmp_path) -> None:
    # In-file duplicate detection used to differ between ``build_agents``
    # (raise) and ``load_yaml`` (silent last-wins). Both entrypoints now
    # go through the same builder, so ``load_yaml`` rejects too.
    bad = tmp_path / "dup_in_file.yaml"
    bad.write_text(
        "agents:\n"
        "  - name: a\n"
        "chat_model_connections:\n"
        "  - name: conn\n"
        "    clazz: x.Y\n"
        "  - name: conn\n"
        "    clazz: x.Z\n"
    )
    env = _registration_env()
    with pytest.raises(ValueError, match="Duplicate shared resource name 'conn'"):
        load_yaml(env, bad)


def test_load_yaml_duplicate_shared_action_within_file_errors(tmp_path) -> None:
    bad = tmp_path / "dup_action_in_file.yaml"
    bad.write_text(
        "agents:\n"
        "  - name: a\n"
        "actions:\n"
        "  - name: shared\n"
        "    function: pkg:fn\n"
        "    trigger_conditions: [input]\n"
        "  - name: shared\n"
        "    function: pkg:fn\n"
        "    trigger_conditions: [input]\n"
    )
    env = _registration_env()
    with pytest.raises(ValueError, match="Duplicate shared action name 'shared'"):
        load_yaml(env, bad)


def test_load_yaml_duplicate_shared_resource_across_calls_errors(tmp_path) -> None:
    env = _registration_env()
    load_yaml(env, _FIXTURES / "multi_file_a.yaml")
    dup = tmp_path / "dup.yaml"
    dup.write_text(
        "agents:\n  - name: other\n"
        "chat_model_connections:\n"
        "  - name: conn_from_a\n"
        "    clazz: ollama\n"
    )
    with pytest.raises(ValueError, match="conn_from_a"):
        load_yaml(env, dup)


def test_build_agents_loads_skills_per_agent_and_shared() -> None:
    agents, shared_resources, _ = build_agents(_FIXTURES / "with_skills.yaml")
    agent = agents["skills_agent"]

    own = agent.resources[ResourceType.SKILLS]["agent_skills"]
    assert isinstance(own, Skills)
    assert own.sources == [
        SkillSourceSpec(scheme="local", params={"path": "./agent_skill_dir"})
    ]

    shared = shared_resources[ResourceType.SKILLS]["shared_skills"]
    assert isinstance(shared, Skills)
    assert shared.sources == [
        SkillSourceSpec(scheme="local", params={"path": "./shared_skill_dir"}),
        SkillSourceSpec(scheme="local", params={"path": "./more"}),
    ]


def test_build_skills_merges_all_schemes() -> None:
    spec = SkillsSpec.model_validate(
        {
            "name": "s",
            "paths": ["./a"],
            "urls": ["https://x/unpinned.zip"],
            "url_sources": [
                {
                    "url": "http://x/s.zip",
                    "sha256": "a" * 64,
                    "allow_insecure_http": True,
                }
            ],
            "classpath": ["com/example/s"],
            "package": [{"package": "my_pkg", "resource": "skills/"}],
        }
    )
    skills = _build_skills(spec)
    assert skills.sources == [
        SkillSourceSpec(scheme="local", params={"path": "./a"}),
        SkillSourceSpec(scheme="url", params={"url": "https://x/unpinned.zip"}),
        SkillSourceSpec(
            scheme="url",
            params={
                "url": "http://x/s.zip",
                "sha256": "a" * 64,
                "allow_insecure_http": "true",
            },
        ),
        SkillSourceSpec(scheme="classpath", params={"resource": "com/example/s"}),
        SkillSourceSpec(
            scheme="package", params={"package": "my_pkg", "resource": "skills/"}
        ),
    ]


@pytest.mark.parametrize(
    ("url", "sha256", "allow_insecure_http", "expected_params"),
    [
        ("https://x/secure.zip", None, False, {"url": "https://x/secure.zip"}),
        (
            "https://x/pinned.zip",
            "a" * 64,
            False,
            {"url": "https://x/pinned.zip", "sha256": "a" * 64},
        ),
        (
            "http://x/unsafe.zip",
            None,
            True,
            {"url": "http://x/unsafe.zip", "allow_insecure_http": "true"},
        ),
        (
            "http://x/unsafe-pinned.zip",
            "b" * 64,
            True,
            {
                "url": "http://x/unsafe-pinned.zip",
                "sha256": "b" * 64,
                "allow_insecure_http": "true",
            },
        ),
    ],
)
def test_build_skills_supports_all_url_source_security_options(
    url: str,
    sha256: str | None,
    allow_insecure_http: bool,
    expected_params: dict[str, str],
) -> None:
    spec = SkillsSpec.model_validate(
        {
            "name": "s",
            "url_sources": [
                {
                    "url": url,
                    "sha256": sha256,
                    "allow_insecure_http": allow_insecure_http,
                }
            ],
        }
    )

    assert _build_skills(spec).sources == [
        SkillSourceSpec(scheme="url", params=expected_params)
    ]


def test_build_agents_rejects_plain_http_skill_url_during_loading(
    tmp_path: Path,
) -> None:
    path = tmp_path / "plain_http_skill.yaml"
    path.write_text(
        "skills:\n  - name: invalid\n    urls: [http://example.com/skills.zip]\n"
    )

    with pytest.raises(ValueError, match="Plain HTTP skill URLs are disabled"):
        build_agents(path)


def test_build_agents_rejects_plain_http_structured_skill_url_during_loading(
    tmp_path: Path,
) -> None:
    path = tmp_path / "plain_http_structured_skill.yaml"
    path.write_text(
        "skills:\n"
        "  - name: invalid\n"
        "    url_sources:\n"
        "      - url: http://example.com/skills.zip\n"
    )

    with pytest.raises(ValueError, match="Plain HTTP skill URLs are disabled"):
        build_agents(path)


def test_build_agents_rejects_malformed_skill_digest_during_loading(
    tmp_path: Path,
) -> None:
    path = tmp_path / "malformed_skill_digest.yaml"
    path.write_text(
        "skills:\n"
        "  - name: invalid\n"
        "    url_sources:\n"
        "      - url: https://example.com/skills.zip\n"
        "        sha256: invalid\n"
    )

    with pytest.raises(ValueError, match="64 hexadecimal characters"):
        build_agents(path)


def test_load_yaml_registers_shared_skills_on_env() -> None:
    env = _registration_env()
    load_yaml(env, _FIXTURES / "with_skills.yaml")
    shared = env.resources[ResourceType.SKILLS]["shared_skills"]
    assert isinstance(shared, Skills)
    assert shared.sources == [
        SkillSourceSpec(scheme="local", params={"path": "./shared_skill_dir"}),
        SkillSourceSpec(scheme="local", params={"path": "./more"}),
    ]


def test_build_agents_supports_type_java(tmp_path: Path) -> None:
    yaml_text = (
        "agents:\n"
        "  - name: a\n"
        "    chat_model_connections:\n"
        "      - name: java_conn\n"
        "        type: java\n"
        "        clazz: ollama\n"
        "        host: http://localhost:11434\n"
        "        timeout: 120\n"
    )
    p = tmp_path / "java_resource.yaml"
    p.write_text(yaml_text)
    agents, _, _ = build_agents(p)
    agent = agents["a"]

    conn = agent.resources[ResourceType.CHAT_MODEL_CONNECTION]["java_conn"]
    assert conn.language == "java"
    assert conn.target_module == ""
    assert (
        conn.target_clazz
        == "org.apache.flink.agenticstreams.integrations.chatmodels.ollama.OllamaChatModelConnection"
    )
    assert "java_clazz" not in conn.arguments
    # other kwargs flow through
    assert conn.arguments["host"] == "http://localhost:11434"
    assert conn.arguments["timeout"] == 120


def test_build_agents_resolves_mcp_alias_at_both_scopes(tmp_path: Path) -> None:
    source = tmp_path / "mcp.yaml"
    source.write_text(
        """mcp_servers:
  - name: shared_mcp
    clazz: mcp
    endpoint: http://127.0.0.1:8000/mcp
agents:
  - name: a
    mcp_servers:
      - name: local_mcp
        clazz: mcp
        type: python
        endpoint: http://127.0.0.1:8001/mcp
"""
    )

    agents, shared_resources, _ = build_agents(source)

    for descriptor in [
        shared_resources[ResourceType.MCP_SERVER]["shared_mcp"],
        agents["a"].resources[ResourceType.MCP_SERVER]["local_mcp"],
    ]:
        # The loader resolves the alias directly to the built-in Python
        # implementation, because `type` already fixes the language.
        assert descriptor.language == "python"
        assert descriptor.target_module == "flink_agentic_streams.integrations.mcp.mcp"
        assert descriptor.target_clazz == "MCPServer"


@pytest.mark.parametrize(
    ("section", "resource_type", "alias"),
    [
        ("chat_model_connections", "chat_model_connection", "dashscope"),
        ("chat_model_connections", "chat_model_connection", "openai"),
        ("embedding_model_connections", "embedding_model_connection", "dashscope"),
        ("vector_stores", "vector_store", "chroma"),
    ],
)
def test_build_agents_rejects_python_only_aliases_for_java_declarations(
    tmp_path: Path, section: str, resource_type: str, alias: str
) -> None:
    source = tmp_path / "java-alias-from-python.yaml"
    source.write_text(f"{section}:\n  - name: x\n    type: java\n    clazz: {alias}\n")

    with pytest.raises(
        ValueError, match=f"Unknown Java alias '{alias}' for {resource_type}"
    ):
        build_agents(source)


@pytest.mark.parametrize(
    ("section", "resource_type", "alias"),
    [
        ("chat_model_connections", "chat_model_connection", "gemini"),
        ("embedding_model_connections", "embedding_model_connection", "bedrock"),
        ("vector_stores", "vector_store", "elasticsearch"),
    ],
)
def test_build_agents_rejects_java_only_aliases_for_python_declarations(
    tmp_path: Path, section: str, resource_type: str, alias: str
) -> None:
    source = tmp_path / "python-alias-from-java.yaml"
    source.write_text(f"{section}:\n  - name: x\n    clazz: {alias}\n")

    with pytest.raises(
        ValueError, match=f"Unknown Python alias '{alias}' for {resource_type}"
    ):
        build_agents(source)


@pytest.mark.parametrize(
    ("section", "resource_type"),
    [
        ("chat_model_connections", ResourceType.CHAT_MODEL_CONNECTION),
        ("embedding_model_connections", ResourceType.EMBEDDING_MODEL_CONNECTION),
        ("vector_stores", ResourceType.VECTOR_STORE),
    ],
)
def test_build_agents_accepts_custom_java_classes(
    tmp_path: Path, section: str, resource_type: ResourceType
) -> None:
    source = tmp_path / "custom-java-class.yaml"
    source.write_text(
        f"{section}:\n  - name: x\n    type: java\n"
        "    clazz: com.example.CustomJavaResource\n"
    )

    _, resources, _ = build_agents(source)
    descriptor = resources[resource_type]["x"]
    assert descriptor.target_clazz == "com.example.CustomJavaResource"


def test_build_agents_rejects_unknown_alias(
    tmp_path: Path,
) -> None:
    source = tmp_path / "java-unknown-alias.yaml"
    source.write_text(
        "chat_model_connections:\n  - name: x\n    clazz: ollmaa\n    type: java\n"
    )
    with pytest.raises(
        ValueError, match=r"Unknown Java alias 'ollmaa' for chat_model_connection"
    ):
        build_agents(source)


def test_build_agents_resolves_java_mcp_alias_at_both_scopes(tmp_path: Path) -> None:
    source = tmp_path / "mcp-java.yaml"
    source.write_text(
        """mcp_servers:
  - name: shared_mcp
    clazz: mcp
    type: java
    endpoint: http://127.0.0.1:8000/mcp
agents:
  - name: a
    mcp_servers:
      - name: local_mcp
        clazz: mcp
        type: java
        endpoint: http://127.0.0.1:8001/mcp
"""
    )

    agents, shared_resources, _ = build_agents(source)

    for descriptor in [
        shared_resources[ResourceType.MCP_SERVER]["shared_mcp"],
        agents["a"].resources[ResourceType.MCP_SERVER]["local_mcp"],
    ]:
        # The loader resolves the alias directly to the built-in Java
        # implementation, because `type` already fixes the language.
        assert descriptor.language == "java"
        assert descriptor.target_module == ""
        assert (
            descriptor.target_clazz
            == "org.apache.flink.agenticstreams.integrations.mcp.MCPServer"
        )


def test_build_agents_accepts_custom_java_mcp_class(tmp_path: Path) -> None:
    source = tmp_path / "custom-java-mcp.yaml"
    source.write_text(
        "agents:\n"
        "  - name: a\n"
        "    mcp_servers:\n"
        "      - name: custom_mcp\n"
        "        type: java\n"
        "        clazz: com.example.CustomMCPServer\n"
        "        endpoint: http://127.0.0.1:8000/mcp\n"
    )

    agents, _, _ = build_agents(source)
    descriptor = agents["a"].resources[ResourceType.MCP_SERVER]["custom_mcp"]
    assert descriptor.language == "java"
    assert descriptor.target_clazz == "com.example.CustomMCPServer"


def test_build_agents_rejects_unknown_java_alias_for_mcp(tmp_path: Path) -> None:
    source = tmp_path / "unknown-java-mcp.yaml"
    source.write_text(
        "agents:\n"
        "  - name: a\n"
        "    mcp_servers:\n"
        "      - name: x\n"
        "        type: java\n"
        "        clazz: anything\n"
    )
    with pytest.raises(
        ValueError, match=r"Unknown Java alias 'anything' for mcp_server"
    ):
        build_agents(source)


def test_clazz_alias_resolves_per_section(tmp_path: Path) -> None:
    yaml_text = (
        "agents:\n"
        "  - name: a\n"
        "    chat_model_connections:\n"
        "      - name: conn\n"
        "        clazz: ollama\n"
        "        host: http://x\n"
        "    chat_model_setups:\n"
        "      - name: setup\n"
        "        clazz: ollama\n"
        "        connection: conn\n"
        "    embedding_model_connections:\n"
        "      - name: e_conn\n"
        "        clazz: ollama\n"
        "        host: http://y\n"
    )
    p = tmp_path / "per_section.yaml"
    p.write_text(yaml_text)
    agents, _, _ = build_agents(p)
    agent = agents["a"]

    conn = agent.resources[ResourceType.CHAT_MODEL_CONNECTION]["conn"]
    setup = agent.resources[ResourceType.CHAT_MODEL]["setup"]
    e_conn = agent.resources[ResourceType.EMBEDDING_MODEL_CONNECTION]["e_conn"]
    assert conn.target_clazz == "OllamaChatModelConnection"
    assert setup.target_clazz == "OllamaChatModelSetup"
    assert e_conn.target_clazz == "OllamaEmbeddingModelConnection"


def test_resolve_function_builds_java_function_for_java_language() -> None:
    func = resolve_function(
        name="firstAction",
        function="com.example.MyAgent:firstAction",
        language="java",
        parameter_types=[
            "org.apache.flink.agenticstreams.api.Event",
            "org.apache.flink.agenticstreams.api.context.RunnerContext",
        ],
    )
    assert isinstance(func, JavaFunction)
    assert func.qualname == "com.example.MyAgent"
    assert func.method_name == "firstAction"
    assert func.parameter_types == [
        "org.apache.flink.agenticstreams.api.Event",
        "org.apache.flink.agenticstreams.api.context.RunnerContext",
    ]


def test_resolve_function_java_supports_inner_classes() -> None:
    func = resolve_function(
        name="m",
        function="com.example.Outer$Inner:m",
        language="java",
        parameter_types=[],
    )
    assert isinstance(func, JavaFunction)
    assert func.qualname == "com.example.Outer$Inner"
    assert func.method_name == "m"


def test_resolve_function_python_is_default_language() -> None:
    func1 = resolve_function(name="x", function=f"{_TARGETS_MODULE}:increment")
    func2 = resolve_function(
        name="x",
        function=f"{_TARGETS_MODULE}:increment",
        language="python",
    )
    assert isinstance(func1, PythonFunction)
    assert isinstance(func2, PythonFunction)
    assert func1.module == func2.module
    assert func1.qualname == func2.qualname


def test_build_agents_action_func_is_python_function() -> None:
    agents, _, _ = build_agents(_FIXTURES / "single_agent.yaml")
    agent = agents["incrementer"]
    events, func, _ = agent.actions["increment"]
    assert isinstance(func, PythonFunction)
    assert func.qualname == "increment"


def test_build_agents_builds_java_action(tmp_path: Path) -> None:
    yaml_text = (
        "agents:\n"
        "  - name: a\n"
        "    actions:\n"
        "      - name: a1\n"
        "        type: java\n"
        "        function: com.example.MyAgent:handle\n"
        "        trigger_conditions: [input]\n"
    )
    p = tmp_path / "java_action.yaml"
    p.write_text(yaml_text)
    agents, _, _ = build_agents(p)
    agent = agents["a"]
    _, func, _ = agent.actions["a1"]
    assert isinstance(func, JavaFunction)
    assert func.qualname == "com.example.MyAgent"
    assert func.method_name == "handle"
    assert func.parameter_types == [
        "org.apache.flink.agenticstreams.api.Event",
        "org.apache.flink.agenticstreams.api.context.RunnerContext",
    ]


def test_build_agents_rejects_java_tool_missing_parameter_types(
    tmp_path: Path,
) -> None:
    yaml_text = (
        "agents:\n"
        "  - name: a\n"
        "    tools:\n"
        "      - name: t1\n"
        "        type: java\n"
        "        function: com.example.Tools:add\n"
        "    actions:\n"
        "      - name: noop\n"
        f"        function: {_TARGETS_MODULE}:increment\n"
        "        trigger_conditions: [input]\n"
    )
    p = tmp_path / "java_tool_no_params.yaml"
    p.write_text(yaml_text)
    with pytest.raises(ValueError, match="parameter_types"):
        build_agents(p)


def test_build_agents_rejects_python_tool_with_parameter_types(
    tmp_path: Path,
) -> None:
    # Python tool signatures are reflected from the callable, so
    # parameter_types is Java-only and silently dropped otherwise.
    yaml_text = (
        "agents:\n"
        "  - name: a\n"
        "    tools:\n"
        "      - name: t1\n"
        "        type: python\n"
        f"        function: {_TARGETS_MODULE}:increment\n"
        "        parameter_types: [java.lang.Integer]\n"
        "    actions:\n"
        "      - name: noop\n"
        f"        function: {_TARGETS_MODULE}:increment\n"
        "        trigger_conditions: [input]\n"
    )
    p = tmp_path / "python_tool_params.yaml"
    p.write_text(yaml_text)
    with pytest.raises(ValueError, match="parameter_types"):
        build_agents(p)


def test_build_agents_builds_java_tool_descriptor(tmp_path: Path) -> None:
    """YAML parsing of a Java tool yields an api ``FunctionTool`` wrapping
    a ``JavaFunction`` descriptor — no JVM needed at parse time.

    Metadata extraction (via py4j on the plan side) is wired up later;
    see ``flink_agentic_streams.plan.tools.function_tool.FunctionTool.metadata``
    which currently raises ``NotImplementedError`` for Java tools.
    """
    yaml_text = (
        "agents:\n"
        "  - name: a\n"
        "    tools:\n"
        "      - name: add\n"
        "        type: java\n"
        "        function: com.example.Tools:add\n"
        "        parameter_types: [int, int]\n"
        "    actions:\n"
        "      - name: noop\n"
        f"        function: {_TARGETS_MODULE}:increment\n"
        "        trigger_conditions: [input]\n"
    )
    p = tmp_path / "java_tool.yaml"
    p.write_text(yaml_text)
    agents, _, _ = build_agents(p)
    agent = agents["a"]

    tool = agent.resources[ResourceType.TOOL]["add"]
    assert isinstance(tool, FunctionTool)
    assert isinstance(tool.func, JavaFunction)
    assert tool.func.qualname == "com.example.Tools"
    assert tool.func.method_name == "add"
    assert tool.func.parameter_types == ["int", "int"]


def test_build_agents_builds_tool_injected_args(tmp_path: Path) -> None:
    yaml_text = (
        "agents:\n"
        "  - name: a\n"
        "    tools:\n"
        "      - name: query_order\n"
        f"        function: {_TARGETS_MODULE}:query_order\n"
        "        injected_args:\n"
        "          tenant_id:\n"
        "            source: config\n"
        "            key: tenant.id\n"
        "    actions:\n"
        "      - name: noop\n"
        f"        function: {_TARGETS_MODULE}:increment\n"
        "        trigger_conditions: [input]\n"
    )
    p = tmp_path / "tool_injection.yaml"
    p.write_text(yaml_text)
    agents, _, _ = build_agents(p)
    agent = agents["a"]

    tool = agent.resources[ResourceType.TOOL]["query_order"]
    assert isinstance(tool, FunctionTool)
    assert tool.injected_args == {"tenant_id": InjectedArg.from_config("tenant.id")}


def test_build_agents_keeps_unknown_tool_injected_arg_for_plan_validation(
    tmp_path: Path,
) -> None:
    yaml_text = (
        "agents:\n"
        "  - name: a\n"
        "    tools:\n"
        "      - name: query_order\n"
        f"        function: {_TARGETS_MODULE}:query_order\n"
        "        injected_args:\n"
        "          tenent_id:\n"
        "            source: config\n"
        "            key: tenant.id\n"
        "    actions:\n"
        "      - name: noop\n"
        f"        function: {_TARGETS_MODULE}:increment\n"
        "        trigger_conditions: [input]\n"
    )
    p = tmp_path / "bad_tool_injection.yaml"
    p.write_text(yaml_text)

    agents, _, _ = build_agents(p)
    agent = agents["a"]

    tool = agent.resources[ResourceType.TOOL]["query_order"]
    assert isinstance(tool, FunctionTool)
    assert tool.injected_args == {"tenent_id": InjectedArg.from_config("tenant.id")}


def test_model_router_declarations_keep_descriptor_arguments(tmp_path: Path) -> None:
    source = tmp_path / "routers.yaml"
    source.write_text(
        "model_routers:\n"
        "  - name: shared_router\n"
        "    clazz: router\n"
        "    candidates: [small, big]\n"
        "    strategy_type: rule_based\n"
        "    strategy_args:\n"
        "      rules:\n"
        "        big: sql\n"
        "    default_model: small\n"
        "agents:\n"
        "  - name: routed\n"
        "    model_routers:\n"
        "      - name: local_router\n"
        "        clazz: MODEL_ROUTER_PLACEHOLDER\n"
        "        candidates: [small, big]\n"
        "        candidate_descriptions:\n"
        "          small: cheap model\n"
        "          big: code model\n"
        "        strategy_type: rule_based\n"
        "        strategy_args:\n"
        "          rules:\n"
        "            big: code\n"
        "        default_model: small\n"
        "        fallback: true\n"
    )
    agents, shared, _ = build_agents(source)

    shared_router = shared[ResourceType.MODEL_ROUTER]["shared_router"]
    local_router = agents["routed"].resources[ResourceType.MODEL_ROUTER]["local_router"]
    assert shared_router.language == local_router.language == "python"
    for descriptor in (shared_router, local_router):
        assert descriptor.target_module == ""
        assert descriptor.target_clazz == ResourceName.ModelRouter.MODEL_ROUTER
    assert shared_router.arguments == {
        "candidates": ["small", "big"],
        "strategy_type": "rule_based",
        "strategy_args": {"rules": {"big": "sql"}},
        "default_model": "small",
    }
    assert local_router.arguments == {
        "candidates": ["small", "big"],
        "candidate_descriptions": {"small": "cheap model", "big": "code model"},
        "strategy_type": "rule_based",
        "strategy_args": {"rules": {"big": "code"}},
        "default_model": "small",
        "fallback": True,
    }


def test_load_yaml_registers_shared_model_router(tmp_path: Path) -> None:
    env = _registration_env()
    source = tmp_path / "shared.yaml"
    source.write_text(
        "model_routers:\n"
        "  - name: shared_router\n"
        "    clazz: router\n"
        "    candidates: [small]\n"
        "    strategy_type: rule_based\n"
        "agents:\n"
        "  - name: routed\n"
    )
    load_yaml(env, source)
    assert "shared_router" in env.resources[ResourceType.MODEL_ROUTER]
    assert "routed" in env._agents


def test_model_router_yaml_rejects_java_implementations(tmp_path: Path) -> None:
    source = tmp_path / "java-router.yaml"
    source.write_text(
        "model_routers:\n"
        "  - name: router\n"
        "    clazz: org.apache.flink.agenticstreams.plan.routing.ModelRouter\n"
        "    type: java\n"
        "    candidates: [small]\n"
        "    strategy_type: rule_based\n"
    )
    with pytest.raises(
        ValueError, match="type='java' is not supported for model_router"
    ):
        build_agents(source)


def test_model_router_name_collision_matches_programmatic_registration(
    tmp_path: Path,
) -> None:
    source = tmp_path / "collision.yaml"
    source.write_text(
        "agents:\n"
        "  - name: routed\n"
        "    chat_model_setups:\n"
        "      - name: same\n"
        "        clazz: ollama\n"
        "    model_routers:\n"
        "      - name: same\n"
        "        clazz: router\n"
        "        candidates: [small]\n"
        "        strategy_type: rule_based\n"
    )
    with pytest.raises(
        ValueError, match="both a chat model and a model router"
    ) as yaml_error:
        build_agents(source)

    agent = Agent()
    agent.add_resource(
        "same", ResourceType.CHAT_MODEL, ResourceDescriptor(clazz="some.Setup")
    )
    with pytest.raises(
        ValueError, match="both a chat model and a model router"
    ) as programmatic:
        agent.add_resource(
            "same",
            ResourceType.MODEL_ROUTER,
            ResourceDescriptor(
                clazz="flink_agentic_streams.api.chat_models.routing.ModelRouter"
            ),
        )
    assert str(yaml_error.value) == str(programmatic.value)


def test_media_model_connections_support_agent_and_shared_resources() -> None:
    agents, shared, _ = build_agents(_FIXTURES / "with_media_model_connections.yaml")
    own = agents["media_agent"].resources[ResourceType.MEDIA_MODEL_CONNECTION][
        "own_media"
    ]
    shared_connection = shared[ResourceType.MEDIA_MODEL_CONNECTION]["shared_media"]
    for descriptor in (own, shared_connection):
        assert isinstance(descriptor, ResourceDescriptor)
        assert descriptor.target_module == (
            "flink_agentic_streams.integrations.media_models.dashscope_media_model"
        )
        assert descriptor.target_clazz == "DashScopeMediaModelConnection"
        assert descriptor.arguments == {"timeout": 12}


def test_media_model_setups_support_agent_and_shared_resources(
    tmp_path: Path,
) -> None:
    source = tmp_path / "media_setups.yaml"
    source.write_text(
        "media_model_connections:\n"
        "  - name: shared_media\n"
        "    clazz: dashscope\n"
        "media_model_setups:\n"
        "  - name: shared_narrator\n"
        "    clazz: dashscope_tts\n"
        "    connection: shared_media\n"
        "    model: cosyvoice-v3-plus\n"
        "    voice: longanyang\n"
        "agents:\n"
        "  - name: media_agent\n"
        "    media_model_setups:\n"
        "      - name: poster_image\n"
        "        clazz: dashscope_image\n"
        "        connection: shared_media\n"
        "        model: qwen-image-3.0\n"
        '        size: "512*512"\n'
    )
    agents, shared, _ = build_agents(source)
    narrator = shared[ResourceType.MEDIA_MODEL]["shared_narrator"]
    poster = agents["media_agent"].resources[ResourceType.MEDIA_MODEL]["poster_image"]
    assert narrator.target_clazz == "DashScopeSpeechSynthesisModelSetup"
    assert narrator.arguments == {
        "connection": "shared_media",
        "model": "cosyvoice-v3-plus",
        "voice": "longanyang",
    }
    assert poster.target_clazz == "DashScopeImageGenerationModelSetup"
    assert poster.arguments == {
        "connection": "shared_media",
        "model": "qwen-image-3.0",
        "size": "512*512",
    }


@pytest.mark.parametrize(
    ("section", "expected_resource_type"),
    [
        ("media_model_connections", "media_model_connection"),
        ("media_model_setups", "media_model"),
        ("rerank_model_connections", "rerank_model_connection"),
        ("rerank_model_setups", "rerank_model"),
    ],
)
def test_media_and_rerank_yaml_reject_java_implementations(
    tmp_path: Path, section: str, expected_resource_type: str
) -> None:
    source = tmp_path / f"java_{section}.yaml"
    source.write_text(
        f"{section}:\n"
        "  - name: unsupported\n"
        "    clazz: example.Unsupported\n"
        "    type: java\n"
    )
    with pytest.raises(
        ValueError,
        match=f"type='java' is not supported for {expected_resource_type}$",
    ):
        build_agents(source)


def test_rerank_models_support_agent_and_shared_resources() -> None:
    agents, shared, _ = build_agents(_FIXTURES / "with_rerank_models.yaml")
    for resources, scope in [
        (agents["rerank_agent"].resources, "own"),
        (shared, "shared"),
    ]:
        connection = resources[ResourceType.RERANK_MODEL_CONNECTION][
            f"{scope}_connection"
        ]
        setup = resources[ResourceType.RERANK_MODEL][f"{scope}_ranker"]
        assert connection.target_clazz == "DashScopeRerankModelConnection"
        assert connection.arguments == {"timeout": 12}
        assert setup.target_clazz == "DashScopeRerankModelSetup"
        assert setup.arguments == {
            "connection": f"{scope}_connection",
            "model": "qwen3-rerank",
        }


def test_load_yaml_chat_model_clashing_with_registered_router_registers_nothing(
    tmp_path: Path,
) -> None:
    env = _registration_env()
    router = ResourceDescriptor(
        clazz="flink_agentic_streams.api.chat_models.routing.ModelRouter"
    )
    env.add_resource("router", ResourceType.MODEL_ROUTER, router)
    candidate = tmp_path / "candidate.yaml"
    candidate.write_text(
        "chat_model_setups:\n"
        "  - name: fresh\n"
        "    clazz: ollama\n"
        "  - name: router\n"
        "    clazz: ollama\n"
    )

    with pytest.raises(ValueError, match="both a chat model and a model router"):
        load_yaml(env, candidate)

    assert env.resources[ResourceType.CHAT_MODEL] == {}
    assert env.resources[ResourceType.MODEL_ROUTER] == {"router": router}


def test_load_yaml_router_clashing_with_registered_chat_model_registers_nothing(
    tmp_path: Path,
) -> None:
    env = _registration_env()
    env.add_resource(
        "assistant", ResourceType.CHAT_MODEL, ResourceDescriptor(clazz="some.Setup")
    )
    candidate = tmp_path / "candidate.yaml"

    def write_candidate(router_name: str) -> None:
        candidate.write_text(
            "prompts:\n"
            "  - name: fresh\n"
            "    text: hello\n"
            "model_routers:\n"
            f"  - name: {router_name}\n"
            "    clazz: router\n"
            "    candidates: [small]\n"
            "    strategy_type: rule_based\n"
        )

    write_candidate("assistant")
    with pytest.raises(ValueError, match="both a chat model and a model router"):
        load_yaml(env, candidate)

    # Prompts are committed before model routers, so a clash found only at
    # commit time would leave ``fresh`` behind and block the retry below.
    assert env.resources[ResourceType.PROMPT] == {}
    assert env.resources[ResourceType.MODEL_ROUTER] == {}

    write_candidate("picker")
    load_yaml(env, candidate)

    assert set(env.resources[ResourceType.PROMPT]) == {"fresh"}
    assert set(env.resources[ResourceType.MODEL_ROUTER]) == {"picker"}


def test_load_yaml_chat_model_and_router_clashing_within_file_registers_nothing(
    tmp_path: Path,
) -> None:
    env = _registration_env()
    candidate = tmp_path / "candidate.yaml"
    candidate.write_text(
        "chat_model_setups:\n"
        "  - name: same\n"
        "    clazz: ollama\n"
        "model_routers:\n"
        "  - name: same\n"
        "    clazz: router\n"
        "    candidates: [small]\n"
        "    strategy_type: rule_based\n"
    )

    with pytest.raises(ValueError, match="both a chat model and a model router"):
        load_yaml(env, candidate)

    assert env.resources[ResourceType.CHAT_MODEL] == {}
    assert env.resources[ResourceType.MODEL_ROUTER] == {}
