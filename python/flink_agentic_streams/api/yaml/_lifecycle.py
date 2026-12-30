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
"""Lifecycle metadata for YAML models, fields and aliases."""

from typing import Any

from pydantic.json_schema import GenerateJsonSchema, JsonSchemaValue
from pydantic_core import core_schema

from flink_agentic_streams.api.stability import Deprecated, Experimental, Stable

_CLASSIFICATION = ("x-stability", "x-since", "x-in-progress")
_LIFECYCLE_KEYS = {*_CLASSIFICATION, "x-deprecated-since", "x-replacement"}


class _YamlJsonSchemaGenerator(GenerateJsonSchema):
    """Keep YAML lifecycle declarations independent of Python and referenced types."""

    def handle_ref_overrides(self, json_schema: JsonSchemaValue) -> JsonSchemaValue:
        """Keep field overrides even when they match the referenced type."""
        result = super().handle_ref_overrides(json_schema)
        for key in json_schema.keys() - result.keys():
            if key in _LIFECYCLE_KEYS or key == "deprecated":
                result[key] = json_schema[key]
        return result

    def model_schema(self, schema: core_schema.ModelSchema) -> JsonSchemaValue:
        """Undo Pydantic's automatic deprecation of Python-deprecated models."""
        result = super().model_schema(schema)
        cls = schema["cls"]
        if hasattr(cls, "__deprecated__"):
            # Pydantic sets deprecated=True after applying json_schema_extra.
            extra = cls.model_config.get("json_schema_extra")
            if isinstance(extra, dict) and "deprecated" in extra:
                result["deprecated"] = extra["deprecated"]
            else:
                result.pop("deprecated", None)
        return result


def _lifecycle_metadata(
    stability: Stable | Experimental,
    deprecated: Deprecated | None = None,
    replacement: str | None = None,
    *,
    path: str | None = None,
) -> dict[str, Any]:
    """Build Pydantic json_schema_extra or an alias's schema entry."""
    if not isinstance(stability, Stable | Experimental):
        msg = f"{path or 'YAML declaration'}: stability must be Stable or Experimental"
        raise TypeError(msg)
    if deprecated is not None and not isinstance(deprecated, Deprecated):
        msg = f"{path or 'YAML declaration'}: deprecated must be a Deprecated marker"
        raise TypeError(msg)
    level = "stable" if isinstance(stability, Stable) else "experimental"
    result: dict[str, Any] = {"x-stability": level}
    if stability.since is not None:
        result["x-since"] = stability.since
    # Omit only the boolean default. Preserve invalid values for path-aware errors.
    if isinstance(stability, Experimental) and stability.in_progress is not False:
        result["x-in-progress"] = stability.in_progress
    if deprecated is not None:
        result["deprecated"] = True
        result["x-deprecated-since"] = deprecated.since
    if replacement is not None:
        result["x-replacement"] = replacement
    # Model and field paths become available after Pydantic builds the schema.
    if path is not None:
        _validate_lifecycle(result, path)
    return result


def _validate_lifecycle(entry: dict[str, Any], path: str) -> None:
    """Validate generated metadata, including directly declared json_schema_extra."""
    if "deprecated" in entry and not isinstance(entry["deprecated"], bool):
        msg = f"{path}: deprecated must be a boolean"
        raise ValueError(msg)
    deprecated = entry.get("deprecated", False)
    if not deprecated and _LIFECYCLE_KEYS.isdisjoint(entry):
        return

    level = entry.get("x-stability")
    if level not in ("stable", "experimental"):
        msg = f"{path}: x-stability must be stable or experimental"
        raise ValueError(msg)
    if "x-in-progress" in entry:
        if level != "experimental" or entry["x-in-progress"] is not True:
            msg = f"{path}: x-in-progress requires experimental and must be true"
            raise ValueError(msg)
        if "x-since" in entry:
            msg = f"{path}: in-progress declarations must omit x-since"
            raise ValueError(msg)
    elif not isinstance(entry.get("x-since"), str) or not entry["x-since"].strip():
        msg = f"{path}: a complete declaration requires x-since"
        raise ValueError(msg)

    if deprecated:
        if level != "stable":
            msg = f"{path}: only a stable declaration can be deprecated"
            raise ValueError(msg)
        since = entry.get("x-deprecated-since")
        if not isinstance(since, str) or not since.strip():
            msg = f"{path}: deprecation requires x-deprecated-since"
            raise ValueError(msg)
    elif "x-deprecated-since" in entry or "x-replacement" in entry:
        msg = f"{path}: deprecation metadata requires deprecated=true"
        raise ValueError(msg)
    if "x-replacement" in entry:
        replacement = entry["x-replacement"]
        if not isinstance(replacement, str) or not replacement.strip():
            msg = f"{path}: x-replacement must be a non-empty string"
            raise ValueError(msg)


def _apply_field_lifecycles(schema: dict[str, Any]) -> None:
    """Resolve object defaults on direct properties without following references."""
    for path, model in [("$", schema), *schema.get("$defs", {}).items()]:
        _validate_lifecycle(model, path)
        defaults = {key: model[key] for key in _CLASSIFICATION if key in model}
        for name, field in model.get("properties", {}).items():
            # An explicit classification replaces the whole default, including since.
            if not any(key in field for key in _CLASSIFICATION):
                field.update(defaults)
            _validate_lifecycle(field, f"{path}.{name}")
