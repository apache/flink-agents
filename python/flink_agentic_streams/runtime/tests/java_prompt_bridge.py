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
"""Fixtures for the real Java/Python prompt formatting bridge test."""

from typing import Any

from flink_agentic_streams.api.chat_message import MessageRole
from flink_agentic_streams.plan.resource.java.java_resource_wrapper import JavaPrompt


def format_messages(
    prompt: Any, role_value: str, variables: dict[str, str]
) -> list[dict]:
    """Format a JavaPrompt resolved through the adapter into message maps."""
    assert isinstance(prompt, JavaPrompt), f"expected a JavaPrompt, got {type(prompt)}"
    return [
        message.model_dump(mode="json")
        for message in prompt.format_messages(MessageRole(role_value), variables)
    ]
