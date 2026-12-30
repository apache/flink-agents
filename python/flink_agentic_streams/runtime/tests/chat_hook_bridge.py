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
"""Fixtures exercised by the real Pemja chat hook tests."""

from concurrent.futures import ThreadPoolExecutor
from copy import copy
from dataclasses import replace
from decimal import Decimal
from functools import partial
from threading import current_thread
from unittest.mock import Mock

from pydantic import BaseModel
from pyflink.common.typeinfo import RowTypeInfo, Types

from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.agents.types import OutputSchema
from flink_agentic_streams.api.chat_message import ChatMessage
from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelSetup
from flink_agentic_streams.api.chat_result import ChatResult, TokenUsage
from flink_agentic_streams.api.function import JavaFunction as ApiJavaFunction
from flink_agentic_streams.api.hooks import (
    ChatCallArguments,
    ChatCallRequest,
    ChatHookContext,
    ChatHookPoint,
    Hook,
    HookTarget,
    JavaOutputSchema,
    ToolHookContext,
)
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceType
from flink_agentic_streams.api.skills import LOAD_SKILL_TOOL
from flink_agentic_streams.api.tests.model_configurations import ChatSetupConfiguration
from flink_agentic_streams.api.tools.tool import Tool, ToolMetadata
from flink_agentic_streams.plan.agent_plan import AgentPlan
from flink_agentic_streams.plan.chat.chat_hook_chain import ChatHookChain, NamedChatHook
from flink_agentic_streams.plan.chat.hooked_chat_model import HookedChatModelSetup
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.function import JavaFunction
from flink_agentic_streams.plan.hook import Hook as PlanHook
from flink_agentic_streams.plan.resource.java.java_chat_model import (
    JavaChatModelConnection,
    JavaChatModelSetup,
)

_JAVA_CHAT_HOOK_CONTEXT = "org.apache.flink.agenticstreams.api.hooks.ChatHookContext"


def before(ctx: ChatHookContext) -> ChatHookContext:
    assert ctx.request.setup_name == "setup"
    assert ctx.request.tools_allowed
    assert isinstance(ctx.request.output_schema, JavaOutputSchema)
    args = ctx.request.arguments
    assert args.model_name == "fixture"
    assert args.tool_names == ("first",)
    ctx.replace_arguments(
        replace(
            args,
            model_name="fast",
            messages=[ChatMessage.user(args.messages[0].text + "-python")],
        )
    )
    accepted = ctx.try_replace_tool_names(["second"])
    assert accepted
    return ctx


def after(ctx: ChatHookContext) -> ChatHookContext:
    assert ctx.request.arguments.model_name == "fast"
    assert isinstance(ctx.request.output_schema, JavaOutputSchema)
    temperature = ctx.request.arguments.model_params["temperature"]
    assert isinstance(temperature, Decimal)
    assert temperature == Decimal("0.25")
    assert ctx.result.response_id == "id"
    ctx.result.metadata.clear()
    return ctx.set_result_message(
        ChatMessage.assistant(ctx.result.text + "-python-post")
    )


def copy_context(ctx: ChatHookContext) -> ChatHookContext:
    return copy(ctx)


def reject(ctx: ChatHookContext) -> ChatHookContext:
    return ctx.reject_chat_call("python denied")


def broken(ctx: ChatHookContext) -> ChatHookContext:
    msg = "python hook failed"
    raise ValueError(msg)


def describe_schema(ctx: ChatHookContext) -> ChatHookContext:
    schema = ctx.request.output_schema
    return ctx.set_result_message(
        ChatMessage.assistant("absent" if schema is None else schema.description)
    )


def unchanged(ctx: ChatHookContext) -> ChatHookContext:
    return ctx


def cancelled(ctx: ChatHookContext) -> ChatHookContext:
    msg = "cancel hook"
    raise InterruptedError(msg)


def framework_fault(ctx: ChatHookContext) -> ChatHookContext:
    from flink_agentic_streams.plan.exceptions import UncapturableException

    raise UncapturableException(ValueError("framework failure"))


def tool_post(ctx: ToolHookContext) -> ToolHookContext:
    return ctx


def invalid_java_hook_plan(class_name: str) -> str:
    model = ResourceDescriptor(
        clazz="fixture.Chat", connection="connection", model="fixture"
    )
    agent = Agent().add_resource("model", ResourceType.CHAT_MODEL, model)
    fn = ApiJavaFunction(
        qualname=class_name,
        method_name="missing",
        parameter_types=[_JAVA_CHAT_HOOK_CONTEXT],
    )
    agent.add_resource("audit", ResourceType.HOOK, Hook(func=fn))
    agent.add_hooks(
        HookTarget.chat_models(["model"]),
        hook_point=ChatHookPoint.POST_CHAT,
        hooks=["audit"],
    )
    plan = AgentPlan.from_agent(agent, AgentConfiguration())
    return plan.model_dump_json(serialize_as_any=True)


