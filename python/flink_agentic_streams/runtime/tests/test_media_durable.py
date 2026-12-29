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
#  limitations under the License.
#################################################################################
from typing import TYPE_CHECKING, Any

import cloudpickle
import httpx
import pytest

from flink_agentic_streams.api.chat_message import VideoBlock
from flink_agentic_streams.api.media import MediaJob, MediaResult
from flink_agentic_streams.api.resource import (
    ResourceDescriptor,
    ResourceName,
    ResourceType,
)
from flink_agentic_streams.integrations.common.dashscope.utils import create_client
from flink_agentic_streams.plan.configuration import AgentConfiguration
from flink_agentic_streams.plan.exceptions import is_cancellation
from flink_agentic_streams.plan.resource_provider import PythonResourceProvider
from flink_agentic_streams.runtime.durable_execution import durable_identity_for_call
from flink_agentic_streams.runtime.flink_runner_context import FlinkRunnerContext
from flink_agentic_streams.runtime.resource_cache import ResourceCache
from flink_agentic_streams.runtime.tests.test_durable_exception import (
    _INTERRUPTED,
    _java_error,
)
from flink_agentic_streams.runtime.tests.test_flink_runner_context_reconcilable import (
    _close_runner_context,
    _create_runner_context,
    _FakeJavaRunnerContext,
    _run_async,
)

if TYPE_CHECKING:
    from dashscope import Client


class _Service:
    """External job state survives client and resource recreation."""

    def __init__(self) -> None:
        self.submits = 0
        self.queries: list[str] = []
        self.clients: list[httpx.Client] = []

    def create_client(self, **kwargs: Any) -> "Client":
        client = create_client(**kwargs)
        self.clients.append(client.transport.http_client)
        return client

    def handle_request(self, request: httpx.Request) -> httpx.Response:
        if request.method == "POST":
            assert request.url.path.endswith("/video-generation/video-synthesis")
            self.submits += 1
            return httpx.Response(200, json={"output": {"task_id": "job-1"}})
        assert request.method == "GET"
        self.queries.append(request.url.path)
        if len(self.queries) == 1:
            output = {"task_status": "PENDING"}
        elif len(self.queries) == 2:
            raise _java_error(_INTERRUPTED)
        else:
            output = {
                "task_status": "SUCCEEDED",
                "video_url": "https://example.test/out.mp4",
            }
        return httpx.Response(200, json={"output": output})


@pytest.fixture
def service(monkeypatch: pytest.MonkeyPatch) -> _Service:
    service = _Service()

    def send(_transport: httpx.HTTPTransport, request: httpx.Request) -> httpx.Response:
        return service.handle_request(request)

    monkeypatch.setattr(httpx.HTTPTransport, "handle_request", send)
    monkeypatch.setattr(
        "flink_agentic_streams.integrations.common.dashscope.utils.create_client",
        service.create_client,
    )
    return service


def _resource_cache() -> ResourceCache:
    descriptor = ResourceDescriptor(
        clazz=ResourceName.MediaModel.DASHSCOPE_CONNECTION,
        api_key="sk-test",
        workspace="ws-test",
    )
    resource_provider = PythonResourceProvider.get(
        "media", descriptor, ResourceType.MEDIA_MODEL_CONNECTION
    )
    video_descriptor = ResourceDescriptor(
        clazz=ResourceName.MediaModel.DASHSCOPE_VIDEO_GENERATION_SETUP,
        connection="media",
        model="happyhorse-1.1-t2v",
    )
    video_provider = PythonResourceProvider.get(
        "video", video_descriptor, ResourceType.MEDIA_MODEL
    )
    return ResourceCache(
        {
            ResourceType.MEDIA_MODEL_CONNECTION: {"media": resource_provider},
            ResourceType.MEDIA_MODEL: {"video": video_provider},
        },
        AgentConfiguration(),
    )


class _Clock:
    def __init__(self) -> None:
        self.now = 0.0

    def monotonic(self) -> float:
        return self.now

    def sleep(self, seconds: float) -> None:
        self.now += seconds


def _execute(
    ctx: FlinkRunnerContext, asynchronous: bool, func: Any, *args: Any, **kwargs: Any
) -> Any:
    if asynchronous:
        return _run_async(ctx.durable_execute_async(func, *args, **kwargs))
    return ctx.durable_execute(func, *args, **kwargs)


