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
from unittest.mock import MagicMock

import pytest

from flink_agentic_streams.runtime.flink_runner_context import FlinkRunnerContext


def _create_context() -> tuple[FlinkRunnerContext, MagicMock, MagicMock]:
    ctx = FlinkRunnerContext.__new__(FlinkRunnerContext)
    ltm = MagicMock()
    resource_cache = MagicMock()
    ctx._FlinkRunnerContext__ltm = ltm
    ctx._FlinkRunnerContext__resource_cache = resource_cache
    ctx._FlinkRunnerContext__scoped_resource_caches = {}
    return ctx, ltm, resource_cache


def test_close_releases_long_term_memory_and_resource_cache_once() -> None:
    ctx, ltm, resource_cache = _create_context()

    ctx.close()
    ctx.close()

    ltm.close.assert_called_once_with()
    resource_cache.close.assert_called_once_with()
    assert ctx.long_term_memory is None


def test_close_clears_long_term_memory_before_logical_cleanup() -> None:
    ctx, ltm, resource_cache = _create_context()
    ltm.close.side_effect = RuntimeError("logical close failed")

    with pytest.raises(RuntimeError, match="logical close failed"):
        ctx.close()

    assert ctx.long_term_memory is None
    resource_cache.close.assert_called_once_with()
    ctx.close()
    ltm.close.assert_called_once_with()
    resource_cache.close.assert_called_once_with()


def test_close_preserves_first_failure_when_both_cleanups_fail(
    caplog: pytest.LogCaptureFixture,
) -> None:
    ctx, ltm, resource_cache = _create_context()
    ltm_failure = RuntimeError("logical close failed")
    resource_cache_failure = RuntimeError("resource cache close failed")
    ltm.close.side_effect = ltm_failure
    resource_cache.close.side_effect = resource_cache_failure

    with pytest.raises(RuntimeError, match="logical close failed") as exc_info:
        ctx.close()

    assert exc_info.value is ltm_failure
    assert "Suppressed failure closing runner context resource cache." in caplog.text
    assert "resource cache close failed" in caplog.text

    ctx.close()
    ltm.close.assert_called_once_with()
    resource_cache.close.assert_called_once_with()


def test_close_does_not_demote_system_exit_behind_an_earlier_failure() -> None:
    ctx, ltm, resource_cache = _create_context()
    ltm.close.side_effect = RuntimeError("logical close failed")
    system_exit = SystemExit("resource cache close interrupted")
    resource_cache.close.side_effect = system_exit

    with pytest.raises(SystemExit) as exc_info:
        ctx.close()

    assert exc_info.value is system_exit


def test_close_releases_each_child_once_before_the_root() -> None:
    ctx, _, root = _create_context()
    order = []
    for scope in ("a#1", "b#2"):
        child = MagicMock()
        child.close.side_effect = lambda name=scope: order.append(name)
        ctx._FlinkRunnerContext__scoped_resource_caches[scope] = (None, child)
    root.close.side_effect = lambda: order.append("root")

    ctx.close()
    ctx.close()

    assert sorted(order[:-1]) == ["a#1", "b#2"]
    assert order[-1] == "root"
    assert ctx._FlinkRunnerContext__scoped_resource_caches == {}


def test_long_term_memory_is_bound_after_cache_initialization(monkeypatch) -> None:
    from flink_agentic_streams.plan.agent_plan import AgentPlan
    from flink_agentic_streams.plan.configuration import AgentConfiguration
    from flink_agentic_streams.runtime import flink_runner_context as runtime

    plan = AgentPlan(
        actions={},
        resource_providers={},
        agent_name="agent",
        config=AgentConfiguration(),
    )
    memory = MagicMock()
    initialize = MagicMock(return_value=memory)
    monkeypatch.setattr(runtime, "_init_long_term_memory", initialize)
    ctx = runtime.create_flink_runner_context(
        MagicMock(), plan.model_dump_json(), MagicMock(), MagicMock()
    )
    try:
        initialize.assert_not_called()
        assert runtime.initialize_long_term_memory(ctx, "job") is memory
        initialize.assert_called_once_with(ctx, "job")
        assert ctx.long_term_memory is memory
    finally:
        ctx.close()
    memory.close.assert_called_once_with()
