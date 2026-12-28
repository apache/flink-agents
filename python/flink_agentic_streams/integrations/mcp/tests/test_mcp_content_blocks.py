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
"""Check that MCP tool results reach the model as content blocks."""

import asyncio
import json
from contextlib import asynccontextmanager
from typing import Any, AsyncIterator
from unittest.mock import patch

import pytest
from mcp.types import (
    AudioContent,
    BlobResourceContents,
    CallToolResult,
    EmbeddedResource,
    ImageContent,
    ResourceLink,
    TextContent,
    TextResourceContents,
)

from flink_agentic_streams.api.chat_message import (
    AudioBlock,
    ChatMessage,
    DocumentBlock,
    ImageBlock,
    TextBlock,
    ToolResultBlock,
    UnsupportedContentBlockError,
    VideoBlock,
)
from flink_agentic_streams.api.tools import ToolResponse
from flink_agentic_streams.api.tools.tool import ToolMetadata
from flink_agentic_streams.integrations.chat_models.watsonx.watsonx_chat_model import (
    WatsonxChatModelConnection,
)
from flink_agentic_streams.integrations.mcp import utils
from flink_agentic_streams.integrations.mcp.mcp import MCPServer, MCPTool

IMAGE = "iVBORw0KGgo="
AUDIO = "UklGRiQAAABXQVZF"
PDF = "JVBERi0xLjQK"


def _text(text: str) -> TextContent:
    return TextContent(type="text", text=text)


def _image(mime_type: str = "image/png") -> ImageContent:
    return ImageContent(type="image", data=IMAGE, mimeType=mime_type)


def _blob(uri: str, mime_type: str | None, blob: str = IMAGE) -> EmbeddedResource:
    return EmbeddedResource(
        type="resource",
        resource=BlobResourceContents(uri=uri, mimeType=mime_type, blob=blob),
    )


class _Session:
    def __init__(self, result: CallToolResult) -> None:
        self._result = result

    async def call_tool(self, *args: object, **kwargs: object) -> CallToolResult:
        return self._result


def _with_result(result: CallToolResult) -> Any:
    """Make every MCPServer session answer tool calls with the given result."""

    @asynccontextmanager
    async def get_session(server: MCPServer) -> AsyncIterator[_Session]:
        yield _Session(result)

    return patch.object(MCPServer, "_get_session", get_session)


def _call_server(result: CallToolResult) -> Any:
    with _with_result(result):
        server = MCPServer(endpoint="http://localhost/mcp")
        return asyncio.run(server.call_tool_async("lookup", query="flink"))


def _call_tool(result: CallToolResult) -> Any:
    tool = MCPTool(
        metadata=ToolMetadata(
            name="lookup",
            description="Look up a value.",
            args_schema={"type": "object", "properties": {}},
        ),
        mcp_server=MCPServer(endpoint="http://localhost/mcp"),
    )
    with _with_result(result):
        return tool.call(query="flink")


@pytest.mark.parametrize(
    ("item", "expected"),
    [
        (_text("hello"), TextBlock(text="hello")),
        (
            _image("image/png; name=chart"),
            ImageBlock.from_base64("image/png; name=chart", IMAGE),
        ),
        (
            AudioContent(type="audio", data=AUDIO, mimeType="audio/wav"),
            AudioBlock.from_base64("audio/wav", AUDIO),
        ),
        (
            EmbeddedResource(
                type="resource",
                resource=TextResourceContents(uri="file:///notes.txt", text="notes"),
            ),
            TextBlock(text="notes"),
        ),
        (
            _blob("file:///a.png", "image/png"),
            ImageBlock.from_base64("image/png", IMAGE),
        ),
        (
            _blob("file:///a.png", "IMAGE/PNG ; name=x"),
            ImageBlock.from_base64("IMAGE/PNG ; name=x", IMAGE),
        ),
        (
            _blob("file:///a.mp3", "audio/mpeg"),
            AudioBlock.from_base64("audio/mpeg", IMAGE),
        ),
        (
            _blob("file:///a.mp4", "video/mp4"),
            VideoBlock.from_base64("video/mp4", IMAGE),
        ),
        (
            _blob("file:///a.pdf", "application/pdf", PDF),
            DocumentBlock.from_base64("application/pdf", PDF),
        ),
        (
            _blob("file:///a.csv", "text/csv; charset=utf-8"),
            DocumentBlock.from_base64("text/csv; charset=utf-8", IMAGE),
        ),
    ],
    ids=[
        "text",
        "image",
        "audio",
        "text-resource",
        "blob-image",
        "blob-image-uppercase-with-parameter",
        "blob-audio",
        "blob-video",
        "blob-pdf",
        "blob-csv",
    ],
)
def test_content_item_becomes_block(item: Any, expected: Any) -> None:
    assert utils.to_content_block(item) == expected


