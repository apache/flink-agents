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

import pytest
from pydantic import BaseModel, PydanticUndefinedAnnotation

from flink_agentic_streams.api.agents.types import OutputSchema


class _IncompleteAnswer(BaseModel):
    # A validator local with this name must not resolve the reference.
    value: "schema"  # noqa: F821


def test_unresolved_reference_fails_at_construction() -> None:
    with pytest.raises(PydanticUndefinedAnnotation) as error:
        OutputSchema(output_schema=_IncompleteAnswer)
    assert error.value.name == "schema"


def test_unresolved_reference_fails_when_loading_a_saved_schema() -> None:
    with pytest.raises(PydanticUndefinedAnnotation) as error:
        OutputSchema.model_validate(
            {"output_schema": {"module": __name__, "class": "_IncompleteAnswer"}}
        )
    assert error.value.name == "schema"
