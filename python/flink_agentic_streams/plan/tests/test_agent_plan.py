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
import json
import logging
from pathlib import Path
from typing import Any, ClassVar, Dict, List, Sequence

import pytest

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    MessageRole,
)
from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelSetup
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.decorators import (
    action,
    chat_model_connection,
    chat_model_setup,
    embedding_model_connection,
    embedding_model_setup,
    mcp_server,
    prompt,
    skills,
    tool,
    vector_store,
)
from flink_agentic_streams.api.embedding_models.embedding_model import (
    BaseEmbeddingModelConnection,
    BaseEmbeddingModelSetup,
    EmbeddingResult,
)
from flink_agentic_streams.api.events.event import Event, InputEvent, OutputEvent
from flink_agentic_streams.api.events.event_type import EventType
from flink_agentic_streams.api.function import JavaFunction
from flink_agentic_streams.api.function import PythonFunction as ApiPythonFunction
from flink_agentic_streams.api.prompts.prompt import LocalPrompt
from flink_agentic_streams.api.resource import (
    JavaResourceDescriptor,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.runner_context import RunnerContext
from flink_agentic_streams.api.skills import Skills
from flink_agentic_streams.api.tests.model_configurations import (
    ChatSetupConfiguration,
    EmbeddingSetupConfiguration,
)
from flink_agentic_streams.api.tools import InjectedArg
from flink_agentic_streams.api.tools.function_tool import (
    FunctionTool as ApiFunctionTool,
)
from flink_agentic_streams.api.vector_stores.vector_store import (
    BaseVectorStore,
    BaseVectorStoreConfiguration,
    Document,
)
from flink_agentic_streams.plan.actions.action import Action
from flink_agentic_streams.plan.agent_plan import SKILLS_CONFIG, AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.function import PythonFunction
from flink_agentic_streams.plan.resource_provider import (
    JavaResourceProvider,
    PythonResourceProvider,
    PythonSerializableResourceProvider,
)
from flink_agentic_streams.plan.tools.function_tool import FunctionTool
from flink_agentic_streams.runtime.resource_cache import ResourceCache


class AgentForTest(Agent):
    @action(EventType.InputEvent)
    @staticmethod
    def increment(event: Event, ctx: RunnerContext) -> None:
        value = InputEvent.from_event(event).input
        value += 1
        ctx.send_event(OutputEvent(output=value))


def test_from_agent():
    agent = AgentForTest()
    agent_plan = AgentPlan.from_agent(agent, AgentConfiguration())
    assert agent_plan.agent_name == "AgentForTest"
    action = agent_plan.actions["increment"]
    assert action.name == "increment"
    func = action.exec
    assert isinstance(func, PythonFunction)
    assert func.module == "flink_agentic_streams.plan.tests.test_agent_plan"
    assert func.qualname == "AgentForTest.increment"
    assert action.trigger_conditions == [InputEvent.EVENT_TYPE]


class RawConditionAgent(Agent):
    @action(EventType.InputEvent, " attributes.ready == true ", "type ==")
    @staticmethod
    def handle(event: Event, ctx: RunnerContext) -> None:
        pass


def test_from_agent_preserves_raw_conditions() -> None:
    plan = AgentPlan.from_agent(RawConditionAgent(), AgentConfiguration())

    assert plan.actions["handle"].trigger_conditions == [
        InputEvent.EVENT_TYPE,
        " attributes.ready == true ",
        "type ==",
    ]


def test_from_agent_uses_explicit_agent_name() -> None:
    agent_plan = AgentPlan.from_agent(
        AgentForTest(), AgentConfiguration(), "registered_agent"
    )

    assert agent_plan.agent_name == "registered_agent"


def test_from_agent_preserves_empty_agent_name() -> None:
    agent_plan = AgentPlan.from_agent(AgentForTest(), AgentConfiguration(), "")

    assert agent_plan.agent_name == ""


class InvalidAgent(Agent):
    @action(EventType.InputEvent)
    @staticmethod
    def invalid_signature_action(event: Event) -> None:
        pass


def test_to_agent_invalid_signature() -> None:
    agent = InvalidAgent()
    with pytest.raises(TypeError):
        AgentPlan.from_agent(agent, AgentConfiguration())


def test_builtin_actions_are_python_native_after_compile() -> None:
    agent_plan = AgentPlan.from_agent(AgentForTest(), AgentConfiguration())

    for name in (
        "chat_model_action",
        "tool_call_action",
        "context_retrieval_action",
        "decision_model_action",
    ):
        action = agent_plan.actions[name]
        assert isinstance(action.exec, PythonFunction)

    decision_action = agent_plan.actions["decision_model_action"]
    assert decision_action.trigger_conditions == [EventType.DecisionRequestEvent]
    restored_plan = AgentPlan.model_validate_json(agent_plan.model_dump_json())
    assert restored_plan.actions["decision_model_action"] == decision_action


class AgentWithConventionalDecoratorOrder(Agent):
    """`@staticmethod` outer, `@action` inner — the conventional Python order.

    The decorator stack puts ``_trigger_conditions`` on the inner function (i.e.
    ``staticmethod.__func__``) rather than on the staticmethod wrapper, so
    ``_get_actions`` must unwrap before inspecting attributes.
    """

    @staticmethod
    @action(EventType.InputEvent)
    def handle(event: Event, ctx: RunnerContext) -> None:
        ctx.send_event(OutputEvent(output=InputEvent.from_event(event).input))


def test_conventional_staticmethod_outer_decorator_order_is_registered() -> None:
    plan = AgentPlan.from_agent(
        AgentWithConventionalDecoratorOrder(), AgentConfiguration()
    )
    assert "handle" in plan.actions, (
        "Action defined with `@staticmethod` outer / `@action` inner was silently "
        "dropped — `_get_actions` should unwrap the staticmethod before checking "
        "for `_trigger_conditions`."
    )
    assert plan.actions["handle"].trigger_conditions == [InputEvent.EVENT_TYPE]


class _BaseAgentWithInheritedAction(Agent):
    """Base class with an @action — used to verify the inheritance guard."""

    @action(EventType.InputEvent)
    @staticmethod
    def shared_action(event: Event, ctx: RunnerContext) -> None:
        ctx.send_event(OutputEvent(output="shared"))


class _ConcreteAgentInheritingAction(_BaseAgentWithInheritedAction):
    """Concrete agent that inherits ``shared_action`` from the base class."""


def test_action_inherited_from_parent_agent_class_is_rejected() -> None:
    with pytest.raises(RuntimeError, match="Inherited @action") as exc:
        AgentPlan.from_agent(_ConcreteAgentInheritingAction(), AgentConfiguration())
    assert "shared_action" in str(exc.value)
    assert "_BaseAgentWithInheritedAction" in str(exc.value)


_JAVA_HANDLER_QUALNAME = "org.apache.flink.agenticstreams.runtime.operator.CrossLanguageActionRuntimeTest$Handlers"


class AgentWithCrossLanguageDescriptorAction(Agent):
    handle = action(EventType.InputEvent)(
        JavaFunction.for_action(_JAVA_HANDLER_QUALNAME, "handleInput")
    )


def test_descriptor_action_compiles_to_plan_java_function() -> None:
    plan = AgentPlan.from_agent(
        AgentWithCrossLanguageDescriptorAction(), AgentConfiguration()
    )
    action = plan.actions["handle"]
    assert action.exec.qualname == _JAVA_HANDLER_QUALNAME
    assert action.exec.method_name == "handleInput"
    assert action.trigger_conditions == [InputEvent.EVENT_TYPE]


class _BaseAgentWithInheritedDescriptorAction(Agent):
    """Base with a cross-language descriptor @action — verifies the inheritance
    guard also covers ``ActionDeclaration`` members, not just native callables.
    """

    shared = action(EventType.InputEvent)(
        JavaFunction.for_action(_JAVA_HANDLER_QUALNAME, "handleInput")
    )


class _ConcreteAgentInheritingDescriptorAction(_BaseAgentWithInheritedDescriptorAction):
    """Concrete agent inheriting the descriptor ``shared`` action."""


def test_descriptor_action_inherited_from_parent_agent_class_is_rejected() -> None:
    with pytest.raises(RuntimeError, match="Inherited @action") as exc:
        AgentPlan.from_agent(
            _ConcreteAgentInheritingDescriptorAction(), AgentConfiguration()
        )
    assert "shared" in str(exc.value)
    assert "_BaseAgentWithInheritedDescriptorAction" in str(exc.value)


class AgentWithDuplicateActionName(Agent):
    """Two members whose ``name`` overrides collide — must fail fast."""

    first = action(EventType.InputEvent, name="dup")(
        JavaFunction.for_action(_JAVA_HANDLER_QUALNAME, "handleInput")
    )
    second = action(EventType.InputEvent, name="dup")(
        JavaFunction.for_action(_JAVA_HANDLER_QUALNAME, "handleInput")
    )


def test_duplicate_action_name_is_rejected() -> None:
    with pytest.raises(RuntimeError, match="Duplicate action name"):
        AgentPlan.from_agent(AgentWithDuplicateActionName(), AgentConfiguration())


class AgentWithEmptyNameOverride(Agent):
    """An empty ``name`` override falls back to the attribute name (Java parity)."""

    handle = action(EventType.InputEvent, name="")(
        JavaFunction.for_action(_JAVA_HANDLER_QUALNAME, "handleInput")
    )


def test_empty_name_override_falls_back_to_attribute_name() -> None:
    plan = AgentPlan.from_agent(AgentWithEmptyNameOverride(), AgentConfiguration())
    assert "handle" in plan.actions
    assert "" not in plan.actions


class MyEvent(Event):
    """Event for testing purposes."""

    EVENT_TYPE: ClassVar[str] = "_my_event"

    def __init__(self) -> None:
        """Create a MyEvent."""
        super().__init__(type=MyEvent.EVENT_TYPE)


class MockChatConfiguration(ChatSetupConfiguration):
    HOST = ResourceOption("host", str, required=True)
    DESC = ResourceOption("desc", str, required=True)


class MockChatModelImpl(BaseChatModelSetup):
    _setup_configuration = MockChatConfiguration
    host: str
    desc: str

    def open(self) -> None:
        """Do nothing."""

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        return {}

    @classmethod
    def resource_type(cls) -> ResourceType:
        return ResourceType.CHAT_MODEL

    def chat(self, messages: Sequence[ChatMessage], **kwargs: Any) -> ChatResult:
        """Testing Implementation."""
        return ChatResult(message=ChatMessage.assistant(self.host + " " + self.desc))


class MockEmbeddingModelConnection(BaseEmbeddingModelConnection):
    api_key: str

    def embed(
        self, text: str | Sequence[str], **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        """Testing Implementation."""
        if isinstance(text, str):
            return EmbeddingResult([0.1234, -0.5678, 0.9012, -0.3456, 0.7890])
        return EmbeddingResult([[0.1234, -0.5678, 0.9012, -0.3456, 0.7890]])


class MockEmbeddingModelSetup(BaseEmbeddingModelSetup):
    _setup_configuration = EmbeddingSetupConfiguration

    @property
    def model_kwargs(self) -> Dict[str, Any]:
        return {"model": self.model}


class MockStoreConfiguration(BaseVectorStoreConfiguration):
    HOST = ResourceOption("host", str, required=True)
    PORT = ResourceOption("port", int, required=True)
    COLLECTION_NAME = ResourceOption("collection_name", str, required=True)


class MockVectorStore(BaseVectorStore):
    _store_configuration = MockStoreConfiguration
    host: str
    port: int
    collection_name: str

    @property
    def store_kwargs(self) -> Dict[str, Any]:
        return {"collection_name": self.collection_name}

    def get(
        self,
        ids: str | List[str] | None = None,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        limit: int | None = 100,
        **kwargs: Any,
    ) -> List[Document]:
        """For Testing."""

    def delete(
        self,
        ids: str | List[str] | None = None,
        collection_name: str | None = None,
        filters: Dict[str, Any] | None = None,
        **kwargs: Any,
    ) -> None:
        """For Testing."""

    def _add_embedding(
        self,
        *,
        documents: List[Document],
        collection_name: str | None = None,
        **kwargs: Any,
    ) -> List[str]:
        """For Testing."""

    def _update_embedding(
        self,
        *,
        documents: List[Document],
        collection_name: str | None = None,
        **kwargs: Any,
    ) -> None:
        """For Testing."""

    def _query_embedding(
        self, embedding: list[float], limit: int = 10, **kwargs: Any
    ) -> list[Document]:
        """Testing Implementation."""
        return [
            Document(
                content="Mock document content",
                metadata={"source": "test", "id": "doc1"},
                id="doc1",
            ),
            Document(
                content="Another mock document",
                metadata={"source": "test", "id": "doc2"},
                id="doc2",
            ),
        ][:limit]


class MyAgent(Agent):
    @chat_model_setup
    @staticmethod
    def mock() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=f"{MockChatModelImpl.__module__}.{MockChatModelImpl.__name__}",
            host="8.8.8.8",
            desc="mock resource just for testing.",
            connection="mock",
            model="mock-model",
        )

    @embedding_model_connection
    @staticmethod
    def mock_embedding_conn() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=f"{MockEmbeddingModelConnection.__module__}.{MockEmbeddingModelConnection.__name__}",
            api_key="mock-api-key",
        )

    @embedding_model_setup
    @staticmethod
    def mock_embedding() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=f"{MockEmbeddingModelSetup.__module__}.{MockEmbeddingModelSetup.__name__}",
            model="test-model",
            connection="mock_embedding_conn",
        )

    @vector_store
    @staticmethod
    def mock_vector_store() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=f"{MockVectorStore.__module__}.{MockVectorStore.__name__}",
            embedding_model="mock_embedding",
            host="localhost",
            port=8000,
            collection_name="test_collection",
        )

    @action(EventType.InputEvent)
    @staticmethod
    def first_action(event: Event, ctx: RunnerContext) -> None:
        pass

    @action("_input_event", "_my_event")
    @staticmethod
    def second_action(event: Event, ctx: RunnerContext) -> None:
        pass


