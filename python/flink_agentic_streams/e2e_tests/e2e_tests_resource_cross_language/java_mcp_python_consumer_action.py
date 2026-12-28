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
#  limitations under the License.
#################################################################################
"""Python action consuming a YAML-declared Java MCP server.

The agent declares ``mcp_servers`` with ``clazz: mcp`` and ``type: java``, so the
Python runtime sees a ``JavaMCPServer`` wrapper. Python discovery asks the Java
server instance what it advertises and registers the ``add`` tool and the
``ask_sum`` prompt in its own resource cache, so this action resolves them by
name like any other declared resource, without a Python declaration of its own.
The tool call itself executes in Java, so this covers the bridge invocation as
well as metadata resolution.

The prompt is used through both ``format_string`` and ``format_messages``.
``format_string`` reads the Java instance directly. ``format_messages`` needs a
``MessageRole``, which Python cannot build itself: ``pemja.findClass`` resolves
classes through the JVM system class loader, which does not see the job's
user-code class loader. It therefore crosses the bridge to
``JavaResourceAdapter.formatPromptMessages``, which resolves the role in Java and
returns flat message maps for Python to validate.
"""

from flink_agentic_streams.api.chat_message import MessageRole
from flink_agentic_streams.api.events.event import Event, OutputEvent
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext


def consume_java_mcp(event: Event, ctx: RunnerContext) -> None:
    """Resolve and use the Java MCP tool and prompt from the Python side."""
    status = "PASSED"
    try:
        tool = ctx.get_resource("add", ResourceType.TOOL)
        check(
            "Get the detailed information" in tool.metadata.description,
            f"unexpected add tool description: {tool.metadata.description}",
        )

        response = tool.call(a=1, b=2)
        check(response.is_success(), f"add(1, 2) failed: {response.error_message}")
        check("3" in response.get_text(), f"add(1, 2) returned: {response.get_text()}")
        print("[TEST] Java MCP tool via Python cache PASSED")

        prompt = ctx.get_resource("ask_sum", ResourceType.PROMPT)
        content = prompt.format_string(a="3", b="4")
        # The Java MCP implementation renders formatString with a role prefix while
        # the Python one returns the bare text. That divergence is tracked
        # separately and is not part of the YAML declaration feature, so only the
        # rendered text is asserted.
        check(
            "Can you please calculate the sum of 3 and 4?" in content,
            f"unexpected formatString output: {content}",
        )
        print("[TEST] Java MCP prompt via Python cache PASSED")

        # format_messages crosses the bridge, because only Java can resolve the
        # MessageRole. An unbridged JavaPrompt cannot even be constructed now,
        # so reaching this line at all is part of what this check covers.
        messages = prompt.format_messages(MessageRole.USER, {"a": "5", "b": "6"})
        rendered = "\n".join(message.text for message in messages)
        check(
            "Can you please calculate the sum of 5 and 6?" in rendered,
            f"unexpected format_messages output: {rendered}",
        )
        print("[TEST] Java MCP prompt format_messages via bridge PASSED")
    except Exception as failure:
        status = f"FAILED: {failure}"
        print(f"[TEST] Java MCP Python consumer FAILED: {failure}")
    ctx.send_event(OutputEvent(output=status))


def check(condition: bool, message: str) -> None:
    """Fail the action with a diagnostic message when a check does not hold."""
    if not condition:
        msg = message
        raise RuntimeError(msg)
