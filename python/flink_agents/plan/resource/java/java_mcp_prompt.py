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
from typing_extensions import override

from flink_agents.plan.resource.java.java_resource_wrapper import JavaPrompt


class JavaMCPPrompt(JavaPrompt):
    """Prompt advertised by a Java MCP server.

    The Java resource cache owns the server and everything it advertises, so
    closing this Python wrapper must not close the Java instance underneath it.
    That is the only difference from ``JavaPrompt``, which closes what it wraps:
    discovery registers these wrappers in the Python cache, and the cache closes
    every resource when the scope shuts down.
    """

    @override
    def close(self) -> None:
        """Leave the Java instance to the Java cache."""
