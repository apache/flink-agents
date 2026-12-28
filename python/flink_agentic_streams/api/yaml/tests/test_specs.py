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
import hashlib
import json
from pathlib import Path

import jsonschema
import pytest
import yaml
from pydantic import ValidationError

from flink_agentic_streams.api.chat_message import ImageBlock, TextBlock
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.tools import InjectedArg
from flink_agentic_streams.api.yaml.loader import build_agents
from flink_agentic_streams.api.yaml.specs import (
    ActionSpec,
    AgentSpec,
    DescriptorSpec,
    HookBindingSpec,
    MessageRole,
    PromptMessage,
    PromptSpec,
    SkillsSpec,
    ToolSpec,
    UrlSkillSpec,
    YamlAgentsDocument,
    export,
)


@pytest.fixture(scope="module")
def schema_validator() -> jsonschema.Draft202012Validator:
    return jsonschema.Draft202012Validator(json.loads(export()))


def test_agent_accepts_existing_tool_spec() -> None:
    tool = ToolSpec(name="search", function="example:search")
    assert AgentSpec(name="agent", tools=[tool]).tools == [tool]


@pytest.mark.parametrize("names", [[3], [True], [None], [" "]])
def test_invalid_tool_hook_names(names: list) -> None:
    for field in ("pre_hooks", "post_hooks"):
        with pytest.raises(ValidationError, match=field):
            ToolSpec.model_validate(
                {"name": "search", "function": "pkg:search", field: names}
            )


@pytest.mark.parametrize("field", ["pre_hooks", "post_hooks"])
@pytest.mark.parametrize(
    ("section", "resource"),
    [
        ("tools", {"name": "search", "function": "pkg:search"}),
        ("chat_model_setups", {"name": "model", "clazz": "ollama"}),
    ],
)
def test_hook_bindings_are_agent_scoped(
    field: str,
    section: str,
    resource: dict,
    schema_validator: jsonschema.Draft202012Validator,
) -> None:
    declaration = {section: [{**resource, field: ["audit"]}]}
    with pytest.raises(ValidationError, match="Top-level .* cannot bind hooks"):
        YamlAgentsDocument.model_validate(declaration)
    with pytest.raises(jsonschema.ValidationError):
        schema_validator.validate(declaration)

    document = {"agents": [{"name": "agent", **declaration}]}
    schema_validator.validate(document)
    agent = YamlAgentsDocument.model_validate(document).agents[0]
    assert getattr(getattr(agent, section)[0], field) == ["audit"]


def test_descriptor_spec_requires_name_and_clazz() -> None:
    with pytest.raises(ValidationError):
        DescriptorSpec.model_validate({"clazz": "x.Y"})
    with pytest.raises(ValidationError):
        DescriptorSpec.model_validate({"name": "n"})


def test_descriptor_spec_passes_extras_through() -> None:
    spec = DescriptorSpec.model_validate(
        {"name": "n", "clazz": "x.Y", "base_url": "http://x", "timeout": 5}
    )
    assert spec.name == "n"
    assert spec.clazz == "x.Y"
    assert spec.model_extra == {"base_url": "http://x", "timeout": 5}


def test_descriptor_spec_type_defaults_to_none() -> None:
    spec = DescriptorSpec.model_validate({"name": "n", "clazz": "x.Y"})
    assert spec.type is None


def test_descriptor_spec_accepts_python_and_java() -> None:
    py = DescriptorSpec.model_validate({"name": "n", "clazz": "x.Y", "type": "python"})
    java = DescriptorSpec.model_validate({"name": "n", "clazz": "x.Y", "type": "java"})
    assert py.type == "python"
    assert java.type == "java"


def test_descriptor_spec_rejects_unknown_type() -> None:
    with pytest.raises(ValidationError):
        DescriptorSpec.model_validate({"name": "n", "clazz": "x.Y", "type": "go"})


