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
from typing import Any

from mcp import types

from flink_agents.api.chat_message import (
    AudioBlock,
    DataContentBlock,
    DocumentBlock,
    ImageBlock,
    TextBlock,
    VideoBlock,
)

# Not every supported mcp release defines AudioContent.
_AUDIO_CONTENT = getattr(types, "AudioContent", None)


def to_content_block(content_item: Any) -> DataContentBlock:
    """Convert a single MCP content item to a content block.

    Text and embedded text resources become text blocks. Images and audio become
    media blocks with the item's media type. An embedded blob becomes an image,
    audio, video or document block, chosen by its media type. Any other item,
    such as a resource link, becomes a text block holding the item as JSON.

    Args:
        content_item: A single MCP content item (TextContent, ImageContent, etc.)

    Returns:
        The content block for the item.

    Raises:
        ValueError: If an embedded blob resource has no media type.
    """
    if isinstance(content_item, types.TextContent):
        return TextBlock(text=content_item.text)
    if isinstance(content_item, types.ImageContent):
        return ImageBlock.from_base64(content_item.mimeType, content_item.data)
    if _AUDIO_CONTENT is not None and isinstance(content_item, _AUDIO_CONTENT):
        return AudioBlock.from_base64(content_item.mimeType, content_item.data)
    if isinstance(content_item, types.EmbeddedResource):
        resource = content_item.resource
        if isinstance(resource, types.TextResourceContents):
            return TextBlock(text=resource.text)
        if isinstance(resource, types.BlobResourceContents):
            return _to_media_block(resource.mimeType, resource.blob)
    return TextBlock(
        text=json.dumps(content_item.model_dump(mode="json"), ensure_ascii=False)
    )


def _to_media_block(mime_type: str | None, data: str) -> DataContentBlock:
    """Choose the media block for an embedded blob by the essence of its media type."""
    if mime_type is None or not mime_type.strip():
        msg = "An embedded MCP blob resource has no media type (mimeType)."
        raise ValueError(msg)
    essence = mime_type.split(";", 1)[0].strip().lower()
    if essence.startswith("image/"):
        return ImageBlock.from_base64(mime_type, data)
    if essence.startswith("audio/"):
        return AudioBlock.from_base64(mime_type, data)
    if essence.startswith("video/"):
        return VideoBlock.from_base64(mime_type, data)
    return DocumentBlock.from_base64(mime_type, data)
