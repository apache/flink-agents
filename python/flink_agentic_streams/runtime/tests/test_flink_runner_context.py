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

import pytest

from flink_agentic_streams.api.events.event import Event, InputEvent
from flink_agentic_streams.api.memory_reference import MemoryRef
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.runtime.flink_runner_context import FlinkRunnerContext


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
    ctx._FlinkRunnerContext__scoped_resource_caches = {"child#1": (child_plan, Mock())}

    for scope, expected in [(None, "root"), ("child#1", "child"), (None, "root")]:
        java_context.getActiveScopeName.return_value = scope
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

    def getActionName(self) -> str:
        return "answer"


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


@pytest.mark.parametrize(
    "event",
    [InputEvent(input=1), Event(type=InputEvent.EVENT_TYPE, attributes={"input": 1})],
)
def test_send_event_rejects_input_event(event: Event) -> None:
    ctx, java_context = _bridge_context()

    with pytest.raises(ValueError) as error:
        ctx.send_event(event)

    assert str(error.value) == (
        "Action 'answer' cannot send an InputEvent. The framework creates an "
        "InputEvent for each input record. To trigger another Action in the current "
        'run, send a custom Event instead, for example Event(type="retry").'
    )
    assert java_context.sent_event_json is None


# Java SubagentResult JSON uses string object keys and preserves nested nulls.
_SUBAGENT_RESULT_JSON = (
    '{"success":true,"result":[{"1":"answer","nested":{"7":[1,null]},'
    '"absent":null}],"errorMessage":null}'
)


def test_subgraph_future_decodes_internal_payload():
    from flink_agentic_streams.runtime.subgraph_future import SubgraphFuture
    from flink_agentic_streams.runtime.tests.future_test_utils import (
        RuntimeContext,
        SubgraphBridge,
    )
    from flink_agentic_streams.runtime.tests.test_flink_runner_context_reconcilable import (
        _close_runner_context,
    )
    from flink_agentic_streams.runtime.tests.test_subagent_executor import _run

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
    def __init__(self) -> None:
        self.active_scope: str | None = None

    def checkMailboxThread(self) -> None:
        pass

    def getActionMetricGroup(self) -> None:
        return None

    def getActionName(self) -> str:
        return "child_action"

    def getActiveScopeName(self) -> str | None:
        return self.active_scope


def _java_embedding_conn_provider(name: str) -> Any:
    from flink_agentic_streams.api.resource import JavaResourceDescriptor, ResourceType
    from flink_agentic_streams.plan.resource_provider import JavaResourceProvider

    return JavaResourceProvider.get(
        name,
        JavaResourceDescriptor(clazz="org.apache.flink.agenticstreams.TestConn"),
        ResourceType.EMBEDDING_MODEL_CONNECTION,
    )


def test_worker_lookup_reports_the_declaring_scope() -> None:
    from concurrent.futures import ThreadPoolExecutor

    from flink_agentic_streams.api.resource import ResourceType
    from flink_agentic_streams.plan.agent_plan import AgentPlan

    kind = ResourceType.EMBEDDING_MODEL_CONNECTION
    child = AgentPlan(
        actions={},
        agent_name="child",
        resource_providers={kind: {"conn": _java_embedding_conn_provider("conn")}},
    )
    runner = Mock()
    runner.canInitializeResources.return_value = False
    root = AgentPlan(actions={}, agent_name="root")
    ctx = FlinkRunnerContext(runner, root.model_dump_json(), Mock(), Mock())
    try:
        cache = ctx.initialize_resource_scope(
            "child#1", child.model_dump_json(), Mock()
        )
        lookup = cache.get_resource_context().get_resource
        with (
            ThreadPoolExecutor(max_workers=1) as worker,
            pytest.raises(
                RuntimeError,
                match="resource 'conn' of type EMBEDDING_MODEL_CONNECTION in scope 'child#1'",
            ),
        ):
            worker.submit(lookup, "conn", kind).result(timeout=5)
        runner.canInitializeResources.assert_called_once_with()
    finally:
        ctx.close()


def test_subagent_java_resource_resolution_overrides_and_inherits() -> None:
    """Child actions resolve child-only and overridden Java resources, plus root ones."""
    from concurrent.futures import ThreadPoolExecutor

    from flink_agentic_streams.api.resource import ResourceType
    from flink_agentic_streams.plan.actions.action import Action
    from flink_agentic_streams.plan.agent_plan import AgentPlan
    from flink_agentic_streams.plan.configuration import AgentConfiguration
    from flink_agentic_streams.plan.function import PythonFunction
    from flink_agentic_streams.runtime.flink_runner_context import (
        eager_materialize,
        initialize_resource_scope,
    )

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
        actions={
            "child_action": Action(
                name="child_action",
                exec=PythonFunction(module=__name__, qualname="_noop_child_action"),
                trigger_conditions=["flink_agentic_streams.api.events.event.InputEvent"],
                config={"scope": "child"},
            )
        },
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
    j_ctx = _ScopedJavaRunnerContext()
    executor = ThreadPoolExecutor(max_workers=1)
    ctx = FlinkRunnerContext(j_ctx, root_plan.model_dump_json(), executor, root_adapter)
    try:
        initialize_resource_scope(ctx, "child#1", child_json, child_adapter)
        assert eager_materialize(ctx, kind.value, "child#1") == {}

        j_ctx.active_scope = "child#1"
        assert ctx.action_config == {"scope": "child"}
        assert ctx.has_resource("child_only", kind) is True
        assert ctx.get_resource("child_only", kind).embed("hello").embeddings == [[4.0]]
        assert ctx.get_resource("conn", kind).embed("hello").embeddings == [[2.0]]
        assert ctx.get_resource("shared", kind).embed("hello").embeddings == [[3.0]]

        j_ctx.active_scope = None
        assert ctx.get_resource("conn", kind).embed("hello").embeddings == [[1.0]]
        assert ctx.has_resource("child_only", kind) is False
    finally:
        ctx.close()
        executor.shutdown(wait=True)


