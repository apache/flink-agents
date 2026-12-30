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
"""Decode flat structured chat responses using the declared PyFlink field types."""

import json
import math
import re
import struct
from datetime import datetime
from decimal import Decimal
from typing import Any, NoReturn

from pyflink.common import Row
from pyflink.common.time import Instant
from pyflink.common.typeinfo import BasicType, BasicTypeInfo, RowTypeInfo

_INTEGER_BITS = {
    BasicType.BYTE: 8,
    BasicType.SHORT: 16,
    BasicType.INT: 32,
    BasicType.LONG: 64,
}
# datetime only retains microseconds. Parse the fractional part separately.
_INSTANT = re.compile(
    r"([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})"
    r"(?:\.([0-9]{1,9}))?(Z|[+-](?:(?:0[0-9]|1[0-7]):[0-5][0-9]|18:00))",
    re.IGNORECASE,
)


def _parse_instant(text: str) -> Instant:
    match = _INSTANT.fullmatch(text)
    if not match:
        raise ValueError
    date_time, fraction, offset = match.groups()
    if offset.upper() == "Z":
        offset = "+00:00"
    seconds = int(datetime.fromisoformat(date_time + offset).timestamp())
    return Instant(seconds, int((fraction or "").ljust(9, "0")))


def _convert(value: Any, kind: BasicType) -> Any:
    if value is None:
        return None
    if kind == BasicType.BOOLEAN and isinstance(value, bool):
        return value
    if isinstance(value, str):
        # JSON escapes can leave unpaired surrogates. Reject them while the
        # model response can still be retried or escalated, before event encoding.
        value.encode("utf-8")
        if kind == BasicType.STRING:
            return value
        if kind == BasicType.CHAR and len(value) == 1 and ord(value) <= 0xFFFF:
            return value
        if kind == BasicType.INSTANT:
            return _parse_instant(value)
    # bool is a subclass of int. A JSON boolean is never a number.
    if isinstance(value, bool) or not isinstance(value, int | Decimal):
        raise TypeError
    if isinstance(value, int):
        if kind == BasicType.BIG_INT:
            return value
        if kind in _INTEGER_BITS:
            limit = 1 << (_INTEGER_BITS[kind] - 1)
            if -limit <= value < limit:
                return value
    if kind == BasicType.BIG_DEC:
        return Decimal(value)
    if kind in (BasicType.FLOAT, BasicType.DOUBLE):
        number = float(value)
        if kind == BasicType.FLOAT:
            number = struct.unpack("!f", struct.pack("!f", number))[0]
        if math.isfinite(number):
            return number
    raise ValueError


def _reject_constant(_: str) -> NoReturn:
    msg = "Non-finite numbers are not valid JSON."
    raise ValueError(msg)


def json_to_row(text: str, schema: RowTypeInfo) -> Row:
    """Read one JSON object, preserving decimal precision and schema order."""
    obj = json.loads(text, parse_float=Decimal, parse_constant=_reject_constant)
    if not isinstance(obj, dict):
        msg = "Expected a JSON object for the row output schema."
        raise json.JSONDecodeError(msg, text, 0)
    fields = {}
    for name, field_type in zip(
        schema.get_field_names(), schema.get_field_types(), strict=True
    ):
        if name not in obj:
            msg = f"Model output is missing required field '{name}'."
            raise ValueError(msg)
        if not isinstance(field_type, BasicTypeInfo):
            msg = f"Unsupported row output type for field '{name}'."
            raise TypeError(msg)
        kind = field_type._basic_type
        try:
            fields[name] = _convert(obj[name], kind)
        except (TypeError, ValueError, OverflowError) as exc:
            msg = f"Invalid value for field '{name}' of type {kind.value}."
            raise ValueError(msg) from exc
    return Row(**fields)
