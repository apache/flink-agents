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
import typing
from asyncio import CancelledError as AsyncCancelledError
from collections.abc import Callable, Mapping
from concurrent.futures import CancelledError
from functools import lru_cache
from typing import TYPE_CHECKING, Any, Dict, cast

import cloudpickle
from pydantic import JsonValue, TypeAdapter

from flink_agentic_streams.api.chat_message import (
    AudioBlock,
    DataContentBlock,
    DocumentBlock,
    ImageBlock,
    MessageRole,
    VideoBlock,
)
from flink_agentic_streams.api.decision_models import DecisionRequest
from flink_agentic_streams.api.events.event import Event, InputEvent
from flink_agentic_streams.api.media import (
    AsyncJobModel,
    BaseImageGenerationModelSetup,
    BaseSpeechSynthesisModelSetup,
    BaseTranscriptionModelSetup,
    BaseVideoGenerationModelSetup,
    MediaJob,
    MediaJobError,
    MediaJobTimeoutError,
)
from flink_agentic_streams.api.media.media_model_setup import _MediaTask
from flink_agentic_streams.api.memory.long_term_memory import MemorySet, MemorySetItem
from flink_agentic_streams.api.rerank_models.rerank_model import (
    BaseRerankModelSetup,
    RerankDocument,
    RerankQuery,
)
from flink_agentic_streams.api.resource import Resource, ResourceType
from flink_agentic_streams.api.tools.tool import Tool, ToolType
from flink_agentic_streams.api.vector_stores.vector_store import (
    BaseVectorStore,
    CollectionManageableVectorStore,
    Document,
    VectorStoreQuery,
    VectorStoreQueryMode,
)
from flink_agentic_streams.plan.function import _encode_python_tool_result
from flink_agentic_streams.plan.hook import (
    Hook,
    decode_tool_hook_context,
    encode_tool_hook_context,
)
from flink_agentic_streams.plan.resource.java.conversions import (
    from_java_chat_message as from_java_chat_message,
)
from flink_agentic_streams.plan.resource.java.conversions import (
    from_java_chat_result as from_java_chat_result,
)
from flink_agentic_streams.plan.resource.java.conversions import (
    from_java_document as from_java_document,
)
from flink_agentic_streams.plan.resource.java.java_resource_wrapper import (
    JavaPrompt,
    JavaTool,
    read_java_tool_metadata,
)
from flink_agentic_streams.runtime.memory.event_attachment_utils import (
    load_event_attachments,
)
from flink_agentic_streams.runtime.resource_cache import ResourceCache

if TYPE_CHECKING:
    from flink_agentic_streams.api.chat_message import ChatMessage
    from flink_agentic_streams.api.chat_models.chat_model import BaseChatModelConnection
    from flink_agentic_streams.api.chat_result import ChatResult
    from flink_agentic_streams.api.decision_models import (
        BaseDecisionModelConnection,
        BaseDecisionModelSetup,
    )
    from flink_agentic_streams.api.events.event import OutputEvent


def call_decision_model(
    resource: "BaseDecisionModelConnection | BaseDecisionModelSetup",
    request_json: str,
    model: str | None,
    request_params: Mapping[str, JsonValue] | None = None,
) -> dict[str, str]:
    """Return a tagged decision result or cancellation signal for the Java bridge."""
    request = DecisionRequest.model_validate_json(request_json)
    try:
        result = (
            resource.decide(request, request_params=request_params)
            if model is None
            else resource.decide(request, model=model, request_params=request_params)
        )
    except InterruptedError as error:
        return {"status": "INTERRUPTED", "message": str(error)}
    except (CancelledError, AsyncCancelledError) as error:
        return {"status": "CANCELLED", "message": str(error)}
    return {"status": "SUCCESS", "result": result.model_dump_json()}


def convert_to_python_object(bytesObject: bytes) -> Any:
    """Used for deserializing Python objects (e.g. durable execution results)."""
    return cloudpickle.loads(bytesObject)


