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
"""Key-set checks of the resource option parity script, without a PyFlink gateway.

Collection is replaced with plain dictionaries, so these tests cover the
``python_only`` handling of ``assert_resource_options_match_java`` before any
per-option comparison reaches Java objects.
"""

from typing import Any

import pytest

from flink_agents.plan.tests.compatibility import (
    check_java_python_resource_options_parity as parity,
)


def _stub_collected(
    monkeypatch: pytest.MonkeyPatch,
    python_options: dict[str, Any],
    java_options: dict[str, Any],
) -> None:
    monkeypatch.setattr(
        parity, "collect_python_config_options", lambda _cls: python_options
    )
    monkeypatch.setattr(
        parity, "collect_java_config_options", lambda _cls, _jvm: java_options
    )
    # Skip the per-option metadata comparison; these tests cover key sets only.
    monkeypatch.setattr(parity, "ResourceOption", object)
    monkeypatch.setattr(
        parity, "assert_python_option_matches_java", lambda *_args: None
    )


class _JavaOption:
    """Stand-in for a Py4J ResourceOption declaration."""

    class _Class:
        def getName(self) -> str:
            return "org.apache.flink.agents.api.configuration.ResourceOption"

    def getClass(self) -> "_JavaOption._Class":
        return self._Class()


class _PythonOption:
    def get_key(self) -> str:
        return "key"

    def get_type(self) -> type:
        return str

    def get_default_value(self) -> None:
        return None

    def get_description(self) -> str:
        return ""

    def is_required(self) -> bool:
        return False

    def get_constraint(self) -> None:
        return None


def _check(python_only: frozenset[str]) -> None:
    parity.assert_resource_options_match_java(
        _PythonOption, object(), None, {}, python_only=python_only
    )


def test_python_only_option_is_skipped(monkeypatch: pytest.MonkeyPatch) -> None:
    _stub_collected(
        monkeypatch,
        {"HOST": _PythonOption(), "TIMEOUT": _PythonOption()},
        {"HOST": _JavaOption()},
    )
    _check(frozenset({"TIMEOUT"}))


def test_python_only_option_declared_in_java_fails(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _stub_collected(
        monkeypatch,
        {"HOST": _PythonOption(), "TIMEOUT": _PythonOption()},
        {"HOST": _JavaOption(), "TIMEOUT": _JavaOption()},
    )
    with pytest.raises(AssertionError):
        _check(frozenset({"TIMEOUT"}))


def test_python_only_option_missing_from_python_fails(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _stub_collected(monkeypatch, {"HOST": _PythonOption()}, {"HOST": _JavaOption()})
    with pytest.raises(AssertionError):
        _check(frozenset({"TIMEOUT"}))


@pytest.mark.parametrize(
    ("python_keys", "java_keys"),
    [
        # A second Python-only option that is not listed.
        ({"HOST", "TIMEOUT", "EXTRA"}, {"HOST"}),
        # A Java-only option.
        ({"HOST", "TIMEOUT"}, {"HOST", "EXTRA"}),
        # A renamed option.
        ({"HOST", "TIMEOUT"}, {"BASE_URL"}),
    ],
    ids=["unlisted-python-only", "java-only", "renamed"],
)
def test_key_mismatch_outside_python_only_fails(
    monkeypatch: pytest.MonkeyPatch, python_keys: set[str], java_keys: set[str]
) -> None:
    _stub_collected(
        monkeypatch,
        {key: _PythonOption() for key in python_keys},
        {key: _JavaOption() for key in java_keys},
    )
    with pytest.raises(AssertionError):
        _check(frozenset({"TIMEOUT"}))


def test_without_python_only_key_sets_must_match(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    _stub_collected(
        monkeypatch,
        {"HOST": _PythonOption(), "TIMEOUT": _PythonOption()},
        {"HOST": _JavaOption()},
    )
    with pytest.raises(AssertionError):
        _check(frozenset())
