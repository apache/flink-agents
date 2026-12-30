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
import json
from concurrent.futures import CancelledError
from typing import Annotated, Any, Callable, Mapping
from unittest.mock import patch

import pytest
from pydantic import BaseModel, ConfigDict, RootModel, StringConstraints
from pydantic.errors import PydanticInvalidForJsonSchema

from flink_agentic_streams.api.agents.types import (
    OutputSchema,
    contains_open_object,
    render_output_schema,
    render_output_schema_text,
)


def _render(model: type[BaseModel]) -> dict[str, Any]:
    return model.model_json_schema()


def _render_strict(model: type[BaseModel]) -> dict[str, Any]:
    """Render the way the strict renderers do, closing every object."""
    return _close_objects(model.model_json_schema())


def _close_objects(node: Any) -> Any:
    if isinstance(node, list):
        return [_close_objects(item) for item in node]
    if not isinstance(node, dict):
        return node
    closed = {key: _close_objects(value) for key, value in node.items()}
    if closed.get("type") == "object" and "additionalProperties" not in closed:
        closed["additionalProperties"] = False
    return closed


def _render_failing(model: type[BaseModel]) -> dict[str, Any]:
    """Fail the way a vendor renderer does on a schema it cannot translate."""
    msg = "unsupported by this provider"
    raise ValueError(msg)


class Unrenderable(BaseModel):
    cb: Callable[[int], int]


class NestsUnrenderable(BaseModel):
    inner: Unrenderable


class FieldLess(BaseModel):
    pass


class Renderable(BaseModel):
    x: int


class SelfReferential(BaseModel):
    name: str
    child: "SelfReferential | None" = None


class MutualA(BaseModel):
    b: "MutualB | None" = None


class MutualB(BaseModel):
    a: "MutualA | None" = None


def test_schema_text_preserves_unicode_and_renders_the_model_once() -> None:
    class Review(BaseModel):
        model_config = ConfigDict(title="商品评价")
        score: int

    with patch.object(
        Review, "model_json_schema", wraps=Review.model_json_schema
    ) as render:
        text = render_output_schema_text(OutputSchema(output_schema=Review))

    render.assert_called_once_with()
    assert "商品评价" in text
    assert json.loads(text) == Review.model_json_schema()


def test_unrenderable_member_raises_naming_the_model() -> None:
    """A member no JSON Schema can express is reported as a failure to render it.

    The wording separates that from a renderer refusing a model the model's own
    render accepts, which is a different failure carrying a different remedy.
    """
    with pytest.raises(
        TypeError, match="Unrenderable cannot be rendered as a JSON Schema"
    ) as exc_info:
        render_output_schema(Unrenderable, _render)

    assert "pass no output schema" in str(exc_info.value)
    assert isinstance(exc_info.value.__cause__, PydanticInvalidForJsonSchema)


def test_nested_unrenderable_member_raises() -> None:
    """The failure of a nested member surfaces as the same clear error."""
    with pytest.raises(
        TypeError, match="NestsUnrenderable cannot be rendered as a JSON Schema"
    ):
        render_output_schema(NestsUnrenderable, _render)


def test_renderer_returning_no_document_raises() -> None:
    """A renderer yielding something other than a document fails as a TypeError."""
    with pytest.raises(TypeError, match="rather than a JSON Schema document"):
        render_output_schema(Renderable, lambda model: "{}")


def test_field_less_model_is_returned_as_rendered() -> None:
    """A model declaring no fields renders and is returned as rendered.

    Whether such a document is usable belongs to whatever consumes it, so it is
    not refused here.
    """
    assert render_output_schema(FieldLess, _render) == _render(FieldLess)


@pytest.mark.parametrize("model", [SelfReferential, MutualA], ids=["direct", "mutual"])
def test_self_referential_model_is_returned_as_rendered(
    model: type[BaseModel],
) -> None:
    """A model reachable from itself renders and is returned as rendered.

    Pydantic emits the cycle as a ``$ref`` into ``$defs`` and terminates, so there
    is nothing to report. It hoists the root into ``$defs`` and renders it as a bare
    ``$ref`` only when the root itself lies on the cycle, which is what separates
    these models from one that merely nests another.
    """
    schema = render_output_schema(model, _render)

    assert "$ref" in schema
    assert schema == _render(model)