def convert_to_python_key_text(bytes_object: bytes, serialization: str) -> str:
    """Return the textual identity for a serialized or explicitly typed bytes key."""
    if serialization == "pickled":
        return str(cloudpickle.loads(bytes_object))
    return str(bytes_object)


def convert_json_to_python_event(event_json: str) -> Event:
    """Deserialize a JSON string into a Python Event object.

    Called from Java via PythonActionExecutor to convert a Java Event
    (serialized as JSON) into a Python Event for action dispatch. Known
    built-in event types are restored to their concrete subclass by
    ``Event.from_json``; user-defined types remain generic ``Event``
    instances. ``SubClass.from_event(event)`` is idempotent, so actions that
    still reconstruct their own subtype keep working.
    """
    return Event.from_json(event_json)


def load_event_attachments_for_action(event: Event, ctx: Any) -> Event:
    """Load attachment values before invoking a Python action."""
    load_event_attachments(event, ctx)
    return event


def wrap_to_input_event(bytesObject: bytes) -> str:
    """Wrap data to python input event and serialize as JSON.

    Returns:
        JSON string of the InputEvent
    """
    event = InputEvent(input=cloudpickle.loads(bytesObject))
    return event.model_dump_json()


def get_output_from_output_event(event_json: str) -> Any:
    """Get output data from OutputEvent JSON and serialize."""
    # convert_json_to_python_event restores built-in events to their concrete
    # subclass (the registry reconstructs and validates them), so it is used directly.
    event = cast("OutputEvent", convert_json_to_python_event(event_json))
    return cloudpickle.dumps(event.output)


def get_model_name(model_setup: Any) -> str:
    """Return the model name resolved by a Python setup."""
    return model_setup.model


def supports_collection_management(store: BaseVectorStore) -> bool:
    """Return whether the Python store supports creating and deleting collections."""
    return isinstance(store, CollectionManageableVectorStore)


def get_default_collection(store: CollectionManageableVectorStore) -> str | None:
    """Return the Python store's default collection to the Java bridge."""
    return store.default_collection


def get_tool_names(model_setup: Any) -> list[str]:
    """Return initialized tool names as a flat list for the Java bridge."""
    return model_setup.get_tool_names()


def prepare_chat_tools(setup: Any, names: list, cache: ResourceCache) -> None:
    """Initialize tools in the Java caller's peer Python cache before dispatch."""
    cache.get_chat_tool_resolver().resolve(setup, names)


def chat_with_tool_names(
    setup: Any,
    messages: list,
    names: list,
    params: dict,
    schema_instruction: str | None,
    cache: ResourceCache,
) -> dict:
    """Resolve tools in the Java caller's peer Python cache."""
    from flink_agentic_streams.api.chat_message import ChatMessage
    from flink_agentic_streams.plan.chat.hooked_chat_model import call_with_tools

    prepared = [ChatMessage.model_validate(message) for message in messages]
    tools = cache.get_chat_tool_resolver().resolve(setup, names)
    result = call_with_tools(
        setup, prepared, names, tools, params, None, schema_instruction
    )
    return result.model_dump(mode="json")


def get_resource(cache: ResourceCache, name: str, resource_type: str) -> Resource:
    """Look up an instance in the native cache that owns this scope."""
    from flink_agentic_streams.plan.chat.hooked_chat_model import HookedChatModelSetup

    # A parent may have returned a view. Java applies its own hooks to the proxy.
    resource = cache._get_resource(name, ResourceType(resource_type))
    return (
        resource._delegate if isinstance(resource, HookedChatModelSetup) else resource
    )


def get_mcp_resources(
    cache: ResourceCache, server_name: str, resource_type: str
) -> list[Resource]:
    """Return the Python instances registered at startup before applying tool hooks."""
    result = cache.get_resource_context().get_mcp_resources(server_name)
    if resource_type == ResourceType.TOOL.value:
        return result.tools
    if resource_type == ResourceType.PROMPT.value:
        return result.prompts
    msg = f"Unsupported MCP resource type: {resource_type}"
    raise ValueError(msg)