@pytest.fixture(scope="module")
def agent_plan() -> AgentPlan:
    return AgentPlan.from_agent(
        MyAgent(), AgentConfiguration({"mock.key": "mock.value"})
    )


current_dir = Path(__file__).parent


def test_agent_plan_serialize(agent_plan: AgentPlan) -> None:
    json_value = agent_plan.model_dump_json(serialize_as_any=True, indent=4)
    with Path.open(Path(f"{current_dir}/resources/agent_plan.json")) as f:
        expected_json = f.read()
    actual = json.loads(json_value)
    expected = json.loads(expected_json)
    assert actual == expected


def test_plan_serializes_actions_without_legacy_index() -> None:
    action = Action(
        name="a",
        exec=PythonFunction.from_callable(MyAgent.first_action),
        trigger_conditions=[InputEvent.EVENT_TYPE, "attributes.ready == true"],
    )
    plan = AgentPlan(
        actions={"a": action},
        resource_providers={},
        config=AgentConfiguration(),
    )
    payload = json.loads(plan.model_dump_json(serialize_as_any=True))

    assert payload["actions"]["a"]["trigger_conditions"] == [
        InputEvent.EVENT_TYPE,
        "attributes.ready == true",
    ]
    assert "actions_by_event" not in payload


def test_agent_plan_deserialize(agent_plan: AgentPlan) -> None:
    with Path.open(Path(f"{current_dir}/resources/agent_plan.json")) as f:
        expected_json = f.read()
    deserialized_agent_plan = AgentPlan.model_validate_json(expected_json)
    assert deserialized_agent_plan == agent_plan


