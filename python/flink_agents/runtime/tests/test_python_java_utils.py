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
from asyncio import CancelledError as AsyncCancelledError
from concurrent.futures import CancelledError
from typing import Any
from unittest.mock import Mock, call

import cloudpickle
import pytest

from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.api.decision_models import (
    DecisionRequest,
    DecisionResult,
    PredicateAnswer,
    PredicateQuestion,
)
from flink_agents.api.decorators import tool
from flink_agents.api.embedding_models.embedding_model import (
    EmbeddingResult,
    EmbeddingTokenUsage,
)
from flink_agents.api.events.event import Event
from flink_agents.api.tools import InjectedArg, ToolResponse
from flink_agents.api.tools.tool import Tool, ToolType
from flink_agents.plan.resource.java.java_resource_wrapper import JavaPrompt
from flink_agents.runtime.python_java_utils import (
    call_decision_model,
    call_embedding,
    convert_to_python_key_text,
    from_java_prompt,
    get_python_tool_metadata,
    invoke_python_tool,
    invoke_python_tool_instance,
    to_python_memory_set,
    wrap_to_input_event,
)


@tool(injected_args={"tenant_id": InjectedArg.from_config("tenant.id")})
def decorated_python_tool(order_id: str, tenant_id: str, request_id: str) -> str:
    """Query order."""
    return f"{tenant_id}:{request_id}:{order_id}"


def raw_python_tool(value: str) -> dict[str, object]:
    return {"__flink_agents_tool_result__": "response", "value": value}


def failed_python_tool(value: str) -> ToolResponse:
    return ToolResponse.error(value, execution_time_ms=7, tool_name="failed")


def successful_python_tool(value: str) -> ToolResponse:
    return ToolResponse.text(value, execution_time_ms=5, tool_name="successful")


class _PromptBridge:
    """Stand-in for the Java bridge a JavaPrompt formats through."""

    def __init__(self) -> None:
        self.calls: list[tuple[Any, str, dict[str, str]]] = []

    def formatPromptMessages(
        self, prompt: Any, role_value: str, variables: dict[str, str]
    ) -> list[dict]:
        self.calls.append((prompt, role_value, variables))
        text = f"sum {variables['a']} and {variables['b']}"
        return [{"role": "user", "blocks": [{"type": "text", "text": text}]}]


def test_get_python_tool_metadata_merges_callable_injected_args() -> None:
    flat = get_python_tool_metadata(
        __name__, "decorated_python_tool", injected_args=["request_id"]
    )

    schema = json.loads(flat["inputSchema"])
    assert set(schema["properties"]) == {"order_id"}
    injected_args = json.loads(flat["injectedArgs"])
    assert injected_args == {"tenant_id": {"source": "config", "key": "tenant.id"}}


def test_invoke_python_tool_wraps_raw_payload_without_inspecting_it() -> None:
    result = invoke_python_tool(__name__, "raw_python_tool", {"value": "raw"})

    assert result["__flink_agents_tool_result__"] == "response"
    assert json.loads(result["blocks"][0]["text"]) == {
        "__flink_agents_tool_result__": "response",
        "value": "raw",
    }
    assert result["metadata"] == {}


def test_invoke_python_tool_preserves_explicit_failure() -> None:
    result = invoke_python_tool(__name__, "failed_python_tool", {"value": "failed"})
    _assert_failed_tool_result(result)


def _assert_failed_tool_result(result: dict[str, Any]) -> None:
    assert result == {
        "__flink_agents_tool_result__": "response",
        "metadata": {},
        "success": False,
        "error": "failed",
        "execution_time_ms": 7,
        "tool_name": "failed",
        "blocks": [],
    }


def test_invoke_python_tool_preserves_explicit_success() -> None:
    result = invoke_python_tool(__name__, "successful_python_tool", {"value": "ok"})

    assert result == {
        "__flink_agents_tool_result__": "response",
        "metadata": {},
        "success": True,
        "error": None,
        "execution_time_ms": 5,
        "tool_name": "successful",
        "blocks": [{"type": "text", "text": "ok"}],
    }


@pytest.mark.parametrize(
    ("tool_type", "expected_call"),
    [
        (ToolType.FUNCTION, call(value="failed")),
        (ToolType.MCP, call({"value": "failed"})),
    ],
)
def test_invoke_python_tool_instance_passes_arguments_and_preserves_failure(
    tool_type: ToolType, expected_call: Any
) -> None:
    instance = Mock(spec=Tool)
    instance.tool_type.return_value = tool_type
    instance.call.return_value = failed_python_tool("failed")

    result = invoke_python_tool_instance(instance, {"value": "failed"})

    assert instance.call.call_args_list == [expected_call]
    _assert_failed_tool_result(result)


class _UsageAwareEmbeddingModel:
    def embed(self, text: str, **kwargs: object) -> EmbeddingResult[list[float]]:
        assert text == "hello"
        assert kwargs == {"model": "test-model"}
        return EmbeddingResult(
            embeddings=[0.1, 0.2],
            token_usage=EmbeddingTokenUsage(prompt_tokens=7, total_tokens=9),
        )


def test_call_embedding_with_usage_returns_pemja_safe_primitives() -> None:
    result = call_embedding(
        _UsageAwareEmbeddingModel(),
        "hello",
        {"model": "test-model"},
    )

    assert result == {
        "embeddings": [0.1, 0.2],
        "token_usage": {"prompt_tokens": 7, "total_tokens": 9},
    }