def chat_with_java_tools(
    connection: "BaseChatModelConnection",
    messages: list["ChatMessage"],
    metadata: list[dict[str, str]],
    model_params: dict[str, Any],
) -> "ChatResult":
    """Bind Java tool definitions to the request without retaining Java instances."""
    tools = [JavaTool(metadata=read_java_tool_metadata(item)) for item in metadata]
    return connection.chat(messages=messages, tools=tools, **model_params)


def get_python_tool_metadata(
    module: str, qual_name: str, injected_args: list[str] | None = None
) -> Dict[str, str]:
    """Introspect a Python callable into the flat tool-metadata shape expected by
    the Java-side ``PythonResourceAdapter.getPythonToolMetadata``.

    Mirrors the Python side's eager-metadata derivation for
    ``PythonFunction``-backed ``FunctionTool``s. Returns the same flat String map
    shape ``JavaResourceAdapter.getJavaToolMetadata`` returns in the reverse
    direction, with ``name``, ``description``, ``inputSchema``, and optional
    ``injectedArgs`` JSON. The Java side rebuilds ``ToolMetadata`` and merges
    callable-declared injected args from these String fields only, avoiding
    pemja's SIGSEGV when wrapping arbitrary Python objects on non-main
    interpreter threads.
    """
    from flink_agentic_streams.api.function import PythonFunction
    from flink_agentic_streams.api.tools.tool_parameter_injection import (
        normalize_injected_args,
    )

    callable_ = PythonFunction(module=module, qualname=qual_name).as_callable()
    declared = normalize_injected_args(getattr(callable_, "_injected_args", None))
    tool = _compiled_function_tool(
        module, qual_name, tuple(sorted(set(injected_args or ()) | set(declared)))
    )
    return {
        "name": tool.metadata.name,
        "description": tool.metadata.description,
        "inputSchema": json.dumps(tool.metadata.args_schema),
        "injectedArgs": _dump_injected_args(declared),
    }


def _dump_injected_args(injected_args: Dict[str, Any]) -> str:
    return json.dumps(
        {name: spec.model_dump(mode="json") for name, spec in injected_args.items()}
    )


@lru_cache(maxsize=256)
def _compiled_function_tool(module: str, qual_name: str, injected_names: tuple) -> Any:
    # Module globals and Pydantic classes are local to each Pemja interpreter.
    from flink_agentic_streams.api.tools.tool_parameter_injection import (
        InjectedArg,
        normalize_injected_args,
    )
    from flink_agentic_streams.plan.function import PythonFunction
    from flink_agentic_streams.plan.tools.function_tool import FunctionTool

    function = PythonFunction(module=module, qualname=qual_name)
    declared = normalize_injected_args(
        getattr(function.as_callable(), "_injected_args", None)
    )
    return FunctionTool(
        func=function,
        injected_args={
            name: declared.get(name, InjectedArg.from_sensory_memory(name))
            for name in injected_names
        },
    )


def invoke_python_tool(
    module: str,
    qual_name: str,
    kwargs: Dict[str, Any],
    injected_args: list[str] | None = None,
) -> Any:
    """Invoke a Python callable as a tool, passing the provided keyword arguments.

    Used by the Java-side ``PythonResourceAdapter.invokePythonTool`` so a Java host can
    dispatch a Python function tool from a Java chat model without the Python side
    needing to know about Pemja's threading model. The return value is normalized into a
    ``ToolResponse`` and wrapped in an internal envelope. Application metadata
    is passed through Pemja without JSON serialization. Invalid arguments are returned
    as a failed response, because Java cannot read the feedback from a Python exception.
    ``injected_args`` names the arguments that must not be mentioned to the model.
    """
    from flink_agentic_streams.plan.actions.tool_result_utils import (
        tool_execution_failure,
    )
    from flink_agentic_streams.plan.exceptions import InvalidToolArgumentsError

    tool = _compiled_function_tool(
        module, qual_name, tuple(sorted(set(injected_args or ())))
    )
    try:
        result = tool.call(**kwargs)
    except InvalidToolArgumentsError as error:
        if error.model_feedback is None:
            raise
        result = tool_execution_failure(None, error)
    return _encode_python_tool_result(result)