class AgentWithInjectedTool(Agent):
    @tool(injected_args={"tenant_id": InjectedArg.from_config("tenant.id")})
    @staticmethod
    def query_order(order_id: str, tenant_id: str) -> str:
        """Query an order.

        Parameters
        ----------
        order_id : str
            The order id.
        tenant_id : str
            The tenant id.
        """
        return f"{tenant_id}:{order_id}"


def query_order(order_id: str, tenant_id: str) -> str:
    return f"{tenant_id}:{order_id}"


@tool(injected_args={"tenant_id": InjectedArg.from_config("tenant.id")})
def decorated_query_order(order_id: str, tenant_id: str) -> str:
    """Query an order.

    Parameters
    ----------
    order_id : str
        The order id.
    tenant_id : str
        The tenant id.
    """
    return f"{tenant_id}:{order_id}"


class AgentWithOuterStaticMethod(Agent):
    @staticmethod
    @chat_model_connection
    def connection() -> ResourceDescriptor:
        return ResourceDescriptor(clazz="custom.vendor.Connection")

    @staticmethod
    @prompt
    def greeting() -> LocalPrompt:
        return LocalPrompt(template="Hello")

    @staticmethod
    @mcp_server
    def server() -> ResourceDescriptor:
        return ResourceDescriptor(clazz=ResourceName.MCP_SERVER)

    @staticmethod
    @skills
    def local_skills() -> Skills:
        return Skills.from_local_dir("/tmp/skills")


