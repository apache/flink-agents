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
"""Fixtures for the real Java/Python tool response bridge test."""

import json
from pathlib import Path
from typing import Any, Sequence
from unittest.mock import Mock

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    ImageBlock,
    MessageRole,
    TextBlock,
)
from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelConnection
from flink_agentic_streams.api.chat_result import ChatResult
from flink_agentic_streams.api.function import JavaFunction as ApiJavaFunction
from flink_agentic_streams.api.hooks import (
    Hook,
    HookTarget,
    ToolHookContext,
    ToolHookPoint,
)
from flink_agentic_streams.api.prompts.prompt import Prompt
from flink_agentic_streams.api.resource import (
    JavaResourceDescriptor,
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.api.skills import Skills
from flink_agentic_streams.api.tools import InjectedArg, ToolResponse
from flink_agentic_streams.api.tools.function_tool import (
    FunctionTool as ApiFunctionTool,
)
from flink_agentic_streams.api.tools.tool import Tool, ToolMetadata, ToolType
from flink_agentic_streams.api.vector_stores.vector_store import (
    BaseVectorStore,
    BaseVectorStoreConfiguration,
    Document,
    VectorStoreQueryResult,
)
from flink_agentic_streams.integrations.chat_models.openai.openai_chat_model import (
    OpenAIChatModelSetup,
)
from flink_agentic_streams.plan.actions.tool_result_utils import to_tool_response
from flink_agentic_streams.plan.agent_plan import SKILLS_CONFIG, AgentPlan
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.function import JavaFunction
from flink_agentic_streams.plan.resource.java.java_resource_wrapper import (
    CallableJavaTool,
)
from flink_agentic_streams.plan.tools.function_tool import FunctionTool
from flink_agentic_streams.runtime.resource_cache import ResourceCache


class ToolConnection(BaseChatModelConnection):
    """Exercise the tool list and the resource context in a single request."""

    def chat(self, messages: Sequence[ChatMessage], **kwargs: Any) -> ChatResult:
        counter, label_tool = kwargs["tools"]
        assert counter.name == "counter"
        assert counter.metadata.description == "Count calls"
        assert counter.metadata.args_schema == {}
        assert {"j_tool", "adapter"}.isdisjoint(counter.model_dump())
        resolved_counter = self.resource_context.get_resource(
            "counter", ResourceType.TOOL
        )
        resolved_label = self.resource_context.get_resource(
            "python_label", ResourceType.TOOL
        )
        assert isinstance(resolved_label, FunctionTool)
        assert isinstance(label_tool, CallableJavaTool)
        labels = []
        for count_proxy, label_proxy in (
            (counter, label_tool),
            (resolved_counter, resolved_label),
        ):
            assert label_proxy.name == "python_label"
            count = int(count_proxy.call().get_text())
            # The Java FunctionTool calls back into this interpreter while chat is active.
            response = label_proxy.call(count=count, tenant=messages[0].text)
            labels.append(to_tool_response(response).get_text())
        return ChatResult(message=ChatMessage.assistant(",".join(labels)))


def call_counter(runner: Any) -> str:
    """Call the declared Java tool through the Python resource context."""
    context = runner.get_resource_cache().get_resource_context()
    return context.get_resource("counter", ResourceType.TOOL).call().get_text()


def label(count: int, tenant: str) -> str:
    """Return a tenant-specific label."""
    return f"{tenant}-{count}"


def python_plan(class_name: str, adapter: Any) -> str:
    """Build Python declarations for both callable languages and a local prompt."""
    agent = Agent()
    agent.add_resource(
        "local",
        ResourceType.TOOL,
        Tool.from_callable(
            label,
            injected_args={"tenant": InjectedArg.from_sensory_memory("request.tenant")},
        ),
    )
    agent.add_resource(
        "foreign",
        ResourceType.TOOL,
        ApiFunctionTool(
            func=ApiJavaFunction(
                qualname=class_name,
                method_name="label",
                parameter_types=["int", "java.lang.String"],
            )
        ),
    )
    agent.add_resource("text", ResourceType.PROMPT, Prompt.from_text("Hello {name}"))
    agent.add_resource(
        "messages",
        ResourceType.PROMPT,
        Prompt.from_messages([ChatMessage.of(MessageRole.USER, "Hi {name}")]),
    )
    payload = AgentPlan.from_agent(agent, AgentConfiguration()).model_dump_json(
        serialize_as_any=True
    )
    plan = AgentPlan.model_validate_json(payload)
    cache = ResourceCache(plan.resource_providers, plan.config)
    cache.set_java_resource_adapter(adapter)
    try:
        # Java reflection supplies the schema at first lookup in the Python runtime.
        foreign = cache.get_resource("foreign", ResourceType.TOOL)
        assert foreign.name == "foreign"
        assert foreign.call(tenant="a", count=2).get_text() == "a-2"
    finally:
        cache.close()
    return payload


def check_java_plan(payload: str, adapter: Any) -> str:
    """Resolve Java plan resources through the native Python context."""
    plan = AgentPlan.model_validate_json(payload)
    cache = ResourceCache(plan.resource_providers, plan.config)
    java_adapter = Mock(wraps=adapter)
    cache.set_java_resource_adapter(java_adapter)
    try:
        tool = cache.get_resource("label", ResourceType.TOOL)
        assert isinstance(tool, FunctionTool)
        assert tool.resource_context is cache.get_resource_context()
        assert tool.injected_args["tenant"].key == "request.tenant"
        assert tool.name == "label"
        assert list(tool.metadata.args_schema["properties"]) == ["count"]
        assert cache.get_resource("label", ResourceType.TOOL) is tool
        java_adapter.getJavaToolMetadata.assert_called_once()
        local = cache.get_resource("python_label", ResourceType.TOOL)
        cache.put("connection", ResourceType.CHAT_MODEL_CONNECTION, ToolConnection())
        model = OpenAIChatModelSetup(
            connection="connection",
            tools=["python_label"],
            resource_context=cache.get_resource_context(),
        )
        model.open()
        (name,) = model.get_tool_names()
        assert name == "python_label"
        assert cache.get_resource(name, ResourceType.TOOL) is local
        assert local.call(tenant="a", count=2) == "a-2"
        context = cache.get_resource_context()
        resolved = context.get_resource("label", ResourceType.TOOL)
        assert resolved.call(tenant="a", count=2).get_text() == "a-2"
        prompt = context.get_resource("text", ResourceType.PROMPT)
        assert prompt.format_string(name="Ada") == "Hello Ada"
        messages = context.get_resource("messages", ResourceType.PROMPT)
        assert messages.format_messages(variables={"name": "Ada"}) == [
            ChatMessage.of(MessageRole.USER, "Hi Ada")
        ]
        rewritten = plan.model_dump_json(serialize_as_any=True)
        assert (
            json.loads(rewritten)["resource_providers"]
            == json.loads(payload)["resource_providers"]
        )
        return rewritten
    finally:
        cache.close()


class LookupTool(Tool):
    """A custom tool executed by the Python agent."""

    @classmethod
    def tool_type(cls) -> ToolType:
        return ToolType.FUNCTION

    def call(self, *, query: str) -> str:
        return search(query)


def search(query: str) -> str:
    """Look up an item."""
    return f"Found {query}"


def tag_query(ctx: ToolHookContext) -> ToolHookContext:
    ctx.request.kwargs["query"] += "-hooked"
    return ctx


def custom_tool_plan(model_class: str) -> str:
    """Bind the same hook to a custom tool and a callable Python function."""
    agent = Agent()
    agent.add_resource(
        "lookup",
        ResourceType.TOOL,
        LookupTool(
            metadata=ToolMetadata(
                name="lookup",
                description="Look up an item",
                args_schema={
                    "type": "object",
                    "properties": {"query": {"type": "string"}},
                    "required": ["query"],
                },
            )
        ),
    )
    agent.add_resource("search", ResourceType.TOOL, Tool.from_callable(search))
    agent.add_resource("tag_query", ResourceType.HOOK, Hook.from_callable(tag_query))
    for name in ("lookup", "search"):
        agent.add_hooks(
            HookTarget.tools([name]),
            hook_point=ToolHookPoint.PRE_CALL,
            hooks=["tag_query"],
        )
    agent.add_resource(
        "model",
        ResourceType.CHAT_MODEL,
        JavaResourceDescriptor(
            clazz=model_class, connection="connection", tools=["lookup", "search"]
        ),
    )
    payload = AgentPlan.from_agent(agent, AgentConfiguration()).model_dump_json(
        serialize_as_any=True
    )
    plan = AgentPlan.model_validate_json(payload)
    cache = ResourceCache(
        plan.resource_providers, plan.config, hook_bindings=plan.hook_bindings
    )
    try:
        lookup = cache.get_resource("lookup", ResourceType.TOOL)
        assert lookup.call(query="flink") == "Found flink-hooked"
    finally:
        cache.close()
    return payload


class SearchStore(BaseVectorStore):
    """Check the query forwarded by the Java tool using the local embedding fixture."""

    _store_configuration = BaseVectorStoreConfiguration

    @property
    def store_kwargs(self) -> dict[str, Any]:
        return {}

    def _query_embedding(
        self, embedding: list[float], limit: int, **kwargs: Any
    ) -> list[Document]:
        # FixtureSetup embeds text as its length.
        assert embedding == [float(len("flink"))]
        assert limit == 7
        return []

    def get(self, *args: Any, **kwargs: Any) -> list[Document]:
        raise NotImplementedError

    def delete(self, *args: Any, **kwargs: Any) -> None:
        raise NotImplementedError

    def _add_embedding(self, *args: Any, **kwargs: Any) -> list[str]:
        raise NotImplementedError

    def _update_embedding(self, *args: Any, **kwargs: Any) -> None:
        raise NotImplementedError


def python_builtins(model_class: str, skills_dir: str, embedding_class: str) -> str:
    """Declare a Java model with tools registered by the Python plan."""
    agent = Agent()
    agent.add_resource(
        "model",
        ResourceType.CHAT_MODEL,
        JavaResourceDescriptor(
            clazz=model_class,
            connection="connection",
            tools=["bash"],
            skills=["guide"],
        ),
    )
    agent.add_resource("guides", ResourceType.SKILLS, Skills.from_local_dir(skills_dir))
    agent.add_resource(
        "embedding",
        ResourceType.EMBEDDING_MODEL,
        JavaResourceDescriptor(
            clazz=embedding_class, connection="fixture", model="fixture"
        ),
    )
    agent.add_resource(
        "docs",
        ResourceType.VECTOR_STORE,
        ResourceDescriptor(
            clazz=f"{__name__}.SearchStore", embedding_model="embedding"
        ),
    )
    agent.add_resource(
        "search",
        ResourceType.TOOL,
        ResourceDescriptor(
            clazz=ResourceName.Tool.VECTOR_STORE_SEARCH,
            name="search",
            description="Search docs",
            vector_store="docs",
            max_results=7,
        ),
    )
    return AgentPlan.from_agent(agent, AgentConfiguration()).model_dump_json(
        serialize_as_any=True
    )


def skill_prompt(runner: Any) -> str:
    """Resolve skill metadata in the Python scope."""
    context = runner.get_resource_cache().get_resource_context()
    return context.generate_available_skills_prompt("guide")


def load_guide(runner: Any) -> str:
    """Read skill instructions using the Python tool."""
    load = runner.get_resource_cache().get_resource("load_skill", ResourceType.TOOL)
    return to_tool_response(load.call(name="guide")).get_text()


def check_java_builtins(payload: str) -> bool:
    """Resolve built-in tools locally from a Java plan."""
    plan = AgentPlan.model_validate_json(payload)
    cache = ResourceCache(plan.resource_providers, plan.config)
    store = Mock(spec=BaseVectorStore)
    store.query.return_value = VectorStoreQueryResult(documents=[])
    cache.put("docs", ResourceType.VECTOR_STORE, store)
    try:
        context = cache.get_resource_context()
        bash = context.get_resource("bash", ResourceType.TOOL)
        assert "command" in bash.metadata.args_schema["properties"]
        result = to_tool_response(bash.call(command="echo hello"))
        assert "Command rejected" in result.get_text()
        skills = context.get_resource(SKILLS_CONFIG, ResourceType.SKILLS)
        assert context.resolve_skill_names_for_sources(skills.sources) == ["guide"]
        assert "guide" in context.generate_available_skills_prompt("guide")
        (directory,) = context.get_skill_dirs("guide")
        assert (Path(directory) / "SKILL.md").is_file()
        load = context.get_resource("load_skill", ResourceType.TOOL)
        assert "guide contents" in to_tool_response(load.call(name="guide")).get_text()
        search = cache.get_resource("search", ResourceType.TOOL)
        assert search.metadata.description == "Search docs"
        assert "query" in search.metadata.args_schema["properties"]
        result = to_tool_response(search.call(query="flink"))
        assert result.get_text() == "No relevant documents found."
        store.query.assert_called_once()
        query = store.query.call_args.args[0]
        assert (query.query_text, query.limit) == ("flink", 7)
        return True
    finally:
        cache.close()


def media_response() -> ToolResponse:
    """Return media and non-UTF8 binary application data."""
    return ToolResponse(
        blocks=[
            TextBlock(text="before"),
            ImageBlock.from_bytes("image/png", b"\xff\x00"),
            TextBlock(text="after"),
        ],
        metadata={"binary": b"\xff\x00"},
    )


def check_java_response(adapter: Any, class_name: str) -> bool:
    """Check the Java adapter's response after actual JNI conversion to Python."""
    tool = FunctionTool(
        func=JavaFunction(
            qualname=class_name, method_name="mediaResponse", parameter_types=[]
        )
    )
    tool.set_java_resource_adapter(adapter)
    response = tool.call()
    assert response == media_response()
    assert (
        response.model_copy(update={"call_id": "call"}).to_result_block().metadata == {}
    )
    return True


def failed_response() -> ToolResponse:
    """Return a failed response whose model-facing blocks differ from its error."""
    return ToolResponse(
        blocks=[TextBlock(text="model sees this")],
        error_message="diagnostic only",
    )


def check_java_failed_response(adapter: Any, class_name: str) -> bool:
    """Check a failed Java response after actual JNI conversion to Python."""
    tool = FunctionTool(
        func=JavaFunction(
            qualname=class_name, method_name="failedResponse", parameter_types=[]
        )
    )
    tool.set_java_resource_adapter(adapter)
    response = tool.call()
    assert response.is_error()
    assert response.error_message == "diagnostic only"
    assert response.blocks == (TextBlock(text="model sees this"),)
    assert response == failed_response()
    return True