def _noop_child_action(event: Event, ctx: RunnerContext) -> None:
    pass


def test_identical_child_plans_in_distinct_scopes_keep_separate_java_adapters() -> None:
    """Two scopes sharing one serialized plan bind independent Java adapters by scope key."""
    from concurrent.futures import ThreadPoolExecutor

    import pytest

    from flink_agentic_streams.api.resource import ResourceType
    from flink_agentic_streams.plan.agent_plan import AgentPlan
    from flink_agentic_streams.plan.configuration import AgentConfiguration
    from flink_agentic_streams.runtime.flink_runner_context import (
        initialize_resource_scope,
    )

    kind = ResourceType.EMBEDDING_MODEL_CONNECTION
    root_plan = AgentPlan(
        actions={}, resource_providers={}, config=AgentConfiguration()
    )
    child_plan = AgentPlan(
        actions={},
        resource_providers={kind: {"conn": _java_embedding_conn_provider("conn")}},
        agent_name="shared_child",
        config=AgentConfiguration(),
    )
    child_json = child_plan.model_dump_json()

    root_adapter = _ScopedJavaAdapter(
        {("conn", kind.value): _FakeJavaEmbeddingConnection([1.0])}
    )
    first_adapter = _ScopedJavaAdapter(
        {("conn", kind.value): _FakeJavaEmbeddingConnection([10.0])}
    )
    second_adapter = _ScopedJavaAdapter(
        {("conn", kind.value): _FakeJavaEmbeddingConnection([20.0])}
    )
    j_ctx = _ScopedJavaRunnerContext()
    executor = ThreadPoolExecutor(max_workers=1)
    ctx = FlinkRunnerContext(j_ctx, root_plan.model_dump_json(), executor, root_adapter)
    try:
        initialize_resource_scope(ctx, "first#1", child_json, first_adapter)
        initialize_resource_scope(ctx, "second#2", child_json, second_adapter)

        j_ctx.active_scope = "first#1"
        assert ctx.get_resource("conn", kind).embed("hello").embeddings == [[10.0]]

        j_ctx.active_scope = "second#2"
        assert ctx.get_resource("conn", kind).embed("hello").embeddings == [[20.0]]

        j_ctx.active_scope = None
        with pytest.raises(KeyError):
            ctx.get_resource("conn", kind)

        j_ctx.active_scope = "missing#99"
        with pytest.raises(KeyError, match="missing#99"):
            ctx.has_resource("conn", kind)
    finally:
        ctx.close()
        executor.shutdown(wait=True)


def test_bridge_and_action_share_one_native_resource_per_scope() -> None:
    """Explicit bridge lookups must not depend on the action's current scope."""
    from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceType
    from flink_agentic_streams.plan.agent_plan import AgentPlan
    from flink_agentic_streams.plan.configuration import AgentConfiguration
    from flink_agentic_streams.plan.resource_provider import PythonResourceProvider
    from flink_agentic_streams.runtime.flink_runner_context import (
        get_resource_cache,
        initialize_resource_scope,
    )
    from flink_agentic_streams.runtime.python_java_utils import get_resource

    kind = ResourceType.CHAT_MODEL_CONNECTION
    provider = PythonResourceProvider.get(
        "conn",
        ResourceDescriptor(
            clazz="flink_agentic_streams.runtime.tests.tool_response_bridge.ToolConnection"
        ),
        kind,
    )
    plan = AgentPlan(
        actions={},
        resource_providers={kind: {"conn": provider}},
        agent_name="agent",
        config=AgentConfiguration(),
    )
    payload = plan.model_dump_json()
    runner = _ScopedJavaRunnerContext()
    ctx = FlinkRunnerContext(runner, payload, Mock(), Mock())
    try:
        root = get_resource_cache(ctx)
        first = initialize_resource_scope(ctx, "child#1", payload, Mock())
        second = initialize_resource_scope(ctx, "child#2", payload, Mock())
        runner.active_scope = "child#2"
        resource = get_resource(first, "conn", kind.value)
        assert resource.resource_context is first.get_resource_context()
        assert resource.metric_group is None
        assert resource is not ctx.get_resource("conn", kind)
        assert resource is not get_resource(root, "conn", kind.value)
        assert get_resource(second, "conn", kind.value) is ctx.get_resource(
            "conn", kind
        )
        runner.active_scope = "child#1"
        assert ctx.get_resource("conn", kind) is resource
    finally:
        ctx.close()
