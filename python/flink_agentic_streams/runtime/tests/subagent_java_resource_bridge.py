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
################################################################################
"""Fixtures for the real Pemja sub-agent Java resource resolution test."""

from flink_agentic_streams.api.events.event import Event, OutputEvent
from flink_agentic_streams.api.resource import ResourceType
from flink_agentic_streams.api.runner_context import RunnerContext

RESOURCE_NAMES = ("conn", "child_only", "shared")


def child_action(event: Event, ctx: RunnerContext) -> None:
    """Resolve Java resources from an internal child's Python action.

    ``conn`` is declared by both the root and the child, ``child_only`` only by
    the child, and ``shared`` only by the root. Each Java connection embeds to
    the value it was declared with, so the output names the declaration that
    the child's Python resource cache actually resolved.
    """
    kind = ResourceType.EMBEDDING_MODEL_CONNECTION
    resolved = [
        f"{name}={ctx.get_resource(name, kind).embed('probe').embeddings[0]:g}"
        for name in RESOURCE_NAMES
    ]
    ctx.send_event(OutputEvent(output=",".join(resolved)))
