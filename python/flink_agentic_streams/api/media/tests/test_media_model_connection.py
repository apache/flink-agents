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
from flink_agentic_streams.api.media import BaseMediaModelConnection
from flink_agentic_streams.api.resource import Resource, ResourceType


def test_connection_resource_type_and_lifecycle() -> None:
    assert (
        BaseMediaModelConnection.resource_type() is ResourceType.MEDIA_MODEL_CONNECTION
    )
    assert ResourceType.MEDIA_MODEL_CONNECTION.value == "media_model_connection"
    connection = BaseMediaModelConnection()
    assert isinstance(connection, Resource)
    connection.open()
    connection.close()
