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
import importlib
import json
import typing
from asyncio import CancelledError as AsyncCancelledError
from collections.abc import Callable, Mapping
from concurrent.futures import CancelledError
from functools import lru_cache
from typing import TYPE_CHECKING, Any, Dict, cast

import cloudpickle
from pydantic import JsonValue, TypeAdapter

from flink_agents.api.chat_message import (
    AudioBlock,
    DataContentBlock,
    DocumentBlock,
    ImageBlock,
    MessageRole,
    VideoBlock,
)
from flink_agents.api.decision_models import DecisionRequest
from flink_agents.api.events.event import Event, InputEvent
from flink_agents.api.hooks import ToolHookContext
from flink_agents.api.media import (
    AsyncJobModel,
    BaseImageGenerationModelSetup,
    BaseSpeechSynthesisModelSetup,
    BaseTranscriptionModelSetup,
    BaseVideoGenerationModelSetup,
    MediaJob,
    MediaJobError,
    MediaJobTimeoutError,
)
from flink_agents.api.media.media_model_setup import _MediaTask
from flink_agents.api.memory.long_term_memory import MemorySet, MemorySetItem
from flink_agents.api.rerank_models.rerank_model import (
    BaseRerankModelSetup,
    RerankDocument,
    RerankQuery,
)
from flink_agents.api.resource import Resource, ResourceType
from flink_agents.api.tools.tool import Tool, ToolMetadata
from flink_agents.api.vector_stores.vector_store import (
    BaseVectorStore,
    CollectionManageableVectorStore,
    Document,
    VectorStoreQuery,
    VectorStoreQueryMode,
)
from flink_agents.plan.function import _TOOL_RESULT_MARKER
from flink_agents.plan.resource.java.conversions import (
    from_java_chat_message as from_java_chat_message,
)
from flink_agents.plan.resource.java.conversions import (
    from_java_chat_result as from_java_chat_result,
)
from flink_agents.plan.resource.java.conversions import (
    from_java_document as from_java_document,
)
from flink_agents.plan.resource.java.java_resource_wrapper import (
    CallableJavaTool,
    JavaHookedMCPTool,
    JavaPrompt,
    JavaResourceContextWrapper,
    JavaTool,
)
from flink_agents.plan.resource_provider import (
    JAVA_RESOURCE_MAPPING,
    get_resource_class,
)
from flink_agents.runtime.memory.event_attachment_utils import load_event_attachments

if TYPE_CHECKING:
    from flink_agents.api.decision_models import (
        BaseDecisionModelConnection,
        BaseDecisionModelSetup,
    )
    from flink_agents.api.events.event import OutputEvent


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


def create_resource(
    resource_module: str, resource_clazz: str, func_kwargs: Dict[str, Any]
) -> Resource:
    """Dynamically create a resource instance from module and class name.

    Args:
        resource_module: The module path containing the resource class
        resource_clazz: The class name to instantiate
        func_kwargs: Keyword arguments to pass to the class constructor

    Returns:
        Resource: An instance of the specified resource class
    """
    module = importlib.import_module(resource_module)
    cls = getattr(module, resource_clazz)
    return cls(**func_kwargs)


def get_model_name(model_setup: Any) -> str:
    """Return the model name resolved by a Python setup."""
    return model_setup.model


def get_default_collection(store: BaseVectorStore) -> str | None:
    """Return the Python store's default collection to the Java bridge."""
    if isinstance(store, CollectionManageableVectorStore):
        return store.default_collection
    return None


def get_tool_names(model_setup: Any) -> list[str]:
    """Return initialized tool names as a flat list for the Java bridge."""
    return model_setup.get_tool_names()


def get_resource_context(j_resource_adapter: Any) -> JavaResourceContextWrapper:
    """Create a ResourceContext wrapper for Java resource adapter.

    Args:
        j_resource_adapter: Java resource adapter object

    Returns:
        JavaResourceContextWrapper: A ResourceContext that wraps the
        Java resource adapter
    """
    from flink_agents.runtime.java_resource_adapter import JavaResourceAdapterImpl

    return JavaResourceContextWrapper(JavaResourceAdapterImpl(j_resource_adapter))


def from_java_tool(j_tool: Any, adapter: Any = None, execution_metadata: dict | None = None) -> JavaTool:
    """Expose Java tool metadata and forward calls when a sync adapter is available."""
    name = j_tool.getName()
    metadata = ToolMetadata(
        name=name,
        description=j_tool.getDescription(),
        args_schema=json.loads(j_tool.getMetadata().getInputSchema()),
    )
    if adapter is not None and execution_metadata is None:
        return CallableJavaTool(metadata=metadata, j_tool=j_tool, adapter=adapter)
    if execution_metadata is not None:
        return JavaHookedMCPTool(
            metadata=metadata, handle=adapter, execution_metadata=execution_metadata
        )
    return JavaTool(metadata=metadata)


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
    from flink_agents.api.function import PythonFunction
    from flink_agents.api.tools.tool_parameter_injection import normalize_injected_args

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
    from flink_agents.api.tools.tool_parameter_injection import (
        InjectedArg,
        normalize_injected_args,
    )
    from flink_agents.plan.function import PythonFunction
    from flink_agents.plan.tools.function_tool import FunctionTool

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
    strict_target: str | None = None,
) -> Any:
    """Invoke a Python callable as a tool, passing the provided keyword arguments.

    Used by the Java-side ``PythonResourceAdapter.invokePythonTool`` so a Java host can
    dispatch a Python function tool from a Java chat model without the Python side
    needing to know about Pemja's threading model. The return value is normalized into a
    ``ToolResponse`` and wrapped in an internal envelope. Application metadata
    is passed through Pemja without JSON serialization.
    """
    result = _compiled_function_tool(module, qual_name, ()).call(**kwargs)
    return _encode_python_tool_result(result, strict_target)