def test_staticmethod_discovers_resource_decorators_on_inner_functions() -> None:
    plan = AgentPlan.from_agent(AgentWithOuterStaticMethod(), AgentConfiguration())
    providers = plan.resource_providers
    assert "connection" in providers[ResourceType.CHAT_MODEL_CONNECTION]
    assert "greeting" in providers[ResourceType.PROMPT]
    assert "server" in providers[ResourceType.MCP_SERVER]
    assert SKILLS_CONFIG in providers[ResourceType.SKILLS]


@pytest.mark.parametrize(
    "decorator", [chat_model_connection, prompt, mcp_server, skills, tool]
)
def test_resource_declaration_requires_staticmethod(decorator) -> None:
    class InstanceAgent(Agent):
        @decorator
        def resource(self) -> None:
            pytest.fail("Invalid resource declarations must not be invoked")

    with pytest.raises(TypeError, match="resource.*@staticmethod"):
        AgentPlan.from_agent(InstanceAgent(), AgentConfiguration())


def test_zero_argument_prompt_requires_staticmethod() -> None:
    class PromptAgent(Agent):
        @prompt
        def greeting() -> LocalPrompt:
            return LocalPrompt(template="Hello")

    with pytest.raises(TypeError, match="greeting.*@staticmethod"):
        AgentPlan.from_agent(PromptAgent(), AgentConfiguration())