def run_java_hooks(adapter):
    def bind(name: str) -> NamedChatHook:
        function = JavaFunction(
            qualname="org.apache.flink.agenticstreams.resource.test.ChatHookBridgeTest",
            method_name=name,
            parameter_types=[_JAVA_CHAT_HOOK_CONTEXT],
        )

        hook = PlanHook(function=function)
        hook.set_java_resource_adapter(adapter)
        return NamedChatHook(name, hook.for_chat())

    chain = ChatHookChain((bind("before"),), (bind("after"),))
    args = ChatCallArguments(
        [ChatMessage.user("hello")], model_name="fixture", tool_names=["first"]
    )
    request = ChatCallRequest("setup", args, OutputSchema(output_schema=ChatMessage))
    updated = chain.run_pre(request).request
    assert updated.output_schema.output_schema is ChatMessage
    assert updated.arguments.model_name == "fast"
    assert updated.arguments.tool_names == ("second",)
    result = chain.run_post(
        updated,
        ChatResult(
            message=ChatMessage.assistant(updated.arguments.messages[0].text),
            response_id="id",
            model="fast",
            finish_reason="stop",
            metadata={"source": "provider"},
        ),
    )
    assert result.metadata == {"source": "provider"}
    assert result.finish_reason == "stop"
    read_only = ChatHookChain(post=(bind("unchanged"),))
    assert read_only.run_post(updated, result) is result

    describe = ChatHookChain((bind("describeSchema"),))
    expected = f"{ChatMessage.__module__}.{ChatMessage.__qualname__}"
    assert describe.run_pre(request).result.text == expected
    row = RowTypeInfo([Types.STRING()], ["value"])
    with_row = ChatCallRequest("setup", args, OutputSchema(output_schema=row))
    assert describe.run_pre(with_row).result.text == str(row)
    assert describe.run_pre(ChatCallRequest("setup", args)).result.text == "absent"
    return {"text": result.text, "response_id": result.response_id}


def _tool(name: str, description: str) -> Tool:
    metadata = ToolMetadata(name=name, description=description, args_schema={})
    tool = Mock(spec=Tool, metadata=metadata)
    tool.name = metadata.name
    return tool


class _Answer(BaseModel):
    answer: int


def retry_with_native_conversion(journal, request_json: str, recovering: bool) -> int:
    """Run the Python retry loop against the Java runner's durable call journal."""
    import asyncio

    from flink_agentic_streams.api.events.chat_event import ChatRequestEvent
    from flink_agentic_streams.plan.actions import react_loop_budget_utils as budget
    from flink_agentic_streams.plan.actions.chat_model_action import _chat_with_retries
    from flink_agentic_streams.runtime.flink_runner_context import FlinkRunnerContext
    from flink_agentic_streams.runtime.python_java_utils import (
        convert_json_to_python_event,
    )

    steps = []

    def pre(ctx: ChatHookContext) -> ChatHookContext:
        first = not steps
        steps.append("pre")
        return ctx.replace_arguments(
            replace(
                ctx.request.arguments,
                model_name="first" if first else "retry",
                model_params={"temperature": 1 if first else 0},
            )
        )

    def post(ctx: ChatHookContext) -> ChatHookContext:
        steps.append("post")
        return ctx

    class Setup(BaseChatModelSetup):
        _setup_configuration = ChatSetupConfiguration

        def will_apply_native_structured_output_with_params(
            self, schema, overrides
        ) -> bool:
            return True

        def chat(
            self, messages, *, output_schema, model, temperature, **kwargs: object
        ) -> ChatResult:
            conversion = output_schema is not None
            if conversion:
                assert (model, temperature) == ("retry", 0)
            step = "convert" if conversion else model
            steps.append(step)
            return ChatResult(
                message=ChatMessage.assistant(
                    '{"answer":42}' if conversion else "draft"
                ),
                usage=TokenUsage(
                    prompt_tokens=1,
                    completion_tokens={"first": 1, "retry": 2, "convert": 3}[step],
                ),
                finish_reason="length" if model == "first" else "stop",
            )

    config = AgentConfiguration(
        {
            "chat.async": False,
            "model.max-retries": 1,
            "model.retry-wait-interval": "0 ms",
        }
    )
    plan = AgentPlan.from_agent(Agent(), config)
    runner = FlinkRunnerContext(journal, plan.model_dump_json(), Mock(), None)
    try:
        setup = Setup(connection="c", model="default")
        hooks = ChatHookChain(
            (NamedChatHook("select", pre),), (NamedChatHook("audit", post),)
        )
        view = HookedChatModelSetup(
            "model", setup, hooks, runner.get_resource_cache().get_chat_tool_resolver()
        )
        # Replay starts from action-entry memory. The journal restores call outcomes.
        memory = {}
        ctx = Mock(spec=FlinkRunnerContext, config=config, action_metric_group=None)
        ctx.sensory_memory = Mock(get=memory.get, set=memory.__setitem__)
        ctx.durable_execute = runner.durable_execute
        ctx.get_resource.return_value = view
        request = ChatRequestEvent.from_event(
            convert_json_to_python_event(request_json)
        )
        budget.initialize(ctx, request)
        result = asyncio.run(
            _chat_with_retries(
                request.id,
                request.model,
                request.messages,
                request.prompt_args,
                OutputSchema(output_schema=_Answer),
                ctx,
            )
        )
        assert result.structured_output.answer == 42
        expected = [] if recovering else ["pre", "first", "pre", "retry"]
        assert steps == [*expected, "convert", "post"]
        return budget.get_budget_state(ctx.sensory_memory, request.id)["tokens_left"]
    finally:
        runner.close()


