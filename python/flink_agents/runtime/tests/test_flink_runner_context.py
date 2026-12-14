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
from typing import Any
from unittest.mock import Mock

from flink_agents.api.events.event import Event
from flink_agents.api.memory_reference import MemoryRef
from flink_agents.api.runner_context import RunnerContext
from flink_agents.runtime.flink_runner_context import FlinkRunnerContext


def test_action_config_follows_resource_scope_across_task_switches() -> None:
    """A chat inside a child graph uses the child config, then restores root config."""
    ctx = FlinkRunnerContext.__new__(FlinkRunnerContext)
    java_context = Mock()
    java_context.getActionName.return_value = "chat_model_action"
    ctx._j_runner_context = java_context
    root_plan, child_plan = Mock(), Mock()
    root_plan.get_action_config.return_value = {"model": "root"}
    root_plan.get_action_config_value.return_value = "root"
    child_plan.get_action_config.return_value = {"model": "child"}
    child_plan.get_action_config_value.return_value = "child"
    ctx._FlinkRunnerContext__agent_plan = root_plan
    ctx._FlinkRunnerContext__scoped_resource_caches = {
        "child-json": (child_plan, Mock())
    }

    for scope, expected in [(None, "root"), ("child-json", "child"), (None, "root")]:
        java_context.getActiveScopePlanJson.return_value = scope
        assert ctx.action_config == {"model": expected}
        assert ctx.get_action_config_value("model") == expected

    child_plan.get_action_config.assert_called_once_with("chat_model_action")
    child_plan.get_action_config_value.assert_called_once_with(
        action_name="chat_model_action", key="model"
    )


class _FakeJavaMemoryRef:
    def __init__(self, path: str) -> None:
        self._path = path

    def getPath(self) -> str:
        return self._path


class _FakeJavaSensoryMemory:
    def __init__(self) -> None:
        self.values: dict[str, Any] = {}

    def set(self, path: str, value: Any) -> _FakeJavaMemoryRef:
        self.values[path] = value
        return _FakeJavaMemoryRef(path)


class _FakeJavaRunnerContext:
    def __init__(self) -> None:
        self.sensory_memory = _FakeJavaSensoryMemory()
        self.sent_event_json: str | None = None

    def getSensoryMemory(self) -> _FakeJavaSensoryMemory:
        return self.sensory_memory

    def sendEventJson(self, event_json: str) -> None:
        self.sent_event_json = event_json


def _bridge_context() -> tuple[FlinkRunnerContext, _FakeJavaRunnerContext]:
    java_context = _FakeJavaRunnerContext()
    ctx = FlinkRunnerContext.__new__(FlinkRunnerContext)
    ctx._j_runner_context = java_context
    return ctx, java_context


def test_send_event_offloads_attachments_before_forwarding() -> None:
    ctx, java_context = _bridge_context()
    payload = {"value": "original"}
    event = Event(type="AttachmentStep", attachments={"payload": payload})

    ctx.send_event(event)

    attachment = event.get_attachment("payload")
    assert isinstance(attachment, MemoryRef)
    assert java_context.sensory_memory.values[attachment.path] == payload
    assert java_context.sent_event_json is not None
    forwarded_event = Event.from_json(java_context.sent_event_json)
    assert forwarded_event.get_attachment("payload") == attachment


def test_send_event_preserves_identity_and_payload() -> None:
    ctx, java_context = _bridge_context()

    event = Event(type="result", attributes={"source": "user"})
    ctx.send_event(event)

    assert java_context.sent_event_json is not None
    forwarded = Event.from_json(java_context.sent_event_json)
    assert forwarded.id == event.id
    assert forwarded.get_type() == event.get_type()
    assert forwarded.get_attr("source") == "user"


# Java SubagentResult JSON uses string object keys and preserves nested nulls.
_SUBAGENT_RESULT_JSON = (
    '{"success":true,"result":[{"1":"answer","nested":{"7":[1,null]},'
    '"absent":null}],"errorMessage":null}'
)


