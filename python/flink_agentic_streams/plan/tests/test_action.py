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
import logging
from pathlib import Path

import pytest
from pydantic import ValidationError
from pyflink.common.typeinfo import BasicTypeInfo, RowTypeInfo

from flink_agentic_streams.api.agents.react_agent import OutputSchema
from flink_agentic_streams.api.events.event import Event, InputEvent
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.plan.actions.action import Action
from flink_agentic_streams.plan.function import PythonFunction


def legal_signature(event: Event, ctx: RunnerContext) -> None:
    pass


def illegal_signature(value: int, ctx: RunnerContext) -> None:
    pass


def returns_value(event: Event, ctx: RunnerContext) -> str:
    return "ignored by the framework"


def test_action_signature_legal() -> None:
    Action(
        name="legal",
        exec=PythonFunction.from_callable(legal_signature),
        trigger_conditions=[InputEvent.EVENT_TYPE],
    )


def test_action_signature_illegal() -> None:
    with pytest.raises(TypeError):
        Action(
            name="illegal",
            exec=PythonFunction.from_callable(illegal_signature),
            trigger_conditions=[InputEvent.EVENT_TYPE],
        )


def test_action_warns_when_returns_value(
    caplog: pytest.LogCaptureFixture,
) -> None:
    with caplog.at_level(logging.WARNING):
        Action(
            name="returns_value",
            exec=PythonFunction.from_callable(returns_value),
            trigger_conditions=[InputEvent.EVENT_TYPE],
        )
    assert any(
        "returns_value" in record.getMessage()
        and "ignored" in record.getMessage().lower()
        for record in caplog.records
    )


def test_action_no_warning_when_returns_none(
    caplog: pytest.LogCaptureFixture,
) -> None:
    with caplog.at_level(logging.WARNING):
        Action(
            name="legal",
            exec=PythonFunction.from_callable(legal_signature),
            trigger_conditions=[InputEvent.EVENT_TYPE],
        )
    assert not any(
        "ignored by the framework" in record.getMessage() for record in caplog.records
    )


@pytest.fixture(scope="module")
def action() -> Action:
    func = PythonFunction.from_callable(legal_signature)
    return Action(
        name="legal",
        exec=func,
        trigger_conditions=[InputEvent.EVENT_TYPE],
        config={
            "output_schema": OutputSchema(
                output_schema=RowTypeInfo(
                    [BasicTypeInfo.INT_TYPE_INFO()],
                    ["result"],
                )
            )
        },
    )


current_dir = Path(__file__).parent


def test_action_serialize(action: Action) -> None:
    json_value = action.model_dump_json(serialize_as_any=True, indent=4)
    with Path.open(Path(f"{current_dir}/resources/action.json")) as f:
        expected_json = f.read()
    actual = json.loads(json_value)
    expected = json.loads(expected_json)
    assert actual == expected


def test_action_deserialize(action: Action) -> None:
    with Path.open(Path(f"{current_dir}/resources/action.json")) as f:
        expected_json = f.read()
    action = Action.model_validate_json(expected_json)
    assert action.name == "legal"
    assert action.trigger_conditions == ["_input_event"]
    func = action.exec
    assert func.module == "flink_agentic_streams.plan.tests.test_action"
    assert func.qualname == "legal_signature"


def test_action_deserialize_java_shape_config_unwraps_primitives() -> None:
    json_str = json.dumps(
        {
            "name": "legal",
            "exec": {
                "func_type": "PythonFunction",
                "module": "flink_agentic_streams.plan.tests.test_action",
                "qualname": "legal_signature",
            },
            "trigger_conditions": ["_input_event"],
            "config": {
                "__config_type__": "java",
                "timeout_sec": {"@class": "java.lang.Integer", "value": 30},
                "enabled": {"@class": "java.lang.Boolean", "value": True},
                "rate": {"@class": "java.lang.Double", "value": 1.5},
                "label": {"@class": "java.lang.String", "value": "fast"},
            },
        }
    )
    action = Action.model_validate_json(json_str)
    assert action.config == {
        "timeout_sec": 30,
        "enabled": True,
        "rate": 1.5,
        "label": "fast",
    }


def test_action_deserialize_python_config_propagates_reconstruction_error() -> None:
    """A tagged model whose module is missing must fail loudly.

    The entry is marked as a serialized model, so importing a non-existent
    module raises instead of being silently swallowed.
    """
    json_str = json.dumps(
        {
            "name": "legal",
            "exec": {
                "func_type": "PythonFunction",
                "module": "flink_agentic_streams.plan.tests.test_action",
                "qualname": "legal_signature",
            },
            "trigger_conditions": ["_input_event"],
            "config": {
                "__config_type__": "python",
                "broken": {
                    "__pydantic_model__": True,
                    "module": "nonexistent_module_xyz",
                    "class": "SomeClass",
                    "value": {},
                },
            },
        }
    )
    with pytest.raises(ModuleNotFoundError):
        Action.model_validate_json(json_str)


def test_action_deserialize_python_config_preserves_plain_list() -> None:
    """A plain user list must survive untouched, not be mistaken for a model."""
    json_str = json.dumps(
        {
            "name": "legal",
            "exec": {
                "func_type": "PythonFunction",
                "module": "flink_agentic_streams.plan.tests.test_action",
                "qualname": "legal_signature",
            },
            "trigger_conditions": ["_input_event"],
            "config": {
                "__config_type__": "python",
                "hosts": ["host-a", "host-b", "host-c"],
            },
        }
    )
    action = Action.model_validate_json(json_str)
    assert action.config == {"hosts": ["host-a", "host-b", "host-c"]}


@pytest.mark.parametrize(
    ("trigger_conditions", "message"),
    [
        ([], "must have at least one trigger condition"),
        (["  "], "Invalid trigger condition #1"),
    ],
)
def test_action_rejects_empty_or_blank_trigger_conditions(
    trigger_conditions: list[str], message: str
) -> None:
    with pytest.raises(ValueError, match=message):
        Action(
            name="invalid",
            exec=PythonFunction.from_callable(legal_signature),
            trigger_conditions=trigger_conditions,
        )


def test_action_rejects_non_string_trigger_condition() -> None:
    with pytest.raises(ValidationError) as exc_info:
        Action(
            name="invalid",
            exec=PythonFunction.from_callable(legal_signature),
            trigger_conditions=[42],  # type: ignore[list-item]
        )

    assert exc_info.value.errors()[0]["loc"] == ("trigger_conditions", 0)
