from __future__ import annotations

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
from typing import Any

import pytest

from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.plan.resource.java.java_resource_wrapper import JavaPrompt


class _RecordingAdapter:
    """Stand-in for the bridge, recording what crosses from Python."""

    def __init__(self, messages: list[dict[str, Any]]) -> None:
        self._messages = messages
        self.calls: list[tuple[str, str, dict[str, str]]] = []

    def formatResourcePromptMessages(
        self, name: str, role_value: str, variables: dict[str, str]
    ) -> list[dict[str, Any]]:
        self.calls.append((name, role_value, variables))
        return self._messages


def test_format_messages_sends_the_role_wire_value_to_java() -> None:
    adapter = _RecordingAdapter(
        [
            {
                "role": "user",
                "blocks": [{"type": "text", "text": "a pirate: hi"}],
                "metadata": {},
            }
        ]
    )
    prompt = JavaPrompt(j_prompt=object(), name="ask", j_resource_adapter=adapter)

    messages = prompt.format_messages(
        role=MessageRole.USER, variables={"role": "a pirate", "q": "hi"}
    )

    # The role crosses as its wire value: resolving MessageRole itself needs a
    # class handle that pemja cannot obtain on a job's user-code class loader.
    assert adapter.calls == [("ask", "user", {"role": "a pirate", "q": "hi"})]
    assert messages == [ChatMessage.user("a pirate: hi")]


def test_format_messages_names_the_prompt_so_java_can_reach_the_instance() -> None:
    adapter = _RecordingAdapter([])
    prompt = JavaPrompt(j_prompt=object(), name="ask_sum", j_resource_adapter=adapter)

    prompt.format_messages(variables={"a": "3", "b": "4"})

    assert adapter.calls == [("ask_sum", "system", {"a": "3", "b": "4"})]


def test_format_messages_without_the_bridge_explains_what_is_missing() -> None:
    prompt = JavaPrompt(j_prompt=object())

    with pytest.raises(NotImplementedError, match="resource name"):
        prompt.format_messages(variables={"a": "3"})


def test_format_string_still_calls_the_java_instance_directly() -> None:
    class _JPrompt:
        def formatString(self, kwargs: dict[str, str]) -> str:
            return f"sum {kwargs['a']} and {kwargs['b']}"

    prompt = JavaPrompt(j_prompt=_JPrompt())

    assert prompt.format_string(a="3", b="4") == "sum 3 and 4"