def test_tool_spec_rejects_list_injected_args() -> None:
    with pytest.raises(TypeError, match="'injected_args' must be a dict"):
        ToolSpec.model_validate(
            {"name": "t", "function": "pkg:fn", "injected_args": ["tenant_id"]}
        )


def test_tool_spec_rejects_string_injected_arg_spec() -> None:
    with pytest.raises(TypeError, match="Unsupported injected arg spec"):
        ToolSpec.model_validate(
            {
                "name": "t",
                "function": "pkg:fn",
                "injected_args": {"tenant_id": "tenant.id"},
            }
        )


def test_tool_spec_accepts_declarative_injected_args() -> None:
    spec = ToolSpec.model_validate(
        {
            "name": "t",
            "function": "pkg:fn",
            "injected_args": {"tenant_id": {"source": "config", "key": "tenant.id"}},
        }
    )
    assert spec.injected_args == {
        "tenant_id": InjectedArg.from_config("tenant.id"),
    }


def test_tool_spec_defaults_injected_arg_source_to_sensory_memory() -> None:
    spec = ToolSpec.model_validate(
        {
            "name": "t",
            "function": "pkg:fn",
            "injected_args": {"tenant_id": {"key": "request.tenant_id"}},
        }
    )
    assert spec.injected_args == {
        "tenant_id": InjectedArg.from_sensory_memory("request.tenant_id"),
    }


def test_message_role_values() -> None:
    assert MessageRole.SYSTEM.value == "system"
    assert MessageRole.USER.value == "user"
    assert MessageRole.ASSISTANT.value == "assistant"
    assert MessageRole.TOOL.value == "tool"


def test_prompt_message_defaults_to_user() -> None:
    msg = PromptMessage.model_validate({"content": "hi"})
    assert msg.role == MessageRole.USER
    assert msg.content == "hi"


def test_prompt_spec_with_text() -> None:
    spec = PromptSpec.model_validate({"name": "p1", "text": "hello {x}"})
    assert spec.text == "hello {x}"
    assert spec.messages is None


def test_prompt_spec_with_messages() -> None:
    spec = PromptSpec.model_validate(
        {
            "name": "p1",
            "messages": [
                {"role": "system", "content": "be nice"},
                {"role": "user", "content": "{input}"},
            ],
        }
    )
    assert spec.messages is not None
    assert spec.messages[0].role == MessageRole.SYSTEM
    assert spec.text is None


def test_prompt_message_with_content_blocks() -> None:
    msg = PromptMessage.model_validate(
        yaml.safe_load(
            "content:\n"
            "  - {type: text, text: 'Describe {subject}.'}\n"
            "  - type: image\n"
            "    media_type: image/png\n"
            "    source: {type: url, url: 'https://example.com/cat.png'}\n"
        )
    )
    assert msg.content == [
        TextBlock(text="Describe {subject}."),
        ImageBlock.from_url("image/png", "https://example.com/cat.png"),
    ]


@pytest.mark.parametrize(
    "content",
    [
        [],
        [{"type": "reasoning", "text": "thinking"}],
        [{"type": "image", "media_type": "image/png"}],
        {"text": "hi"},
        None,
    ],
)
def test_prompt_message_rejects_invalid_content(content: object) -> None:
    with pytest.raises(ValidationError):
        PromptMessage.model_validate({"content": content})


def _document_with_content(content: object) -> dict:
    return {
        "prompts": [{"name": "p1", "messages": [{"content": content}]}],
    }


_IMAGE_URL = {"type": "url", "url": "https://example.com/cat.png"}


def test_schema_accepts_content_blocks_with_discriminators(
    schema_validator: jsonschema.Draft202012Validator,
) -> None:
    content = [
        {"type": "text", "text": "hi"},
        {"type": "image", "media_type": "image/png", "source": _IMAGE_URL},
    ]
    schema_validator.validate(_document_with_content(content))