def test_wrap_to_input_event_assigns_unique_random_id_per_record() -> None:
    payload = cloudpickle.dumps("same input")

    first = Event.from_json(wrap_to_input_event(payload))
    second = Event.from_json(wrap_to_input_event(payload))

    assert first.id != second.id
    assert first.id.version == 4
    assert second.id.version == 4


def test_convert_to_python_key_text_uses_python_str() -> None:
    assert convert_to_python_key_text(cloudpickle.dumps(7), "pickled") == "7"
    assert (
        convert_to_python_key_text(
            cloudpickle.dumps(("tenant", 7)),
            "pickled",
        )
        == "('tenant', 7)"
    )


def test_convert_to_python_key_text_does_not_unpickle_explicit_bytes() -> None:
    assert convert_to_python_key_text(b"N.", "explicit") == "b'N.'"
    assert convert_to_python_key_text(b"\x80\x04N.", "explicit") == "b'\\x80\\x04N.'"


def test_to_python_memory_set_carries_the_action_context() -> None:
    memory_set = to_python_memory_set("prefs", "owner", "owner-action", True)

    assert memory_set.name == "prefs"
    assert memory_set.partition_key == "owner"
    assert memory_set.observation_id == "owner-action"
    assert memory_set.observation_suppressed is True


def test_from_java_prompt_wraps_the_bridge_and_formats_through_it() -> None:
    bridge = _PromptBridge()
    j_prompt = object()

    prompt = from_java_prompt(j_prompt, bridge)
    messages = prompt.format_messages(
        role=MessageRole.USER, variables={"a": "3", "b": "4"}
    )

    # The wrapper keeps the Java prompt and formats it through the bridge, so
    # Java resolves the role and maps the messages.
    assert isinstance(prompt, JavaPrompt)
    assert bridge.calls == [(j_prompt, "user", {"a": "3", "b": "4"})]
    assert messages == [ChatMessage.user("sum 3 and 4")]


def test_bridge_uses_function_tool_call() -> None:
    from unittest.mock import patch

    from flink_agents.plan.tools.function_tool import FunctionTool

    original = FunctionTool.call
    calls = []

    def recording_call(self: FunctionTool, *args: Any, **kwargs: Any) -> Any:
        calls.append(kwargs)
        return original(self, *args, **kwargs)

    with patch.object(FunctionTool, "call", recording_call):
        result = invoke_python_tool(__name__, "raw_python_tool", {"value": "raw"})
    assert calls == [{"value": "raw"}]
    assert result["__flink_agents_tool_result__"] == "response"


def test_tool_bridge_preserves_explicit_blocks_in_both_directions() -> None:
    from flink_agents.api.chat_message import ImageBlock, TextBlock
    from flink_agents.plan.function import _decode_java_tool_result
    from flink_agents.runtime.python_java_utils import _encode_python_tool_result

    response = ToolResponse(
        metadata={"diagnostics": b"\xff"},
        blocks=[TextBlock(text="visible"), ImageBlock.from_base64("image/png", "aGk=")],
    )
    wire = _encode_python_tool_result(response)
    assert wire["blocks"][1]["type"] == "image"
    assert wire["metadata"]["diagnostics"] == b"\xff"
    assert "result" not in wire
    assert response.to_result_block("id").metadata == {}
    assert _decode_java_tool_result(wire) == response
    assert response.to_result_block("id").text == "visible"


@pytest.mark.parametrize("model", [None, "selected-model"])
@pytest.mark.parametrize(
    "params", [None, {"timeout": 0.5, "extra_headers": {"x-request-id": "first"}}]
)
def test_call_decision_model_preserves_result_and_selected_model(
    model: str | None,
    params,
) -> None:
    request = DecisionRequest(
        input={"text": "Refund requested"},
        questions={"refund": PredicateQuestion(instructions="Needs a refund?")},
    )
    result = DecisionResult(answers={"refund": PredicateAnswer(probability_true=0.9)})
    resource = Mock()
    resource.decide.return_value = result

    outcome = call_decision_model(resource, request.model_dump_json(), model, params)

    assert outcome["status"] == "SUCCESS"
    assert DecisionResult.model_validate_json(outcome["result"]) == result
    if model is None:
        resource.decide.assert_called_once_with(request, request_params=params)
    else:
        resource.decide.assert_called_once_with(
            request, model=model, request_params=params
        )


@pytest.mark.parametrize(
    ("error", "signal"),
    [
        (CancelledError(), "CANCELLED"),
        (AsyncCancelledError("provider stopped"), "CANCELLED"),
        (InterruptedError("provider stopped"), "INTERRUPTED"),
    ],
)
def test_call_decision_model_preserves_cancellation_type(
    error: BaseException, signal: str
) -> None:
    request = DecisionRequest(
        input="Refund requested",
        questions={"refund": PredicateQuestion(instructions="Needs a refund?")},
    )
    resource = Mock()
    resource.decide.side_effect = error

    assert call_decision_model(resource, request.model_dump_json(), None) == {
        "status": signal,
        "message": str(error),
    }
    resource.decide.assert_called_once_with(request, request_params=None)


@pytest.mark.parametrize(
    "error", [ValueError("CancelledError"), TimeoutError("InterruptedError")]
)
def test_call_decision_model_keeps_ordinary_provider_failures(error: Exception) -> None:
    request = DecisionRequest(
        input="Refund requested",
        questions={"refund": PredicateQuestion(instructions="Needs a refund?")},
    )
    resource = Mock()
    resource.decide.side_effect = error

    with pytest.raises(type(error)) as raised:
        call_decision_model(resource, request.model_dump_json(), None)

    assert raised.value is error