def invoke_python_tool_instance(tool: Tool, kwargs: Dict[str, Any]) -> Any:
    """Invoke a Python Tool instance and encode its result for the Java bridge."""
    # MCP arguments may include names such as "self" or "tool_name".
    result = (
        tool.call(kwargs) if tool.tool_type() == ToolType.MCP else tool.call(**kwargs)
    )
    return _encode_python_tool_result(result)


def from_java_prompt(j_prompt: Any, j_resource_adapter: Any) -> JavaPrompt:
    """Convert a Java prompt object to a Python JavaPrompt instance.

    The wrapper formats messages through the Java bridge rather than on the Java
    instance, because building that call needs a ``MessageRole`` handle and Pemja
    resolves class names through the JVM system class loader. Both formatting
    methods therefore act on the same Java prompt, through the bridge.

    Args:
        j_prompt: Java prompt object to be wrapped
        j_resource_adapter: Java resource bridge, wrapped for Python

    Returns:
        JavaPrompt: Python wrapper for the Java prompt
    """
    from flink_agentic_streams.runtime.java_resource_adapter import (
        JavaResourceAdapterImpl,
    )

    return JavaPrompt(
        j_prompt=j_prompt,
        j_resource_adapter=JavaResourceAdapterImpl(j_resource_adapter),
    )


def embedding_result_to_java(result: Any) -> Dict[str, Any]:
    """Convert an embedding result into Pemja-safe Python primitives."""
    usage = result.token_usage
    return {
        "embeddings": result.embeddings,
        "token_usage": (
            None
            if usage is None
            else {
                "prompt_tokens": usage.prompt_tokens,
                "total_tokens": usage.total_tokens,
            }
        ),
    }


_EMBEDDING_BLOCK_ADAPTER = TypeAdapter(DataContentBlock)
_EMBEDDING_BLOCKS_ADAPTER = TypeAdapter(list[DataContentBlock])


def call_embedding(
    embedding_model: Any,
    content: str | dict | list[str] | list[dict],
    kwargs: Dict[str, Any],
) -> Any:
    """Restore any data blocks and pass content positionally to the Python model."""
    if isinstance(content, dict):
        content = _EMBEDDING_BLOCK_ADAPTER.validate_python(content)
    elif isinstance(content, list) and content and isinstance(content[0], dict):
        content = _EMBEDDING_BLOCKS_ADAPTER.validate_python(content)
    return embedding_result_to_java(embedding_model.embed(content, **kwargs))


def update_java_chat_message(value: Any) -> dict:
    """Extract fields on the interpreter thread for Java-owned conversions."""
    return value.model_dump(mode="json")


def update_java_document(document: Document, j_document: Any) -> None:
    """Update a Java document using Python document."""
    j_document.setContent(document.content)
    j_document.setId(document.id)
    j_document.setMetadata(document.metadata)
    if document.embedding:
        j_document.setEmbedding(tuple(document.embedding))


def from_java_vector_store_query(j_query: Any) -> VectorStoreQuery:
    """Convert a Java vector store query to a Python query."""
    return VectorStoreQuery(
        mode=VectorStoreQueryMode(j_query.getMode().getValue()),
        query_text=j_query.getQueryText(),
        limit=j_query.getLimit(),
        collection_name=j_query.getCollection(),
        filters=j_query.getFilters(),
        extra_args=j_query.getExtraArgs(),
    )


def from_java_message_role(j_role: Any) -> MessageRole:
    """Convert a Java message role to a Python message role."""
    return MessageRole(j_role.getValue())


def get_java_tool_metadata_from_tool(tool: Tool) -> typing.Dict[str, str]:
    """Retrieve Java format tool metadata from a tool input schema string."""
    return {
        "name": tool.name,
        "description": tool.metadata.description,
        "inputSchema": json.dumps(tool.metadata.args_schema),
    }