@pytest.mark.parametrize(
    "content",
    [
        [{"text": "hi"}],
        [{"media_type": "image/png", "source": _IMAGE_URL}],
        [
            {
                "type": "image",
                "media_type": "image/png",
                "source": {"url": "https://example.com/cat.png"},
            }
        ],
        [
            {
                "type": "document",
                "media_type": "application/pdf",
                "source": {"data": "aGk="},
            }
        ],
    ],
)
def test_schema_rejects_missing_block_or_source_type(
    content: object, schema_validator: jsonschema.Draft202012Validator
) -> None:
    with pytest.raises(jsonschema.ValidationError):
        schema_validator.validate(_document_with_content(content))


def test_prompt_spec_requires_text_xor_messages() -> None:
    with pytest.raises(ValidationError):
        PromptSpec.model_validate({"name": "p1"})
    with pytest.raises(ValidationError):
        PromptSpec.model_validate(
            {"name": "p1", "text": "x", "messages": [{"content": "y"}]}
        )


def test_prompt_spec_rejects_empty_text_or_messages() -> None:
    # ``text: ""`` and ``messages: []`` used to slip past the "exactly one"
    # check because the prior implementation tested ``is None`` rather than
    # truthiness. Either alone, or together, must now be rejected so an
    # empty prompt cannot be built silently.
    with pytest.raises(ValidationError):
        PromptSpec.model_validate({"name": "p1", "messages": []})
    with pytest.raises(ValidationError):
        PromptSpec.model_validate({"name": "p1", "text": ""})
    with pytest.raises(ValidationError):
        PromptSpec.model_validate({"name": "p1", "text": "", "messages": []})


def test_tool_spec_with_function() -> None:
    spec = ToolSpec.model_validate({"name": "t1", "function": "m.f"})
    assert spec.function == "m.f"


def test_tool_spec_forbids_extras() -> None:
    with pytest.raises(ValidationError):
        ToolSpec.model_validate({"name": "t1", "function": "pkg:fn", "unknown": 1})


def test_action_spec_requires_trigger_conditions() -> None:
    with pytest.raises(ValidationError):
        ActionSpec.model_validate({"name": "a1", "function": "pkg:fn"})


def test_action_spec_rejects_empty_trigger_conditions() -> None:
    # An empty ``trigger_conditions: []`` would silently register a dead
    # action that never fires. The minimum-length constraint forces the
    # mistake to surface at YAML validation time.
    with pytest.raises(ValidationError):
        ActionSpec.model_validate(
            {"name": "a1", "function": "pkg:fn", "trigger_conditions": []}
        )


def test_action_spec_rejects_blank_trigger_conditions() -> None:
    with pytest.raises(ValidationError):
        ActionSpec.model_validate(
            {"name": "a1", "function": "pkg:fn", "trigger_conditions": [" "]}
        )


def test_action_spec_defers_cel_validation() -> None:
    raw_entries = ["input", " attributes.ready == true ", "type =="]
    spec = ActionSpec.model_validate(
        {"name": "a1", "function": "pkg:fn", "trigger_conditions": raw_entries}
    )
    assert spec.trigger_conditions == raw_entries


def test_action_spec_rejects_non_string_trigger_condition() -> None:
    with pytest.raises(ValidationError):
        ActionSpec.model_validate(
            {"name": "a1", "function": "pkg:fn", "trigger_conditions": ["input", 42]}
        )


def test_action_spec_defaults() -> None:
    spec = ActionSpec.model_validate(
        {"name": "a1", "function": "pkg:fn", "trigger_conditions": ["input"]}
    )
    assert spec.trigger_conditions == ["input"]
    assert spec.config is None


def test_action_spec_with_config() -> None:
    spec = ActionSpec.model_validate(
        {
            "name": "a1",
            "function": "pkg:fn",
            "trigger_conditions": ["input"],
            "config": {"k": 1},
        }
    )
    assert spec.config == {"k": 1}