def test_resource_link_becomes_json_text() -> None:
    link = ResourceLink(type="resource_link", uri="file:///report.txt", name="report")

    block = utils.to_content_block(link)

    assert isinstance(block, TextBlock)
    data = json.loads(block.text)
    assert data["uri"] == "file:///report.txt"
    assert data["name"] == "report"


@pytest.mark.parametrize("mime_type", [None, "", "   "])
def test_blob_without_media_type_is_rejected(mime_type: str | None) -> None:
    with pytest.raises(ValueError) as error:
        utils.to_content_block(_blob("file:///report.bin", mime_type))

    assert str(error.value) == (
        "An embedded MCP blob resource has no media type (mimeType)."
    )


def test_tool_call_returns_blocks_in_order() -> None:
    result = CallToolResult(
        content=[
            _text("before"),
            _image(),
            _text("between"),
            AudioContent(type="audio", data=AUDIO, mimeType="audio/wav"),
            _blob("file:///report.pdf", "application/pdf", PDF),
            _blob("file:///chart.png", "image/png; name=chart"),
            EmbeddedResource(
                type="resource",
                resource=TextResourceContents(uri="file:///notes.txt", text="notes"),
            ),
        ],
        isError=False,
    )

    assert _call_tool(result) == ToolResponse.success(
        [
            TextBlock(text="before"),
            ImageBlock.from_base64("image/png", IMAGE),
            TextBlock(text="between"),
            AudioBlock.from_base64("audio/wav", AUDIO),
            DocumentBlock.from_base64("application/pdf", PDF),
            ImageBlock.from_base64("image/png; name=chart", IMAGE),
            TextBlock(text="notes"),
        ]
    )


def test_text_only_result_is_plain_text() -> None:
    response = _call_tool(CallToolResult(content=[_text("a"), _text("b")]))

    assert response.blocks == (TextBlock(text="a"), TextBlock(text="b"))
    assert response.get_text() == "ab"


def test_tool_error_reports_text_and_leaves_out_media() -> None:
    result = CallToolResult(
        content=[
            _text("business failure"),
            _image(),
            _blob("file:///report.bin", None),
            _text("try again later"),
        ],
        isError=True,
    )

    with pytest.raises(RuntimeError) as error:
        _call_server(result)
    assert str(error.value) == (
        "MCP tool 'lookup' returned an error: business failure\ntry again later"
    )

    response = _call_tool(result)
    assert response.is_error()
    assert response.error_message == (
        "Error calling MCP tool 'lookup': "
        "MCP tool 'lookup' returned an error: business failure\ntry again later"
    )
    assert response.blocks == (TextBlock(text=response.error_message),)


def test_blob_without_media_type_fails_the_call() -> None:
    response = _call_tool(CallToolResult(content=[_blob("file:///report.bin", None)]))

    assert response.is_error()
    assert response.blocks == (TextBlock(text="Error calling MCP tool 'lookup'."),)
    assert response.error_message == (
        "An embedded MCP blob resource has no media type (mimeType)."
    )


def test_image_result_fails_text_only_provider() -> None:
    response = _call_tool(CallToolResult(content=[_image()]))
    message = ChatMessage.tool(ToolResultBlock(call_id="call", blocks=response.blocks))
    connection = WatsonxChatModelConnection(
        url="https://us-south.ml.cloud.ibm.com",
        api_key="fake-key",
        project_id="fake-project",
    )

    with pytest.raises(UnsupportedContentBlockError) as error:
        connection.chat([message], model="m")

    assert str(error.value) == (
        "IBM watsonx.ai cannot send an image block (image/png, base64 source): "
        "this integration sends text only."
    )