def to_python_memory_set(
    name: str,
    partition_key: str,
    observation_id: str = "",
    observation_suppressed: bool = False,  # noqa: FBT001
) -> MemorySet:
    """Build a Python ``MemorySet`` from the fields the Java side holds. Used by the
    Java ``Mem0LongTermMemory`` wrapper to forward calls into Python
    ``Mem0LongTermMemory``, which reads the action context off the set rather than
    off itself, so the context has to travel with each forwarded call.
    """
    return MemorySet(
        name=name,
        partition_key=partition_key,
        observation_id=observation_id,
        observation_suppressed=observation_suppressed,
    )


def mem0_items_to_java(
    items: typing.List[MemorySetItem],
) -> typing.List[Dict[str, Any]]:
    """Convert a list of ``MemorySetItem`` to plain dicts so the Java side can
    consume them without PyObject reflection. Datetimes are serialised to ISO 8601
    strings; ``None`` fields are preserved.
    """
    return [
        {
            "memory_set_name": it.memory_set_name,
            "id": it.id,
            "value": it.value,
            "created_at": it.created_at.isoformat() if it.created_at else None,
            "updated_at": it.updated_at.isoformat() if it.updated_at else None,
            "additional_metadata": it.additional_metadata,
        }
        for it in items
    ]


def call_method(obj: Any, method_name: str, kwargs: Dict[str, Any]) -> Any:
    """Calls a method on `obj` by name and passes in positional and keyword arguments.

    Parameters:
        obj: Any Python object
        method_name: A string representing the name of the method to call
        kwargs: Keyword arguments to pass to the method

    Returns:
        The return value of the method

    Raises:
        AttributeError: If the object does not have the specified method
    """
    if not hasattr(obj, method_name):
        err_msg = f"Object {obj} has no attribute '{method_name}'"
        raise AttributeError(err_msg)

    method = getattr(obj, method_name)
    return method(**kwargs)


def set_metric_group(obj: Resource, j_metric_group: Any) -> None:
    """Bind a Java metric group to a Python resource."""
    from flink_agentic_streams.runtime.flink_metric_group import FlinkMetricGroup

    metric_group = (
        FlinkMetricGroup(j_metric_group) if j_metric_group is not None else None
    )
    obj.set_metric_group(metric_group)


def materialize_package_skills(
    package: str,
    resource: str,
    target_dir: str,
    max_download_bytes: int,
    max_extract_entry_bytes: int,
    max_extract_total_bytes: int,
    max_extract_entries: int,
) -> None:
    """Extract a package source into a directory owned by the Java caller."""
    from flink_agentic_streams.runtime.skill.repository._materialize import (
        MaterializerLimits,
    )
    from flink_agentic_streams.runtime.skill.repository.package_materializer import (
        materialize_package,
    )

    materialize_package(
        package,
        resource,
        target_dir,
        limits=MaterializerLimits(
            max_download_bytes=max_download_bytes,
            max_extract_entry_bytes=max_extract_entry_bytes,
            max_extract_total_bytes=max_extract_total_bytes,
            max_extract_entries=max_extract_entries,
        ),
    )


_MEDIA_INPUTS = {
    _MediaTask.SPEECH_SYNTHESIS: TypeAdapter(str),
    _MediaTask.TRANSCRIPTION: TypeAdapter(AudioBlock | VideoBlock),
}
_IMAGE_INPUTS = TypeAdapter(list[ImageBlock])
_VIDEO_INPUTS = TypeAdapter(list[ImageBlock | AudioBlock | VideoBlock | DocumentBlock])
_QUERY = TypeAdapter(RerankQuery)
_DOCUMENTS = TypeAdapter(list[RerankDocument])


def _media_failure(error: MediaJobError) -> dict[str, Any]:
    payload: dict[str, Any] = {
        "status": "TIMEOUT" if isinstance(error, MediaJobTimeoutError) else "JOB_ERROR",
        "job": error.job.model_dump_json(),
        "job_status": error.status.value,
        "code": error.code,
        "message": error.message,
    }
    if isinstance(error, MediaJobTimeoutError):
        payload["timeout"] = error.timeout
    return payload


def _invocation_success(value: Any) -> dict[str, Any]:
    """Wrap a finished Python result for the Java bridge."""
    result = None if value is None else value.model_dump_json()
    return {"status": "SUCCESS", "result": result}