def test_action_spec_accepts_type() -> None:
    spec = ActionSpec.model_validate(
        {
            "name": "a1",
            "function": "pkg:fn",
            "trigger_conditions": ["input"],
            "type": "java",
        }
    )
    assert spec.type == "java"


def test_action_spec_type_defaults_to_none() -> None:
    spec = ActionSpec.model_validate(
        {"name": "a1", "function": "pkg:fn", "trigger_conditions": ["input"]}
    )
    assert spec.type is None


def test_action_spec_rejects_unknown_type() -> None:
    with pytest.raises(ValidationError):
        ActionSpec.model_validate(
            {
                "name": "a1",
                "function": "pkg:fn",
                "trigger_conditions": ["input"],
                "type": "rust",
            }
        )


def test_tool_spec_accepts_type() -> None:
    spec = ToolSpec.model_validate({"name": "t1", "function": "pkg:fn", "type": "java"})
    assert spec.type == "java"


def test_tool_spec_type_defaults_to_none() -> None:
    spec = ToolSpec.model_validate({"name": "t1", "function": "pkg:fn"})
    assert spec.type is None


def test_agent_spec_requires_name() -> None:
    with pytest.raises(ValidationError):
        AgentSpec.model_validate({})


def test_agent_spec_minimal() -> None:
    spec = AgentSpec.model_validate({"name": "a"})
    assert spec.name == "a"
    assert spec.description is None
    assert spec.actions == []
    assert spec.prompts == []
    assert spec.tools == []
    assert spec.chat_model_connections == []


def test_agent_spec_action_can_be_string_reference() -> None:
    spec = AgentSpec.model_validate(
        {
            "name": "a",
            "actions": [
                "shared_action1",
                {"name": "x", "function": "pkg:fn", "trigger_conditions": ["input"]},
            ],
        }
    )
    assert spec.actions[0] == "shared_action1"
    assert isinstance(spec.actions[1], ActionSpec)


def test_yaml_document_allows_infra_only_file() -> None:
    doc = YamlAgentsDocument.model_validate(
        {"chat_model_connections": [{"name": "x", "clazz": "ollama"}]}
    )
    assert doc.agents == []
    assert doc.chat_model_connections[0].name == "x"


def test_yaml_document_minimal() -> None:
    doc = YamlAgentsDocument.model_validate({"agents": [{"name": "a"}]})
    assert len(doc.agents) == 1
    assert doc.agents[0].name == "a"
    assert doc.chat_model_connections == []
    assert doc.actions == []


def test_yaml_document_with_shared_resources_and_actions() -> None:
    doc = YamlAgentsDocument.model_validate(
        {
            "agents": [{"name": "a"}],
            "chat_model_connections": [{"name": "c", "clazz": "x.Y"}],
            "actions": [
                {
                    "name": "shared",
                    "function": "pkg:fn",
                    "trigger_conditions": ["input"],
                }
            ],
        }
    )
    assert doc.chat_model_connections[0].name == "c"
    assert isinstance(doc.actions[0], ActionSpec)
    assert doc.actions[0].name == "shared"


def test_skills_spec_requires_at_least_one_source() -> None:
    with pytest.raises(ValidationError):
        SkillsSpec.model_validate({"name": "s"})


def test_skills_spec_with_paths() -> None:
    spec = SkillsSpec.model_validate({"name": "s", "paths": ["./a", "./b"]})
    assert spec.paths == ["./a", "./b"]
    assert spec.urls == []
    assert spec.package == []


def test_skills_spec_with_urls_classpath_package() -> None:
    spec = SkillsSpec.model_validate(
        {
            "name": "s",
            "urls": ["https://x/unpinned.zip"],
            "url_sources": [{"url": "https://x/s.zip", "sha256": "a" * 64}],
            "classpath": ["com/example/s"],
            "package": [{"package": "my_pkg", "resource": "skills/"}],
        }
    )
    assert spec.paths == []
    assert spec.urls == ["https://x/unpinned.zip"]
    assert len(spec.url_sources) == 1
    assert spec.url_sources[0].url == "https://x/s.zip"
    assert spec.url_sources[0].sha256 == "a" * 64
    assert spec.classpath == ["com/example/s"]
    assert len(spec.package) == 1
    assert spec.package[0].package == "my_pkg"
    assert spec.package[0].resource == "skills/"