def test_classmethod_cannot_hide_a_resource_declaration() -> None:
    class ClassAgent(Agent):
        @classmethod
        @chat_model_connection
        def connection(cls) -> ResourceDescriptor:
            pytest.fail("Invalid resource declarations must not be invoked")

    with pytest.raises(TypeError, match="connection.*@staticmethod"):
        AgentPlan.from_agent(ClassAgent(), AgentConfiguration())


class AgentWithInnerToolDecorator(Agent):
    query_order = staticmethod(decorated_query_order)


@pytest.mark.parametrize(
    "agent_class", [AgentWithInjectedTool, AgentWithInnerToolDecorator]
)
def test_agent_plan_serializes_and_deserializes_tool_injected_args(
    agent_class: type[Agent],
) -> None:
    agent_plan = AgentPlan.from_agent(agent_class(), AgentConfiguration())
    json_value = agent_plan.model_dump_json(serialize_as_any=True)

    raw_plan = json.loads(json_value)
    raw_tool = raw_plan["resource_providers"]["tool"]["query_order"]["serialized"]
    assert raw_tool["injected_args"] == {
        "tenant_id": {"source": "config", "key": "tenant.id"}
    }
    assert "tenant_id" not in raw_tool["metadata"]["args_schema"]["properties"]

    restored = AgentPlan.model_validate_json(json_value)
    provider = restored.resource_providers[ResourceType.TOOL]["query_order"]
    assert isinstance(provider, PythonSerializableResourceProvider)
    assert provider.serialized["injected_args"] == {
        "tenant_id": {"source": "config", "key": "tenant.id"}
    }
    tool_resource = provider.provide(None, AgentConfiguration())
    assert isinstance(tool_resource, FunctionTool)
    assert tool_resource.injected_args == {
        "tenant_id": InjectedArg.from_config("tenant.id")
    }