def _resource_outcome(
    function: Callable[..., Any], *args: Any, **kwargs: Any
) -> dict[str, Any]:
    """Preserve native Python cancellation signals across Pemja."""
    try:
        return _invocation_success(function(*args, **kwargs))
    except InterruptedError as error:
        return {"status": "INTERRUPTED", "message": str(error)}
    except (CancelledError, AsyncCancelledError) as error:
        return {"status": "CANCELLED", "message": str(error)}


def _media_outcome(
    function: Callable[..., Any], *args: Any, **kwargs: Any
) -> dict[str, Any]:
    """Preserve media job failures as structured outcomes for the Java bridge."""
    try:
        return _resource_outcome(function, *args, **kwargs)
    except MediaJobError as error:
        return _media_failure(error)


_CAPABILITY_TASKS: tuple[tuple[type[Any], _MediaTask], ...] = (
    (BaseSpeechSynthesisModelSetup, _MediaTask.SPEECH_SYNTHESIS),
    (BaseTranscriptionModelSetup, _MediaTask.TRANSCRIPTION),
    (BaseImageGenerationModelSetup, _MediaTask.IMAGE_GENERATION),
    (BaseVideoGenerationModelSetup, _MediaTask.VIDEO_GENERATION),
)
_MEDIA_OPTIONS = TypeAdapter(dict[str, Any])


def inspect_media_model(resource: Any) -> dict[str, Any]:
    """Identify the capability, async support, and metadata of a Python MEDIA_MODEL."""
    matched = [task for base, task in _CAPABILITY_TASKS if isinstance(resource, base)]
    if len(matched) != 1:
        msg = (
            f"Media model resource {type(resource).__name__} must extend "
            f"exactly one media capability setup, found {len(matched)}."
        )
        raise TypeError(msg)
    info: dict[str, Any] = {
        "task": matched[0].value,
        "async": isinstance(resource, AsyncJobModel),
        "model": getattr(resource, "model", None),
        "connection": getattr(resource, "connection", None),
    }
    if matched[0] is _MediaTask.SPEECH_SYNTHESIS:
        info["voice"] = getattr(resource, "voice", None)
    return info


def _media_input(task: _MediaTask, input_json: str) -> tuple[Any, dict[str, Any]]:
    if task in _MEDIA_INPUTS:
        return _MEDIA_INPUTS[task].validate_json(input_json), {}
    content = json.loads(input_json)
    prompt = content.get("prompt")
    if prompt is None:
        prompt = ""
    if task is _MediaTask.IMAGE_GENERATION:
        media = {"images": _IMAGE_INPUTS.validate_python(content.get("images") or [])}
    else:
        media = {"media": _VIDEO_INPUTS.validate_python(content.get("media") or [])}
    return prompt, media


def _model_parameters(model_parameters_json: str | None) -> dict[str, Any] | None:
    if model_parameters_json is None:
        return None
    return _MEDIA_OPTIONS.validate_json(model_parameters_json)


def _speech_voice_kwargs(
    capability: _MediaTask, params: dict[str, Any] | None
) -> dict[str, Any]:
    if (
        capability is _MediaTask.SPEECH_SYNTHESIS
        and params is not None
        and params.get("voice") is not None
    ):
        return {"voice": params.pop("voice")}
    return {}


def call_media_model_generate(
    resource: Any,
    task: str,
    input_json: str,
    timeout: float | None,
    model_parameters_json: str | None = None,
) -> dict[str, Any]:
    """Generate media via a Python MEDIA_MODEL resource for the Java bridge."""
    capability = _MediaTask(task)
    content, media = _media_input(capability, input_json)
    params = _model_parameters(model_parameters_json)
    if capability is _MediaTask.SPEECH_SYNTHESIS:
        extra = _speech_voice_kwargs(capability, params)
        return _media_outcome(
            resource.synthesize,
            content,
            **extra,
            model_parameters=params,
            timeout=timeout,
        )
    method = (
        resource.transcribe
        if capability is _MediaTask.TRANSCRIPTION
        else resource.generate
    )
    return _media_outcome(
        method, content, **media, model_parameters=params, timeout=timeout
    )


