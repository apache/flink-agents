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
import sys
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

from flink_agents.api.chat_message import ChatMessage, MessageRole
from flink_agents.plan.resource.java.java_resource_wrapper import JavaPrompt


def test_role_template_variable_reaches_java_format_messages() -> None:
    j_message_role = MagicMock()
    j_message_role.fromValue.side_effect = lambda value: f"J:{value}"
    pemja = SimpleNamespace(findClass=lambda _: j_message_role)
    j_prompt = MagicMock()
    j_prompt.formatMessages.return_value = [
        SimpleNamespace(toMap=lambda: ChatMessage.user("a pirate: hi").model_dump())
    ]

    with patch.dict(sys.modules, {"pemja": pemja}):
        messages = JavaPrompt(j_prompt=j_prompt).format_messages(
            role=MessageRole.USER, variables={"role": "a pirate", "q": "hi"}
        )

    j_prompt.formatMessages.assert_called_once_with(
        "J:user", {"role": "a pirate", "q": "hi"}
    )
    assert messages == [ChatMessage.user("a pirate: hi")]