def test_url_skill_spec_rejects_null_allow_insecure_http() -> None:
    with pytest.raises(ValidationError):
        UrlSkillSpec.model_validate(
            {"url": "https://x/skills.zip", "allow_insecure_http": None}
        )


@pytest.mark.parametrize("value", ["true", "yes", 1, 0])
def test_url_skill_spec_rejects_non_boolean_allow_insecure_http(value: object) -> None:
    with pytest.raises(ValidationError):
        UrlSkillSpec.model_validate(
            {"url": "https://x/skills.zip", "allow_insecure_http": value}
        )


@pytest.mark.parametrize(
    "field", ["paths", "urls", "url_sources", "classpath", "package"]
)
def test_skills_spec_rejects_null_source_lists(field: str) -> None:
    values: dict[str, object] = {"name": "s", "paths": ["./a"], field: None}
    if field == "paths":
        values["urls"] = ["https://example.com/skills.zip"]
    with pytest.raises(ValidationError, match=field):
        SkillsSpec.model_validate(values)


def test_skills_spec_forbids_extras() -> None:
    with pytest.raises(ValidationError):
        SkillsSpec.model_validate({"name": "s", "paths": ["./a"], "extra": 1})


def test_agent_spec_has_skills_field() -> None:
    spec = AgentSpec.model_validate({"name": "a"})
    assert spec.skills == []


def test_yaml_document_has_skills_field() -> None:
    doc = YamlAgentsDocument.model_validate({"agents": [{"name": "a"}]})
    assert doc.skills == []


def test_yaml_document_and_agent_reject_events() -> None:
    # ``events:`` declarations used to be accepted silently and dropped by
    # the loader, at both the document level and the agent level. Both
    # levels now forbid the key outright so the mistake surfaces at
    # validation time.
    with pytest.raises(ValidationError):
        YamlAgentsDocument.model_validate(
            {"agents": [{"name": "a"}], "events": [{"name": "evt"}]}
        )
    with pytest.raises(ValidationError):
        AgentSpec.model_validate({"name": "a", "events": [{"name": "evt"}]})


_REPO_ROOT = Path(__file__).parents[5]
_SCHEMA_FILE = _REPO_ROOT / "docs" / "yaml-schema.json"
_SKILL_SCHEMA_FILE = (
    _REPO_ROOT
    / "dev"
    / "agent-skills"
    / "flink-agents-dev"
    / "assets"
    / "yaml-schema.json"
)
_SKILL_CONTRACTS_FILE = _SKILL_SCHEMA_FILE.with_name("yaml-contracts.yaml")


def test_action_spec_rejects_parameter_types() -> None:
    # Action signatures are fixed; parameter_types is not exposed.
    import pytest

    with pytest.raises(ValueError, match="parameter_types"):
        ActionSpec.model_validate(
            {
                "name": "a1",
                "function": "pkg:fn",
                "trigger_conditions": ["input"],
                "type": "java",
                "parameter_types": ["x.Y"],
            }
        )


@pytest.mark.parametrize(
    ("fields", "valid"),
    [
        ({}, True),
        ({"type": "java"}, True),
        ({"type": "java", "parameter_types": None}, True),
        ({"type": "python", "parameter_types": None}, True),
        ({"type": "java", "parameter_types": ["pkg.Context"]}, True),
        ({"type": "java", "parameter_types": []}, False),
        ({"type": "java", "parameter_types": ["pkg.A", "pkg.B"]}, False),
        ({"type": "python", "parameter_types": ["pkg.Context"]}, False),
        ({"parameter_types": ["pkg.Context"]}, False),
    ],
)
def test_hook_parameter_types_schema(
    fields: dict, valid: bool, schema_validator: jsonschema.Draft202012Validator
) -> None:
    document = {"hooks": [{"name": "check", "function": "pkg:check", **fields}]}
    assert schema_validator.is_valid(document) == valid