@pytest.mark.parametrize("asynchronous", [False, True])
def test_interrupted_wait_replays_the_submitted_job(
    asynchronous: bool, monkeypatch: pytest.MonkeyPatch, service: _Service
) -> None:
    """A recreated provider resumes the persisted job after an interrupted wait."""
    monkeypatch.setattr(
        "flink_agentic_streams.api.media.async_job_model.time",
        _Clock(),
    )
    cache = _resource_cache()
    connection = cache.get_resource("media", ResourceType.MEDIA_MODEL_CONNECTION)
    model = cache.get_resource("video", ResourceType.MEDIA_MODEL)

    def submit_job() -> MediaJob:
        return model.submit("a cat")

    def wait_job(job: MediaJob) -> MediaResult[VideoBlock]:
        return model.wait(job)

    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        job = _execute(ctx, asynchronous, submit_job)
        with pytest.raises(RuntimeError) as raised:
            _execute(ctx, asynchronous, wait_job, job, durable_id=f"wait:{job.job_id}")
    finally:
        _close_runner_context(ctx)
        cache.close()

    assert is_cancellation(raised.value)
    assert service.submits == 1
    assert service.queries == ["/api/v1/tasks/job-1", "/api/v1/tasks/job-1"]
    assert [slot.status for slot in store.call_results] == (
        ["SUCCEEDED", "PENDING"] if asynchronous else ["SUCCEEDED"]
    )
    assert store.call_results[0].exception_payload is None
    stored_job = cloudpickle.loads(store.call_results[0].result_payload)
    assert stored_job == job
    assert store.current_call_index == (2 if asynchronous else 1)

    store.current_call_index = 0
    cache = _resource_cache()
    recovered_connection = cache.get_resource(
        "media", ResourceType.MEDIA_MODEL_CONNECTION
    )
    recovered_model = cache.get_resource("video", ResourceType.MEDIA_MODEL)
    assert recovered_connection is not connection
    assert recovered_model is not model
    model = recovered_model
    ctx = _create_runner_context(store)
    try:
        recovered = _execute(ctx, asynchronous, submit_job)
        result = _execute(
            ctx,
            asynchronous,
            wait_job,
            recovered,
            durable_id=f"wait:{recovered.job_id}",
        )
    finally:
        _close_runner_context(ctx)
        cache.close()

    assert service.submits == 1
    assert recovered == job
    assert recovered is not job
    assert service.queries == ["/api/v1/tasks/job-1"] * 3
    assert len(service.clients) == 2
    for client in service.clients:
        assert client.is_closed
    assert result == MediaResult[VideoBlock](
        content=[VideoBlock.from_url("video/mp4", "https://example.test/out.mp4")]
    )
    assert [slot.status for slot in store.call_results] == ["SUCCEEDED", "SUCCEEDED"]
    stored_result = cloudpickle.loads(store.call_results[1].result_payload)
    assert stored_result == result


def _setup_resource_cache(
    *,
    image_setup_name: str = "poster_a",
    image_model: str = "wanx2.1-t2i-turbo",
    video_setup_name: str = "video_a",
    video_model: str = "happyhorse-1.1-t2v",
    connection_name: str = "media",
) -> ResourceCache:
    connection_desc = ResourceDescriptor(
        clazz=ResourceName.MediaModel.DASHSCOPE_CONNECTION,
        api_key="sk-test",
        workspace="ws-test",
    )
    image_desc = ResourceDescriptor(
        clazz=ResourceName.MediaModel.DASHSCOPE_IMAGE_GENERATION_SETUP,
        connection=connection_name,
        model=image_model,
    )
    video_desc = ResourceDescriptor(
        clazz=ResourceName.MediaModel.DASHSCOPE_VIDEO_GENERATION_SETUP,
        connection=connection_name,
        model=video_model,
    )
    return ResourceCache(
        {
            ResourceType.MEDIA_MODEL_CONNECTION: {
                connection_name: PythonResourceProvider.get(
                    connection_name,
                    connection_desc,
                    ResourceType.MEDIA_MODEL_CONNECTION,
                )
            },
            ResourceType.MEDIA_MODEL: {
                image_setup_name: PythonResourceProvider.get(
                    image_setup_name, image_desc, ResourceType.MEDIA_MODEL
                ),
                video_setup_name: PythonResourceProvider.get(
                    video_setup_name, video_desc, ResourceType.MEDIA_MODEL
                ),
            },
        },
        AgentConfiguration(),
    )


@pytest.mark.parametrize("asynchronous", [False, True])
def test_named_media_model_setup_replays_submitted_job(
    asynchronous: bool, monkeypatch: pytest.MonkeyPatch, service: _Service
) -> None:
    """Named setups replay bound submit/wait methods and honor explicit durable ids."""
    monkeypatch.setattr(
        "flink_agentic_streams.api.media.async_job_model.time",
        _Clock(),
    )

    cache = _setup_resource_cache()
    promo = cache.get_resource("video_a", ResourceType.MEDIA_MODEL)
    store = _FakeJavaRunnerContext()
    ctx = _create_runner_context(store)
    try:
        job = _execute(ctx, asynchronous, promo.submit, "a cat")
        with pytest.raises(RuntimeError) as raised:
            _execute(
                ctx, asynchronous, promo.wait, job, durable_id=f"wait:{job.job_id}"
            )
    finally:
        _close_runner_context(ctx)
        cache.close()

    assert is_cancellation(raised.value)
    assert service.submits == 1

    store.current_call_index = 0
    cache = _setup_resource_cache()
    recovered_promo = cache.get_resource("video_a", ResourceType.MEDIA_MODEL)
    assert recovered_promo is not promo
    ctx = _create_runner_context(store)
    try:
        recovered_job = _execute(ctx, asynchronous, recovered_promo.submit, "a cat")
        result = _execute(
            ctx,
            asynchronous,
            recovered_promo.wait,
            recovered_job,
            durable_id=f"wait:{recovered_job.job_id}",
        )
    finally:
        _close_runner_context(ctx)
        cache.close()

    assert service.submits == 1
    assert recovered_job == job
    assert result == MediaResult[VideoBlock](
        content=[VideoBlock.from_url("video/mp4", "https://example.test/out.mp4")]
    )

    submit_id = durable_identity_for_call(recovered_promo.submit, ("a cat",), {})
    assert submit_id != durable_identity_for_call(
        recovered_promo.submit, ("a dog",), {}
    )
    assert store.call_results[1].function_id == f"wait:{job.job_id}"
