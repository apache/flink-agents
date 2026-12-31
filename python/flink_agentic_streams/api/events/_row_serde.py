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
"""Encode PyFlink rows in event JSON and restore them without a RowTypeInfo."""

from decimal import Decimal
from typing import Any

from pyflink.common import Row
from pyflink.common.time import Instant

from flink_agentic_streams.api.stability import internal


@internal
def serialize_row(row: Row) -> dict[str, Any]:
    """Keep the original row format and tag only values JSON cannot distinguish."""
    values = list(row)
    value_types = {}
    for i, value in enumerate(values):
        if isinstance(value, Decimal):
            value_types[str(i)] = "BigDecimal"
            values[i] = str(value)
        elif isinstance(value, Instant):
            value_types[str(i)] = "Instant"
            values[i] = [value.seconds, value.nanos]

    result: dict[str, Any] = {"type": "Row", "values": values}
    if value_types:
        result["value_types"] = value_types
    if getattr(row, "_fields", None):
        result["fields"] = list(row._fields)
    return result


def _deserialize_row(data: dict[str, Any]) -> Row:
    values = restore_rows(data["values"])
    value_types = data.get("value_types")
    if isinstance(value_types, dict):
        values = list(values)
        for i, value in enumerate(values):
            kind = value_types.get(str(i))
            if kind == "BigDecimal":
                values[i] = Decimal(value)
            elif kind == "Instant":
                seconds, nanos = value
                values[i] = Instant(seconds, nanos)

    fields = data.get("fields")
    if fields:
        return Row(**dict(zip(fields, values, strict=False)))
    return Row(*values)


@internal
def restore_rows(data: Any) -> Any:
    """Restore rows in an event attribute, including rows inside maps and lists."""
    if isinstance(data, dict):
        if data.get("type") == "Row" and "values" in data:
            return _deserialize_row(data)
        return {key: restore_rows(value) for key, value in data.items()}
    if isinstance(data, list):
        return [restore_rows(item) for item in data]
    return data