def invoke_python_tool_instance(
    tool: Tool, kwargs: Dict[str, Any], strict_target: str | None = None
) -> Any:
    """Invoke a Python Tool instance and encode its result for the Java bridge."""
    return _encode_python_tool_result(tool.call(**kwargs), strict_target)


def _encode_python_tool_result(
    result: Any, strict_target: str | None = None
) -> Dict[str, Any]:
    """Encode content blocks separately from application metadata."""
    from flink_agents.plan.actions.tool_result_utils import to_tool_response

    if strict_target is not None:
        from flink_agents.plan.tools.hooked_tool import require_tool_response

        try:
            require_tool_response(strict_target, result)
        except TypeError as error:
            return {_TOOL_RESULT_MARKER: "invalid", "error": str(error)}
    response = to_tool_response(result)
    return {
        _TOOL_RESULT_MARKER: "response",
        "success": response.is_success(),
        "error": response.error_message,
        "execution_time_ms": response.execution_time_ms,
        "tool_name": response.tool_name,
        "blocks": [block.model_dump(mode="json") for block in response.blocks],
        "metadata": response.metadata,
    }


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
    from flink_agents.runtime.java_resource_adapter import JavaResourceAdapterImpl

    return JavaPrompt(
        j_prompt=j_prompt,
        j_resource_adapter=JavaResourceAdapterImpl(j_resource_adapter),
    )


def from_java_resource(type_name: str, kwargs: Dict[str, Any]) -> Resource:
    """Convert a Java resource object to a Python Resource instance.
    This function is used to convert a Java resource object to a Python Resource
    instance.

    Args:
        type_name: Java resource type name
        kwargs: Keyword arguments
    Returns:
        Resource: Python wrapper for the Java resource
    """
    class_path = JAVA_RESOURCE_MAPPING.get(ResourceType(type_name))
    if not class_path:
        err_msg = f"No Java resource mapping found for {type_name}"
        raise ValueError(err_msg)

    module_path, class_name = class_path.rsplit(".", 1)
    cls = get_resource_class(module_path, class_name)

    from flink_agents.runtime.java_resource_adapter import JavaResourceAdapterImpl

    kwargs = dict(kwargs)
    kwargs["j_resource_adapter"] = JavaResourceAdapterImpl(kwargs["j_resource_adapter"])
    return cls(**kwargs)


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


def get_long_term_memory(ctx: Any) -> Any:
    """Return ``ctx.long_term_memory`` (or ``None``). Used by the Java side to
    avoid relying on Pemja's ``PyObject.getAttr`` semantics for attributes that
    may be ``None`` or wrapped Pydantic BaseModel instances.
    """
    return ctx.long_term_memory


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
    from flink_agents.runtime.flink_metric_group import FlinkMetricGroup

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
    from flink_agents.runtime.skill.repository._materialize import MaterializerLimits
    from flink_agents.runtime.skill.repository.package_materializer import (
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


def encode_tool_hook_context(
    ctx: ToolHookContext, kwargs: Mapping[str, Any], strict_target: str | None = None
) -> dict:
    """Encode the effective request and any supplied result or rejection."""
    data = {"name": ctx.request.tool_name, "kwargs": dict(kwargs)}
    if ctx._has_result:
        data["result"] = _encode_python_tool_result(ctx.result, strict_target)
    if ctx._rejection is not None:
        data["rejection"] = ctx._rejection
    return data


def decode_tool_hook_context(
    data: dict, args: tuple = (), kwargs: dict | None = None
) -> ToolHookContext:
    """Restore a context, including positional arguments for a Python tool."""
    from flink_agents.api.hooks import ToolCallRequest, _ToolHookContext
    from flink_agents.plan.function import _decode_java_tool_result

    request = ToolCallRequest(
        data["name"], args, data["kwargs"] if kwargs is None else kwargs
    )
    ctx = _ToolHookContext(request)
    if "result" in data:
        ctx = ctx.with_result(_decode_java_tool_result(data["result"]))
    if "rejection" in data:
        ctx = ctx.reject(data["rejection"])
    return ctx


def invoke_python_tool_hook(module: str, qualname: str, data: dict) -> dict:
    """Apply one Python hook to a Java tool call on the interpreter thread."""
    from copy import deepcopy

    from flink_agents.api.function import PythonFunction
    from flink_agents.plan.tools.hooked_tool import HookedTool

    func = PythonFunction(module=module, qualname=qualname).as_callable()
    post = "result" in data
    kwargs = deepcopy(data["kwargs"]) if post else data["kwargs"]
    updated = HookedTool.resolve_hook(func)(
        decode_tool_hook_context(data, kwargs=kwargs)
    )
    if updated.request.args:
        msg = "Java tool calls require named arguments"
        raise ValueError(msg)
    return encode_tool_hook_context(
        updated,
        data["kwargs"] if post else updated.request.kwargs,
        data["name"] if data.get("require_tool_response") else None,
    )
