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
"""Verify lifecycle metadata for YAML declarations and test models."""

import json
import subprocess
import sys
from typing import Annotated, Literal

import pytest
from pydantic import BaseModel, ConfigDict, Field

from flink_agentic_streams.api.stability import (
    Deprecated,
    Experimental,
    Internal,
    Stable,
    deprecated,
    stable,
)
from flink_agentic_streams.api.yaml import Language, aliases, specs
from flink_agentic_streams.api.yaml._lifecycle import _lifecycle_metadata


def test_language_remains_available_from_specs() -> None:
    assert specs.Language is Language
    assert Language == Annotated[Literal["python", "java"], Internal()]


def test_schema_export_without_pyflink() -> None:
    # Use a fresh interpreter so other tests cannot preload the event classes.
    script = """
import sys
sys.modules["pyflink"] = None
from flink_agentic_streams.api.yaml import aliases
assert "flink_agentic_streams.api.yaml.specs" not in sys.modules
from flink_agentic_streams.api.yaml.specs import export
print(export(), end="")
"""
    result = subprocess.run(
        [sys.executable, "-c", script], check=True, stdout=subprocess.PIPE, text=True
    )
    assert result.stdout == specs.export()


def test_yaml_field_lifecycles() -> None:
    schema = json.loads(specs.export())
    models = schema["$defs"]
    for name, model in {"YamlAgentsDocument": schema, **models}.items():
        for entry in (model, *model.get("properties", {}).values()):
            assert entry["x-stability"] in {"stable", "experimental"}, name


def test_yaml_export_does_not_change_shared_python_schemas() -> None:
    specs.export()
    plain = specs.YamlAgentsDocument.model_json_schema()["$defs"]
    for name in specs._DEFINITION_LIFECYCLES:
        model = plain[name]
        for entry in (model, *model.get("properties", {}).values()):
            assert "x-stability" not in entry, name
            assert "x-since" not in entry, name


def test_event_alias_lifecycles() -> None:
    schema = json.loads(specs.export())
    events = schema["x-event-aliases"]
    assert events.keys() == aliases.EVENT_ALIASES.keys()
    for name, entry in events.items():
        assert entry["x-stability"] in {"stable", "experimental"}, name


def test_yaml_defaults_and_overrides(monkeypatch: pytest.MonkeyPatch) -> None:
    class Sample(BaseModel):
        model_config = ConfigDict(
            json_schema_extra=_lifecycle_metadata(
                Stable(since="1.0.0"), Deprecated(since="1.3.0")
            )
        )
        name: str = Field(min_length=1)
        draft: str | None = Field(
            default=None,
            json_schema_extra=_lifecycle_metadata(Experimental(in_progress=True)),
        )
        old: str = Field(
            json_schema_extra={
                "deprecated": True,
                "x-deprecated-since": "1.2.0",
                "x-replacement": "name",
            }
        )

    class Document(specs.YamlAgentsDocument):
        model_config = ConfigDict(
            json_schema_extra={"x-stability": "experimental", "x-since": "1.1.0"}
        )
        sample: Sample
        items: list[Sample] = Field(default_factory=list)

    monkeypatch.setattr(specs, "YamlAgentsDocument", Document)
    schema = json.loads(specs.export())
    assert "specs.py" in schema["$comment"]
    root = schema["properties"]
    assert root["sample"]["x-stability"] == "experimental"
    assert root["sample"]["x-since"] == "1.1.0"
    assert root["sample"]["$ref"] == "#/$defs/Sample"
    assert root["items"]["items"]["$ref"] == "#/$defs/Sample"
    assert root["items"]["x-since"] == "1.1.0"
    model = schema["$defs"]["Sample"]
    assert model["deprecated"] is True
    assert model["x-deprecated-since"] == "1.3.0"
    assert model["required"] == ["name", "old"]
    fields = model["properties"]
    assert fields["name"]["minLength"] == 1
    assert fields["name"]["x-stability"] == "stable"
    assert fields["name"]["x-since"] == "1.0.0"
    assert fields["draft"]["x-stability"] == "experimental"
    assert fields["draft"]["x-in-progress"] is True
    assert "x-since" not in fields["draft"]
    assert fields["draft"]["default"] is None
    assert fields["old"]["x-stability"] == "stable"
    assert fields["old"]["x-since"] == "1.0.0"
    assert fields["old"]["deprecated"] is True
    assert fields["old"]["x-deprecated-since"] == "1.2.0"
    assert fields["old"]["x-replacement"] == "name"
    assert "deprecated" not in fields["name"]
    assert "x-deprecated-since" not in fields["name"]
    assert Document(sample={"name": "n", "old": "v"}).sample.old == "v"