@pytest.mark.parametrize(
    "target",
    [
        {},
        {"tools": []},
        {"tools": "search"},
        {"tools": [" "]},
        {"mcp_tools": {"server": ""}},
        {"mcp_tools": {"server": "git", "pattern": None}},
        {"mcp_tools": {"server": "git", "typo": "a.*"}},
        {"tools": "*", "tools_matching": ".*"},
    ],
)
def test_invalid_hook_target(
    target: dict, schema_validator: jsonschema.Draft202012Validator
) -> None:
    binding = {"target": target, "hook_point": "pre_call", "hooks": ["audit"]}
    document = {"agents": [{"name": "test", "hook_bindings": [binding]}]}
    with pytest.raises(ValidationError, match="target"):
        YamlAgentsDocument.model_validate(document)
    assert not schema_validator.is_valid(document)


@pytest.mark.parametrize(
    ("selector", "fields"),
    [
        ({"chat_models": "*"}, {"resource_type": "chat_model"}),
        (
            {"chat_models": ["a", "b"]},
            {"resource_type": "chat_model", "names": ["a", "b"]},
        ),
        (
            {"chat_models_matching": "a.*"},
            {"resource_type": "chat_model", "pattern": "a.*"},
        ),
        ({"tools": "*"}, {}),
        ({"tools": ["a", "b"]}, {"names": ["a", "b"]}),
        ({"tools_matching": "a.*"}, {"pattern": "a.*"}),
        ({"mcp_tools": {"server": "git"}}, {"mcp_server": "git"}),
        (
            {"mcp_tools": {"server": "git", "pattern": "a.*"}},
            {"mcp_server": "git", "pattern": "a.*"},
        ),
    ],
)
def test_yaml_target_to_plan_fields(
    selector: dict, fields: dict, schema_validator: jsonschema.Draft202012Validator
) -> None:
    point = "post_chat" if fields.get("resource_type") == "chat_model" else "pre_call"
    binding = {"target": selector, "hook_point": point, "hooks": ["audit"]}
    schema_validator.validate(
        {"agents": [{"name": "agent", "hook_bindings": [binding]}]}
    )
    target = HookBindingSpec.model_validate(binding).target.to_hook_target()
    assert target.model_dump(mode="json") == {"resource_type": "tool", **fields}


@pytest.mark.parametrize(
    "binding",
    [
        {"hook_point": "pre_call", "hooks": ["audit"]},
        {"target": {"chat_models": "*"}, "hook_point": "pre_call", "hooks": ["audit"]},
        {"target": {"tools": "*"}, "hook_point": "post_chat", "hooks": ["audit"]},
        {"target": {"tools": "*"}, "hook_point": "other", "hooks": ["audit"]},
        {"target": {"tools": "*"}, "hook_point": "pre_call", "hooks": []},
        {"target": {"tools": "*"}, "hook_point": "pre_call", "hooks": [3]},
        {"target": {"tools": "*"}, "hook_point": "pre_call", "hooks": [" "]},
    ],
)
def test_invalid_hook_binding(
    binding: dict, schema_validator: jsonschema.Draft202012Validator
) -> None:
    assert not schema_validator.is_valid(
        {"agents": [{"name": "agent", "hook_bindings": [binding]}]}
    )
    with pytest.raises(ValidationError):
        HookBindingSpec.model_validate(binding)