class PythonSetup(BaseChatModelSetup):
    _setup_configuration = ChatSetupConfiguration

    def chat(self, messages, *, tools, model, prompt_args, output_schema):
        assert prompt_args is None
        assert output_schema is None
        assert model == "fast"
        text = "-".join(
            [*(m.text for m in messages), *(t.metadata.description for t in tools)]
        )
        return ChatResult(message=ChatMessage.assistant(text))


class ForwardingSetup(BaseChatModelSetup):
    _setup_configuration = ChatSetupConfiguration

    @property
    def model_kwargs(self) -> dict:
        return {}


def python_setup(runner, java_connection):
    root = runner.get_resource_cache()
    child = runner.get_resource_cache("child")
    for cache, name, description in [
        (root, "shared", "shared"),
        (child, "lookup", "child"),
    ]:
        cache.put(name, ResourceType.TOOL, _tool(name, description))
    owner = current_thread()

    def provide(name: str, **kwargs: object) -> Tool:
        assert current_thread() is owner
        return _tool(name, name)

    providers = child._resource_providers.setdefault(ResourceType.TOOL, {})
    for name in ("from_python", "from_java"):
        providers[name] = Mock(provide=partial(provide, name))
    if java_connection is not None:
        connection = JavaChatModelConnection(
            java_connection, root.get_java_resource_adapter()
        )
        root.put("c", ResourceType.CHAT_MODEL_CONNECTION, connection)
    setup_type = PythonSetup if java_connection is None else ForwardingSetup
    setup = setup_type(
        resource_context=root.get_resource_context(),
        connection="c",
        model="fixture",
        tools=[_tool("lookup", "root"), _tool(LOAD_SKILL_TOOL, "skills")],
        skill_discovery_prompt="Available skills",
    )
    if java_connection is not None:
        setup.open()
    root.put("model", ResourceType.CHAT_MODEL, setup)
    return setup


def call_from_python(resource, runner, use_worker: bool):
    from flink_agentic_streams.plan.actions.chat_model_action import (
        _prepare_chat,
        _run_pre_hooks,
    )

    root = runner.get_resource_cache()
    child = runner.get_resource_cache("child")
    setup = (
        JavaChatModelSetup(resource, root.get_java_resource_adapter())
        if resource is not None
        else root.get_resource("model", ResourceType.CHAT_MODEL)
    )

    def invoke(cache, names: list[str], worker: bool = False) -> str:
        def select(ctx: ChatHookContext) -> ChatHookContext:
            args = ctx.request.arguments
            assert [m.text for m in args.messages] == ["hello"]
            assert args.tool_names == ("lookup", LOAD_SKILL_TOOL)
            return ctx.replace_arguments(
                replace(args, model_name="fast", tool_names=names)
            )

        hooks = ChatHookChain((NamedChatHook("select", select),))
        view = HookedChatModelSetup(
            "model", setup, hooks, cache.get_chat_tool_resolver()
        )
        pre = _run_pre_hooks(
            view,
            [ChatMessage.user("hello")],
            {},
            None,
            gated=False,
            closing=False,
        )
        assert pre.completed is None
        call = _prepare_chat(
            view,
            pre,
            None,
            gated=False,
            closing=False,
        )
        if worker:
            with ThreadPoolExecutor(max_workers=1) as pool:
                outcome = pool.submit(call).result()
        else:
            outcome = call()
        assert outcome.error is None, outcome.error
        if resource is not None and cache is child:
            # Quality checks use the calling scope even when the Java setup is wrapped.
            (lookup,) = view._resolve_selected_tools(["lookup"])
            assert lookup.metadata.description == "child"
        direct = view.chat([ChatMessage.user("hello")], schema_instruction="schema")
        assert direct.text == "schema-" + outcome.response.text
        return outcome.response.text

    result = invoke(child, ["lookup", "from_python", "shared"], use_worker)
    assert invoke(root, ["lookup"]) == "hello-root"
    return result