def test_ref_preserves_explicit_field_lifecycle(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    metadata = _lifecycle_metadata(
        Stable(since="1.0.0"), Deprecated(since="1.3.0"), replacement="new"
    )

    class Child(BaseModel):
        model_config = ConfigDict(json_schema_extra=metadata)

    class Document(specs.YamlAgentsDocument):
        model_config = ConfigDict(
            json_schema_extra=_lifecycle_metadata(Experimental(since="1.0.0"))
        )
        inherited: Child
        explicit: Child = Field(json_schema_extra=metadata)
        later: Child = Field(
            json_schema_extra=_lifecycle_metadata(Stable(since="1.1.0"))
        )

    monkeypatch.setattr(specs, "YamlAgentsDocument", Document)
    fields = json.loads(specs.export())["properties"]
    assert fields["inherited"]["x-stability"] == "experimental"
    assert "deprecated" not in fields["inherited"]
    assert fields["explicit"] == {"$ref": "#/$defs/Child", **metadata}
    assert fields["later"]["x-stability"] == "stable"
    assert fields["later"]["x-since"] == "1.1.0"


def test_invalid_marker_reports_nested_field(monkeypatch: pytest.MonkeyPatch) -> None:
    class Sample(BaseModel):
        label: str = Field(json_schema_extra=_lifecycle_metadata(Experimental()))

    class Document(specs.YamlAgentsDocument):
        sample: Sample

    monkeypatch.setattr(specs, "YamlAgentsDocument", Document)
    with pytest.raises(ValueError, match=r"Sample\.label: .*requires x-since"):
        specs.export()


def test_python_markers_do_not_classify_yaml(monkeypatch: pytest.MonkeyPatch) -> None:
    @deprecated(since="1.2.0")
    @stable(since="1.0.0")
    class Document(specs.YamlAgentsDocument):
        model_config = ConfigDict(json_schema_extra=None)
        code_only: Annotated[str, Stable(since="1.0.0")]

    monkeypatch.setattr(specs, "YamlAgentsDocument", Document)
    schema = json.loads(specs.export())
    assert "deprecated" not in schema
    assert "x-stability" not in schema
    assert "x-stability" not in schema["properties"]["code_only"]


def test_yaml_deprecation_is_independent_of_python(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    @deprecated(since="1.2.0")
    class Shared(BaseModel):
        model_config = ConfigDict(
            json_schema_extra=_lifecycle_metadata(Stable(since="1.0.0"))
        )

    @deprecated(since="1.2.0")
    class DeprecatedShared(BaseModel):
        model_config = ConfigDict(
            json_schema_extra=_lifecycle_metadata(
                Stable(since="1.0.0"), Deprecated(since="1.3.0")
            )
        )

    class Document(specs.YamlAgentsDocument):
        shared: Shared
        deprecated_shared: DeprecatedShared

    monkeypatch.setattr(specs, "YamlAgentsDocument", Document)
    models = json.loads(specs.export())["$defs"]
    for name in ("Shared", "DeprecatedShared"):
        assert models[name]["x-stability"] == "stable"
        assert models[name]["x-since"] == "1.0.0"
    assert "deprecated" not in models["Shared"]
    assert "x-deprecated-since" not in models["Shared"]
    assert models["DeprecatedShared"]["deprecated"] is True
    assert models["DeprecatedShared"]["x-deprecated-since"] == "1.3.0"


@pytest.mark.parametrize("value", [0, "", None])
def test_unclassified_field_rejects_non_boolean_deprecated(
    monkeypatch: pytest.MonkeyPatch, value: object
) -> None:
    class Document(specs.YamlAgentsDocument):
        model_config = ConfigDict(json_schema_extra=None)
        label: str = Field(json_schema_extra={"deprecated": value})

    monkeypatch.setattr(specs, "YamlAgentsDocument", Document)
    with pytest.raises(ValueError, match=r"\$\.label: deprecated must be a boolean"):
        specs.export()


def test_deprecated_false_leaves_model_and_field_unclassified(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    @deprecated(since="1.2.0")
    class Document(specs.YamlAgentsDocument):
        model_config = ConfigDict(json_schema_extra={"deprecated": False})
        label: str = Field(json_schema_extra={"deprecated": False})

    monkeypatch.setattr(specs, "YamlAgentsDocument", Document)
    schema = json.loads(specs.export())
    for entry in (schema, schema["properties"]["label"]):
        assert entry["deprecated"] is False
        assert "x-stability" not in entry


@pytest.mark.parametrize(
    "metadata",
    [
        {"x-stability": "internal", "x-since": "1.0.0"},
        {"x-stability": "experimental"},
        {"x-stability": "stable", "x-in-progress": True},
        {"x-replacement": "new"},
        {"deprecated": True},
        {"deprecated": "yes"},
        {"deprecated": True, "x-deprecated-since": "1.1.0", "x-replacement": ""},
    ],
)
def test_invalid_field_metadata_fails_export(
    monkeypatch: pytest.MonkeyPatch, metadata: dict
) -> None:
    class Document(specs.YamlAgentsDocument):
        model_config = ConfigDict(
            json_schema_extra=_lifecycle_metadata(Stable(since="1.0.0"))
        )
        invalid: str = Field(json_schema_extra=metadata)

    monkeypatch.setattr(specs, "YamlAgentsDocument", Document)
    with pytest.raises(ValueError, match=r"\$\.invalid"):
        specs.export()