def test_subgraph_future_decodes_internal_payload():
    from flink_agents.runtime.subgraph_future import SubgraphFuture
    from flink_agents.runtime.tests.future_test_utils import (
        RuntimeContext,
        SubgraphBridge,
    )
    from flink_agents.runtime.tests.test_flink_runner_context_reconcilable import (
        _close_runner_context,
    )
    from flink_agents.runtime.tests.test_subagent_executor import _run

    bridge = SubgraphBridge()
    ctx = RuntimeContext(bridge)
    try:
        bridge.responses["session#call"] = _SUBAGENT_RESULT_JSON
        result = _run(SubgraphFuture.subagent(ctx, "scope", "session", "call", "hello"))
        assert result.success
        assert result.error_message is None
        assert result.result == [
            {"1": "answer", "nested": {"7": [1, None]}, "absent": None}
        ]
    finally:
        _close_runner_context(ctx)
        RuntimeContext.instances.remove(ctx)


class _FakeEmbeddingResult:
    def __init__(self, embeddings: list[list[float]]) -> None:
        self._embeddings = embeddings

    def getEmbeddings(self) -> list[list[float]]:
        return self._embeddings

    def getTokenUsage(self) -> None:
        return None


class _FakeJavaEmbeddingConnection:
    def __init__(self, vector: list[float]) -> None:
        self._vector = vector
        self.metric_group: Any = None

    def setMetricGroup(self, metric_group: Any) -> None:
        self.metric_group = metric_group

    def embed(self, text: str, kwargs: dict[str, Any]) -> _FakeEmbeddingResult:
        return _FakeEmbeddingResult([self._vector])


class _ScopedJavaAdapter:
    def __init__(self, resources: dict[tuple[str, str], Any]) -> None:
        self._resources = resources

    def getResource(self, name: str, type_value: str) -> Any:
        key = (name, type_value)
        if key not in self._resources:
            msg = f"Resource not found: {name} of type {type_value}"
            raise KeyError(msg)
        return self._resources[key]


class _ScopedJavaRunnerContext:
    def __init__(
        self,
        plan_adapters: dict[str | None, Any],
    ) -> None:
        self._plan_adapters = plan_adapters
        self.active_plan_json: str | None = None

    def checkMailboxThread(self) -> None:
        pass

    def getActionMetricGroup(self) -> None:
        return None

    def getActionName(self) -> str:
        return "child_action"

    def getActiveScopePlanJson(self) -> str | None:
        return self.active_plan_json

    def getActiveScopeJavaResourceAdapter(self) -> Any:
        return self._plan_adapters[self.active_plan_json]


def _java_embedding_conn_provider(name: str) -> Any:
    from flink_agents.api.resource import JavaResourceDescriptor, ResourceType
    from flink_agents.plan.resource_provider import JavaResourceProvider

    return JavaResourceProvider.get(
        name,
        JavaResourceDescriptor(clazz="org.apache.flink.agents.TestConn"),
        ResourceType.EMBEDDING_MODEL_CONNECTION,
    )