def test_return_value_is_the_renderer_output_not_the_model_schema() -> None:
    """Callers receive the wire format they asked for, not the model's own schema."""
    schema = render_output_schema(Renderable, _render_strict)

    assert schema == _render_strict(Renderable)
    assert schema != _render(Renderable)


def test_renderer_failure_raises_chained() -> None:
    """A renderer that fails is reported against the model, with the cause kept.

    The wording separates that from a model no JSON Schema can express, which is a
    different failure carrying a different remedy.
    """
    with pytest.raises(
        TypeError, match="Renderable cannot be translated by the renderer in use"
    ) as exc_info:
        render_output_schema(Renderable, _render_failing)

    assert isinstance(exc_info.value.__cause__, ValueError)


class TypedValues(BaseModel):
    counts: dict[str, int]


class AnyDict(BaseModel):
    attributes: dict[str, Any]


class BareDict(BaseModel):
    attributes: dict


class MappingField(BaseModel):
    counts: Mapping[str, int]


class OptionalDict(BaseModel):
    counts: dict[str, int] | None = None


class ListOfDicts(BaseModel):
    rows: list[dict[str, int]]


class DictOfModels(BaseModel):
    by_name: dict[str, Renderable]


class NestsDict(BaseModel):
    inner: TypedValues


class ConstrainedKeys(BaseModel):
    counts: dict[Annotated[str, StringConstraints(pattern="^[a-z]+$")], int]


class TupleWithDict(BaseModel):
    pair: tuple[int, dict[str, int]]


class ModelOrDict(BaseModel):
    value: Renderable | dict[str, int]


class AllowsExtra(BaseModel):
    model_config = ConfigDict(extra="allow")
    name: str


class DictRoot(RootModel[dict[str, int]]):
    pass


class NestsRenderable(BaseModel):
    inner: Renderable
    items: list[Renderable]


class AnyField(BaseModel):
    value: Any


class ForbidsExtra(BaseModel):
    model_config = ConfigDict(extra="forbid")
    name: str


class KeywordNamedField(BaseModel):
    additionalProperties: int
    patternProperties: str


@pytest.mark.parametrize(
    "model",
    [
        TypedValues,
        AnyDict,
        BareDict,
        MappingField,
        OptionalDict,
        ListOfDicts,
        DictOfModels,
        NestsDict,
        ConstrainedKeys,
        TupleWithDict,
        ModelOrDict,
        AllowsExtra,
        DictRoot,
    ],
)
def test_schema_admitting_undeclared_keys_is_open(model: type[BaseModel]) -> None:
    """A dict anywhere in the schema, or an extra-allowing model, is found.

    A strict native schema closes every object, so it would admit only ``{}`` for
    each of these, or be refused.
    """
    assert contains_open_object(model)


@pytest.mark.parametrize(
    "model",
    [
        Renderable,
        NestsRenderable,
        SelfReferential,
        MutualA,
        FieldLess,
        AnyField,
        ForbidsExtra,
        KeywordNamedField,
    ],
)
def test_schema_declaring_every_key_is_not_open(model: type[BaseModel]) -> None:
    """A schema whose objects all declare their keys is left to the native path.

    That includes a field named after a keyword, since keys under ``properties``
    are names rather than keywords.
    """
    assert not contains_open_object(model)


@pytest.mark.parametrize("failure", [CancelledError, InterruptedError])
def test_open_object_check_propagates_cancellation(failure: type[Exception]) -> None:
    """Capability checks must stop before the provider runs on cancellation."""
    error = failure("cancelled")
    with (
        patch.object(Renderable, "model_json_schema", side_effect=error),
        pytest.raises(failure) as caught,
    ):
        contains_open_object(Renderable)
    assert caught.value is error


def test_model_without_a_json_schema_is_not_reported_open() -> None:
    """The render reports that failure clearly, so this check leaves it alone."""
    assert not contains_open_object(Unrenderable)
