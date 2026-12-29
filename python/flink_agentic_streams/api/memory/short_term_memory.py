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
from datetime import timedelta
from enum import Enum
from typing import Annotated

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.configuration import ConfigOption
from flink_agentic_streams.api.stability import Experimental, stable


@stable(since=V1_0_0)
class ShortTermMemoryTtlUpdate(Enum):
    """Update policy for short-term memory TTL."""

    ON_CREATE_AND_WRITE = "ON_CREATE_AND_WRITE"
    ON_READ_AND_WRITE = "ON_READ_AND_WRITE"


@stable(since=V1_0_0)
class ShortTermMemoryTtlVisibility(Enum):
    """Visibility policy for expired short-term memory state."""

    NEVER_RETURN_EXPIRED = "NEVER_RETURN_EXPIRED"
    RETURN_EXPIRED_IF_NOT_CLEANED_UP = "RETURN_EXPIRED_IF_NOT_CLEANED_UP"


@stable(since=V1_0_0)
class ShortTermMemoryOptions:
    """Configuration options for short-term memory."""

    SHORT_TERM_MEMORY_STATE_TTL = ConfigOption(
        key="short-term-memory.state-ttl",
        config_type=timedelta,
        default=timedelta(0),
        description=(
            "Short-term memory TTL. Non-positive values disable expiration. "
            "Positive values must be at least 1 ms and are truncated to "
            "milliseconds."
        ),
    )

    SHORT_TERM_MEMORY_STATE_TTL_UPDATE_TYPE = ConfigOption(
        key="short-term-memory.state-ttl.update-type",
        config_type=ShortTermMemoryTtlUpdate,
        default=ShortTermMemoryTtlUpdate.ON_READ_AND_WRITE,
        description=(
            "When TTL is enabled, refresh expiration on creation and writes "
            "(ON_CREATE_AND_WRITE), or also on reads (ON_READ_AND_WRITE)."
        ),
    )

    SHORT_TERM_MEMORY_STATE_TTL_VISIBILITY = ConfigOption(
        key="short-term-memory.state-ttl.visibility",
        config_type=ShortTermMemoryTtlVisibility,
        default=ShortTermMemoryTtlVisibility.NEVER_RETURN_EXPIRED,
        description=(
            "When TTL is enabled, never return expired state "
            "(NEVER_RETURN_EXPIRED), or allow it until cleanup "
            "(RETURN_EXPIRED_IF_NOT_CLEANED_UP)."
        ),
    )

    SNAPSHOT_ON_RUN_START: Annotated[ConfigOption[bool], Experimental(since=V1_0_0)] = (
        ConfigOption(
            key="short-term-memory.snapshot-on-run-start",
            config_type=bool,
            default=False,
            description=(
                "Attach a short-term memory value snapshot to agent_run started Trace "
                "Log records when agent_run is selected by trace-log.targets. "
                "Scanning short-term memory on each run start adds state-read "
                "overhead and refreshes TTL under ON_READ_AND_WRITE."
            ),
        )
    )