def test_agent_plan_merges_decorated_python_tool_injected_args() -> None:
    agent = Agent()
    agent.add_resource(
        name="query_order",
        resource_type=ResourceType.TOOL,
        instance=ApiFunctionTool(
            func=ApiPythonFunction.from_callable(decorated_query_order),
        ),
    )

    agent_plan = AgentPlan.from_agent(agent, AgentConfiguration())
    provider = agent_plan.resource_providers[ResourceType.TOOL]["query_order"]
    assert provider.serialized["metadata"]["name"] == "query_order"
    tool_resource = provider.provide(None, AgentConfiguration())
    assert isinstance(tool_resource, FunctionTool)
    assert tool_resource.name == "query_order"
    assert tool_resource.injected_args == {
        "tenant_id": InjectedArg.from_config("tenant.id")
    }
    assert "tenant_id" not in tool_resource.metadata.args_schema["properties"]


def test_agent_plan_accepts_matching_decorated_python_tool_injected_args() -> None:
    agent = Agent()
    agent.add_resource(
        name="query_order",
        resource_type=ResourceType.TOOL,
        instance=ApiFunctionTool(
            func=ApiPythonFunction.from_callable(decorated_query_order),
            injected_args={"tenant_id": InjectedArg.from_config("tenant.id")},
        ),
    )

    agent_plan = AgentPlan.from_agent(agent, AgentConfiguration())
    provider = agent_plan.resource_providers[ResourceType.TOOL]["query_order"]
    tool_resource = provider.provide(None, AgentConfiguration())
    assert isinstance(tool_resource, FunctionTool)
    assert tool_resource.injected_args == {
        "tenant_id": InjectedArg.from_config("tenant.id")
    }


def test_tool_name_with_reserved_subagent_prefix_is_rejected() -> None:
    """Sub-agent callables reach the model under the reserved ``_subagent_``
    prefix, so a tool registered under that prefix could never be called and
    is rejected at plan-construction time.
    """
    agent = Agent()
    agent.add_resource(
        name="_subagent_helper",
        resource_type=ResourceType.TOOL,
        instance=ApiFunctionTool(
            func=ApiPythonFunction.from_callable(query_order),
        ),
    )

    with pytest.raises(ValueError, match="reserved prefix '_subagent_'"):
        AgentPlan.from_agent(agent, AgentConfiguration())


