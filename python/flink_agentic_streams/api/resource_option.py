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
"""Typed declarations for Resource initialization parameters."""

from typing import TypeVar, final

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.configuration import ConfigOption
from flink_agentic_streams.api.stability import stable

T = TypeVar("T")


@stable(since=V1_0_0)
@final
class ResourceOption(ConfigOption[T]):
    """A typed initialization parameter of a Resource."""