@pytest.mark.parametrize(
    ("fields", "valid"),
    [
        ({"type": "java"}, False),
        ({"type": "java", "parameter_types": None}, False),
        ({"type": "java", "parameter_types": []}, True),
        ({"type": "java", "parameter_types": ["int", "java.lang.String"]}, True),
        ({"type": "python", "parameter_types": None}, True),
        ({"type": "python", "parameter_types": []}, False),
        ({}, True),
        ({"parameter_types": ["int"]}, False),
        ({"type": None, "parameter_types": []}, False),
    ],
)
def test_tool_parameter_types_schema(
    fields: dict, valid: bool, schema_validator: jsonschema.Draft202012Validator
) -> None:
    document = {"tools": [{"name": "search", "function": "pkg.Tools:search", **fields}]}
    assert schema_validator.is_valid(document) == valid


def test_tool_spec_accepts_parameter_types() -> None:
    spec = ToolSpec.model_validate(
        {
            "name": "t1",
            "function": "pkg:fn",
            "type": "java",
            "parameter_types": ["a.B", "a.C"],
        }
    )
    assert spec.parameter_types == ["a.B", "a.C"]


def test_tool_spec_parameter_types_defaults_to_none() -> None:
    spec = ToolSpec.model_validate({"name": "t1", "function": "pkg:fn"})
    assert spec.parameter_types is None


_PARITY_DIR = _REPO_ROOT / "api/src/test/resources/yaml/python-parity"


def test_omitted_empty_and_nullable_fields(
    schema_validator: jsonschema.Draft202012Validator,
) -> None:
    path = _PARITY_DIR / "optional_fields.yaml"
    agents, _, _ = build_agents(path)
    agent = agents["123"]
    assert not agent.hook_bindings
    assert agent.resources[ResourceType.PROMPT]["p"].template == "true"
    hook = agent.resources[ResourceType.HOOK]["audit"]
    assert hook.func.parameter_types == [
        "org.apache.flink.agenticstreams.api.hooks.HookContext"
    ]
    tool = agent.resources[ResourceType.TOOL]["t"]
    assert tool.injected_args == {
        "tenant_id": InjectedArg.from_sensory_memory("tenant_id"),
        "account": InjectedArg.from_config("account"),
        "request": InjectedArg.from_sensory_memory("request"),
        "history": InjectedArg.from_short_term_memory("history"),
    }
    schema_validator.validate(yaml.safe_load(path.read_text()))


@pytest.mark.parametrize(
    "document", yaml.safe_load((_PARITY_DIR / "invalid_declarations.yaml").read_text())
)
def test_invalid_yaml_declarations(
    document: str, tmp_path: Path, schema_validator: jsonschema.Draft202012Validator
) -> None:
    path = tmp_path / "agent.yaml"
    path.write_text(document)
    with pytest.raises(ValidationError):
        build_agents(path)
    with pytest.raises(jsonschema.ValidationError):
        schema_validator.validate(yaml.safe_load(document))


def test_exported_schema_is_valid() -> None:
    jsonschema.Draft202012Validator.check_schema(json.loads(export()))


def test_checked_in_schema_matches_pydantic_models() -> None:
    on_disk = _SCHEMA_FILE.read_text()
    fresh = export()
    assert on_disk == fresh, (
        "docs/yaml-schema.json is out of sync with Pydantic models. "
        "Run: python -m flink_agentic_streams.api.yaml.specs "
        "> docs/yaml-schema.json"
    )


def test_development_skill_main_schema_matches_checked_in_schema() -> None:
    schema_bytes = _SCHEMA_FILE.read_bytes()
    assert _SKILL_SCHEMA_FILE.read_bytes() == schema_bytes, (
        "The development skill's bundled main schema is out of sync with "
        "docs/yaml-schema.json"
    )

    manifest = yaml.safe_load(_SKILL_CONTRACTS_FILE.read_text())
    blob_header = f"blob {len(schema_bytes)}\0".encode()
    blob_sha = hashlib.sha1(
        blob_header + schema_bytes, usedforsecurity=False
    ).hexdigest()
    assert manifest["contracts"]["main"]["source"]["blob_sha"] == blob_sha