def test_mcp_server_is_registered_without_contacting_it(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Tools and prompts are discovered when the operator starts (see
    ``runtime/tests/test_mcp_resource_discovery.py``), so building the plan only
    registers the server and never dials out.
    """
    from flink_agentic_streams.integrations.mcp.mcp import MCPServer

    def unexpected_call(self: MCPServer) -> None:
        msg = "the plan build must not contact the MCP server"
        raise AssertionError(msg)

    monkeypatch.setattr(MCPServer, "list_tools", unexpected_call)
    monkeypatch.setattr(MCPServer, "list_prompts", unexpected_call)
    monkeypatch.setattr(MCPServer, "close", unexpected_call)

    agent = Agent()
    agent.add_resource(
        name="remote",
        resource_type=ResourceType.MCP_SERVER,
        instance=ResourceDescriptor(
            clazz="flink_agentic_streams.integrations.mcp.mcp.MCPServer",
            endpoint="http://unused.invalid",
        ),
    )

    plan = AgentPlan.from_agent(agent, AgentConfiguration())

    assert set(plan.resource_providers[ResourceType.MCP_SERVER]) == {"remote"}
    assert ResourceType.TOOL not in plan.resource_providers
    assert ResourceType.PROMPT not in plan.resource_providers


def test_java_mcp_server_is_carried_by_java_resource_provider() -> None:
    """A Java MCP declaration is carried for the Java runtime, which owns its
    discovery; the built-in implementation is named directly by the declaration,
    and a custom one passes through unchanged.
    """
    agent = Agent()
    agent.add_resource(
        name="default_mcp",
        resource_type=ResourceType.MCP_SERVER,
        instance=JavaResourceDescriptor(
            clazz="org.apache.flink.agenticstreams.integrations.mcp.MCPServer",
            endpoint="http://unused.invalid",
        ),
    )
    agent.add_resource(
        name="custom_mcp",
        resource_type=ResourceType.MCP_SERVER,
        instance=JavaResourceDescriptor(
            clazz="com.example.CustomMCPServer",
            endpoint="http://unused.invalid",
        ),
    )

    plan = AgentPlan.from_agent(agent, AgentConfiguration())

    providers = plan.resource_providers[ResourceType.MCP_SERVER]
    assert isinstance(providers["default_mcp"], JavaResourceProvider)
    assert (
        providers["default_mcp"].descriptor.target_clazz
        == "org.apache.flink.agenticstreams.integrations.mcp.MCPServer"
    )
    assert isinstance(providers["custom_mcp"], JavaResourceProvider)
    assert (
        providers["custom_mcp"].descriptor.target_clazz == "com.example.CustomMCPServer"
    )


def test_python_mcp_server_is_carried_with_its_implementation() -> None:
    """A Python MCP declaration already names the built-in implementation, so the
    plan carries it through unchanged.
    """
    agent = Agent()
    agent.add_resource(
        name="default_mcp",
        resource_type=ResourceType.MCP_SERVER,
        instance=ResourceDescriptor(
            clazz=ResourceName.MCP_SERVER,
            endpoint="http://unused.invalid",
        ),
    )

    plan = AgentPlan.from_agent(agent, AgentConfiguration())

    provider = plan.resource_providers[ResourceType.MCP_SERVER]["default_mcp"]
    assert isinstance(provider, PythonResourceProvider)
    assert (
        provider.descriptor.target_module
        == "flink_agentic_streams.integrations.mcp.mcp"
    )
    assert provider.descriptor.target_clazz == "MCPServer"


def test_agent_plan_rejects_conflicting_decorated_python_tool_injected_args() -> None:
    agent = Agent()
    agent.add_resource(
        name="query_order",
        resource_type=ResourceType.TOOL,
        instance=ApiFunctionTool(
            func=ApiPythonFunction.from_callable(decorated_query_order),
            injected_args={
                "tenant_id": InjectedArg.from_sensory_memory("request.tenant_id")
            },
        ),
    )

    with pytest.raises(ValueError, match="injected_args conflict"):
        AgentPlan.from_agent(agent, AgentConfiguration())


def test_agent_plan_validates_api_function_tool_injected_arg_names() -> None:
    agent = Agent()
    agent.add_resource(
        name="query_order",
        resource_type=ResourceType.TOOL,
        instance=ApiFunctionTool(
            func=ApiPythonFunction.from_callable(query_order),
            injected_args={"tenent_id": InjectedArg.from_config("tenant.id")},
        ),
    )

    with pytest.raises(ValueError, match="tenent_id do not match function"):
        AgentPlan.from_agent(agent, AgentConfiguration())


def test_get_resource() -> None:
    agent_plan = AgentPlan.from_agent(MyAgent(), AgentConfiguration())
    cache = ResourceCache(agent_plan.resource_providers, agent_plan.config)
    mock = cache.get_resource("mock", ResourceType.CHAT_MODEL)
    assert (
        mock.chat(ChatMessage.of(MessageRole.USER, "")).text
        == "8.8.8.8 mock resource just for testing."
    )


def test_add_action_and_resource_to_agent() -> None:
    my_agent = Agent()
    my_agent.add_action(
        name="first_action",
        trigger_conditions=["_input_event"],
        func=MyAgent.first_action,
    )
    my_agent.add_action(
        name="second_action",
        trigger_conditions=["_input_event", "_my_event"],
        func=MyAgent.second_action,
    )
    my_agent.add_resource(
        name="mock",
        resource_type=ResourceType.CHAT_MODEL,
        instance=ResourceDescriptor(
            clazz=f"{MockChatModelImpl.__module__}.{MockChatModelImpl.__name__}",
            host="8.8.8.8",
            desc="mock resource just for testing.",
            connection="mock",
            model="mock-model",
        ),
    )

    my_agent.add_resource(
        name="mock_embedding_conn",
        resource_type=ResourceType.EMBEDDING_MODEL_CONNECTION,
        instance=ResourceDescriptor(
            clazz=f"{MockEmbeddingModelConnection.__module__}.{MockEmbeddingModelConnection.__name__}",
            api_key="mock-api-key",
        ),
    )
    my_agent.add_resource(
        name="mock_embedding",
        resource_type=ResourceType.EMBEDDING_MODEL,
        instance=ResourceDescriptor(
            clazz=f"{MockEmbeddingModelSetup.__module__}.{MockEmbeddingModelSetup.__name__}",
            model="test-model",
            connection="mock_embedding_conn",
        ),
    )
    my_agent.add_resource(
        name="mock_vector_store",
        resource_type=ResourceType.VECTOR_STORE,
        instance=ResourceDescriptor(
            clazz=f"{MockVectorStore.__module__}.{MockVectorStore.__name__}",
            embedding_model="mock_embedding",
            host="localhost",
            port=8000,
            collection_name="test_collection",
        ),
    )
    agent_plan = AgentPlan.from_agent(
        my_agent, AgentConfiguration({"mock.key": "mock.value"}), "MyAgent"
    )
    json_value = agent_plan.model_dump_json(serialize_as_any=True, indent=4)
    with Path.open(Path(f"{current_dir}/resources/agent_plan.json")) as f:
        expected_json = f.read()
    actual = json.loads(json_value)
    expected = json.loads(expected_json)
    assert actual == expected


def _returns_value_action(event: Event, ctx: RunnerContext) -> str:
    return "ignored by the framework"


def test_warns_for_returning_action_added_via_add_action(
    caplog: pytest.LogCaptureFixture,
) -> None:
    """Actions registered imperatively via add_action are also checked, since
    the warning now lives in Action.__init__ rather than a single collection path.
    """
    agent = Agent()
    agent.add_action(
        name="returns_value",
        trigger_conditions=[InputEvent.EVENT_TYPE],
        func=_returns_value_action,
    )
    with caplog.at_level(logging.WARNING):
        AgentPlan.from_agent(agent, AgentConfiguration())
    assert any(
        "returns_value" in record.getMessage()
        and "ignored" in record.getMessage().lower()
        for record in caplog.records
    )
