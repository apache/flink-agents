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
"""Guard against false positives in the checkpoint recovery verdict."""

from flink_agentic_streams.e2e_tests.e2e_tests_integration.checkpoint_recovery_agent import (
    _KNOWN_BLOB,
    _STRUCTURED_TRANSCRIPT_FIELD,
    _blob_matches,
    _structured_transcript,
)


def test_recovery_requires_the_original_bytes_type() -> None:
    # A bytearray compares equal even when the bridge changed the type.
    assert _blob_matches(_KNOWN_BLOB)
    assert not _blob_matches(bytearray(_KNOWN_BLOB))


def test_recovery_requires_structured_output() -> None:
    # Plain response text can contain every marker even if the schema was lost.
    assert _structured_transcript({_STRUCTURED_TRANSCRIPT_FIELD: "joined"}) == "joined"
    assert _structured_transcript("joined") is None