def call_media_model_submit(
    resource: Any,
    task: str,
    input_json: str,
    model_parameters_json: str | None = None,
) -> dict[str, Any]:
    """Submit a media task via a Python MEDIA_MODEL resource for the Java bridge."""
    capability = _MediaTask(task)
    content, media = _media_input(capability, input_json)
    params = _model_parameters(model_parameters_json)
    extra = _speech_voice_kwargs(capability, params)
    return _media_outcome(
        resource.submit, content, **media, **extra, model_parameters=params
    )


def call_media_model_fetch(resource: Any, job_json: str) -> dict[str, Any]:
    """Fetch a media job via a Python MEDIA_MODEL resource for the Java bridge."""
    job = MediaJob.model_validate_json(job_json)
    return _media_outcome(resource.fetch, job)


def call_media_model_cancel(resource: Any, job_json: str) -> dict[str, Any]:
    """Cancel a media job via a Python MEDIA_MODEL resource for the Java bridge."""
    job = MediaJob.model_validate_json(job_json)
    return _media_outcome(resource.cancel, job)


def inspect_rerank_model(resource: BaseRerankModelSetup) -> dict[str, str]:
    """Return the connection name and model resolved by the Python setup."""
    return {"connection": resource.connection, "model": resource.model}


def call_rerank_model(
    resource: Any,
    query_json: str,
    documents_json: str,
    model_parameters_json: str | None,
    timeout: float | None,
    model: str | None = None,
) -> dict[str, Any]:
    """Rerank documents and return a tagged JSON result for the Java bridge."""
    query = _QUERY.validate_json(query_json)
    documents = _DOCUMENTS.validate_json(documents_json)
    params = _model_parameters(model_parameters_json)
    return _resource_outcome(
        resource.rerank,
        query,
        documents,
        model_parameters=params,
        timeout=timeout,
        **({"model": model} if model is not None else {}),
    )


@lru_cache(maxsize=256)
def _compiled_python_hook(module: str, qualname: str) -> Hook:
    from flink_agentic_streams.plan.function import PythonFunction

    return Hook(function=PythonFunction(module=module, qualname=qualname))


def clear_compiled_function_caches() -> None:
    """Release tools and hooks bound to the previous dependency generation."""
    _compiled_function_tool.cache_clear()
    _compiled_python_hook.cache_clear()


def validate_python_tool_hook(module: str, qualname: str) -> None:
    """Resolve a Python hook for the Java runtime without executing it."""
    _compiled_python_hook(module, qualname).validate_for_tool()


def invoke_python_tool_hook(module: str, qualname: str, data: dict) -> dict:
    """Apply one Python hook to a Java tool call on the interpreter thread."""
    from copy import deepcopy

    post = "result" in data
    kwargs = deepcopy(data["kwargs"]) if post else data["kwargs"]
    updated = _compiled_python_hook(module, qualname).call(
        decode_tool_hook_context(data, kwargs=kwargs)
    )
    if updated.request.args:
        msg = "Java tool calls require named arguments"
        raise ValueError(msg)
    return encode_tool_hook_context(
        updated,
        data["kwargs"] if post else updated.request.kwargs,
    )


def validate_python_chat_hook(module: str, qualname: str) -> None:
    """Resolve a Python chat hook without executing it."""
    _compiled_python_hook(module, qualname).validate_for_chat()


def invoke_python_chat_hook(module: str, qualname: str, data: dict) -> dict:
    """Invoke a Python hook from Java without returning Python object handles."""
    from flink_agentic_streams.plan.chat.hook_context_codec import (
        decode_context,
        encode_changes,
    )
    from flink_agentic_streams.plan.exceptions import (
        is_cancellation,
        raise_if_uncapturable,
    )

    try:
        context = decode_context(data)
        _compiled_python_hook(module, qualname).call_chat(context)
        return encode_changes(context, post=data["result"] is not None)
    except BaseException as error:
        raise_if_uncapturable(error)
        if is_cancellation(error):
            # Pemja otherwise erases Python cancellation types.
            return {"cancelled": str(error)}
        raise