def test_subagent_java_resource_resolution_overrides_and_inherits() -> None:
    """Child actions resolve child-only and overridden Java resources, plus root ones."""
    from concurrent.futures import ThreadPoolExecutor

    from flink_agents.api.resource import ResourceType
    from flink_agents.plan.agent_plan import AgentPlan
    from flink_agents.plan.configuration import AgentConfiguration

    root_conn = _FakeJavaEmbeddingConnection([1.0])
    root_shared = _FakeJavaEmbeddingConnection([3.0])
    child_conn = _FakeJavaEmbeddingConnection([2.0])
    child_only = _FakeJavaEmbeddingConnection([4.0])
    kind = ResourceType.EMBEDDING_MODEL_CONNECTION

    root_plan = AgentPlan(
        actions={},
        resource_providers={
            kind: {
                "conn": _java_embedding_conn_provider("conn"),
                "shared": _java_embedding_conn_provider("shared"),
            }
        },
        agent_name="root",
        config=AgentConfiguration(),
    )
    child_plan = AgentPlan(
        actions={},
        resource_providers={
            kind: {
                "conn": _java_embedding_conn_provider("conn"),
                "child_only": _java_embedding_conn_provider("child_only"),
            }
        },
        agent_name="child",
        config=AgentConfiguration(),
    )
    child_json = child_plan.model_dump_json()

    root_adapter = _ScopedJavaAdapter(
        {("conn", kind.value): root_conn, ("shared", kind.value): root_shared}
    )
    child_adapter = _ScopedJavaAdapter(
        {
            ("conn", kind.value): child_conn,
            ("child_only", kind.value): child_only,
            ("shared", kind.value): root_shared,
        }
    )
    j_ctx = _ScopedJavaRunnerContext({None: root_adapter, child_json: child_adapter})
    executor = ThreadPoolExecutor(max_workers=1)
    ctx = FlinkRunnerContext(j_ctx, root_plan.model_dump_json(), executor, root_adapter)
    try:
        j_ctx.active_plan_json = child_json
        assert ctx.has_resource("child_only", kind) is True
        assert ctx.get_resource("child_only", kind).embed("hello").embeddings == [[4.0]]
        assert ctx.get_resource("conn", kind).embed("hello").embeddings == [[2.0]]
        assert ctx.get_resource("shared", kind).embed("hello").embeddings == [[3.0]]

        j_ctx.active_plan_json = None
        assert ctx.get_resource("conn", kind).embed("hello").embeddings == [[1.0]]
        assert ctx.has_resource("child_only", kind) is False
    finally:
        ctx.close()
        executor.shutdown(wait=True)


def _noop_child_action(event: Event, ctx: RunnerContext) -> None:
    pass


def test_scoped_preinit_and_action_config_bind_child_java_adapter() -> None:
    """MCP init, eager materialization, and action_config all preserve the child adapter."""
    from concurrent.futures import ThreadPoolExecutor

    from flink_agents.api.resource import ResourceType
    from flink_agents.plan.actions.action import Action
    from flink_agents.plan.agent_plan import AgentPlan
    from flink_agents.plan.configuration import AgentConfiguration
    from flink_agents.plan.function import PythonFunction
    from flink_agents.runtime.flink_runner_context import (
        eager_materialize,
        initialize_mcp_scope,
    )

    kind = ResourceType.EMBEDDING_MODEL_CONNECTION
    root_plan = AgentPlan(
        actions={}, resource_providers={}, config=AgentConfiguration()
    )
    child_plan = AgentPlan(
        actions={
            "child_action": Action(
                name="child_action",
                exec=PythonFunction(module=__name__, qualname="_noop_child_action"),
                trigger_conditions=["flink_agents.api.events.event.InputEvent"],
                config={"scope": "child"},
            )
        },
        resource_providers={kind: {"conn": _java_embedding_conn_provider("conn")}},
        agent_name="child",
        config=AgentConfiguration(),
    )
    child_json = child_plan.model_dump_json()

    for entry_mode in ("initialize_mcp_scope", "eager_materialize", "action_config"):
        root_adapter = _ScopedJavaAdapter(
            {("conn", kind.value): _FakeJavaEmbeddingConnection([1.0])}
        )
        child_adapter = _ScopedJavaAdapter(
            {("conn", kind.value): _FakeJavaEmbeddingConnection([2.0])}
        )
        j_ctx = _ScopedJavaRunnerContext(
            {None: root_adapter, child_json: child_adapter}
        )
        executor = ThreadPoolExecutor(max_workers=1)
        ctx = FlinkRunnerContext(
            j_ctx, root_plan.model_dump_json(), executor, root_adapter
        )
        try:
            if entry_mode == "initialize_mcp_scope":
                initialize_mcp_scope(ctx, child_json, child_adapter)
                j_ctx.active_plan_json = child_json
            elif entry_mode == "eager_materialize":
                eager_materialize(ctx, kind.value, child_json, child_adapter)
                j_ctx.active_plan_json = child_json
            else:
                j_ctx.active_plan_json = child_json
                assert ctx.action_config == {"scope": "child"}

            assert ctx.get_resource("conn", kind).embed("hello").embeddings == [[2.0]]
        finally:
            ctx.close()
            executor.shutdown(wait=True)
