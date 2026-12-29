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
"""DashScope media connection and capability setups with a shared client."""

import time
from abc import ABC
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, replace
from pathlib import PurePosixPath
from typing import TYPE_CHECKING, Any, ClassVar, TypeVar, cast
from urllib.parse import parse_qs, quote, urlparse

import dashscope
import httpx
from dashscope.errors import DashScopeError, check_response, response_json
from pydantic import Field
from typing_extensions import override

from flink_agentic_streams.api.api_versions import V1_0_0
from flink_agentic_streams.api.chat_message import (
    AudioBlock,
    DataContentBlock,
    DocumentBlock,
    ImageBlock,
    TextBlock,
    UnsupportedContentBlockError,
    UrlSource,
    VideoBlock,
)
from flink_agentic_streams.api.configuration import NumericRange
from flink_agentic_streams.api.media import (
    AsyncJobModel,
    BaseImageGenerationModelSetup,
    BaseMediaModelConnection,
    BaseMediaModelSetup,
    BaseMediaModelSetupConfiguration,
    BaseSpeechSynthesisModelSetup,
    BaseTranscriptionModelSetup,
    BaseVideoGenerationModelSetup,
    MediaJob,
    MediaJobError,
    MediaJobState,
    MediaJobStatus,
    MediaResult,
)
from flink_agentic_streams.api.media.media_job import validate_positive_seconds
from flink_agentic_streams.api.resource import ResourceName
from flink_agentic_streams.api.resource_option import ResourceOption
from flink_agentic_streams.api.stability import experimental
from flink_agentic_streams.integrations.common.dashscope.configuration import (
    DashScopeClientConfiguration,
    merge_model_options,
    model_kwargs,
)
from flink_agentic_streams.integrations.common.dashscope.utils import (
    DashScopeClientMixin,
    media_source_url,
    usage_counters,
)

if TYPE_CHECKING:
    from dashscope.resources._jobs import Job


_DAY_MS = 24 * 60 * 60 * 1000
_PROVIDER_LABEL = "DashScope"
_ROLES_REQUIRED = "video_media_roles is required when media is not empty."
_VIDEO_MEDIA_SCHEMES = frozenset({"http", "https", "oss"})
_AUDIO_MEDIA_TYPES = {
    "mp3": "audio/mpeg",
    "wav": "audio/wav",
    "opus": "audio/ogg",
    "pcm": "audio/pcm",
}
# In SDK 2.1 these model families submit messages to image-generation. Other
# model names default to text2image, which takes a different input format.
_IMAGE_JOB_MODEL_PREFIXES = (
    "wan2.6-t2i",
    "wan2.6-image",
    "wan2.7-image",
    "kling-image",
    "vidu-image",
    "z-image",
)
_TASK_STATUS = {
    "PENDING": MediaJobStatus.PENDING,
    "SUSPENDED": MediaJobStatus.PENDING,
    "RUNNING": MediaJobStatus.RUNNING,
    "SUCCEEDED": MediaJobStatus.SUCCEEDED,
    "FAILED": MediaJobStatus.FAILED,
    "CANCELED": MediaJobStatus.CANCELED,
}


ResultT = TypeVar("ResultT", bound=MediaResult)


def _require_dashscope_connection(
    connection: BaseMediaModelConnection,
) -> "DashScopeMediaModelConnection":
    if not isinstance(connection, DashScopeMediaModelConnection):
        msg = (
            "DashScope setup requires a DashScopeMediaModelConnection, "
            f"got {type(connection).__name__}."
        )
        raise TypeError(msg)
    return connection


@experimental(since=V1_0_0)
class DashScopeMediaConnectionConfiguration(DashScopeClientConfiguration):
    """DashScope media connection parameters."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.MediaModel.DASHSCOPE_CONNECTION


class DashScopeMediaModelConnection(DashScopeClientMixin, BaseMediaModelConnection):
    """DashScope media connection managing a shared SDK client.

    Register ``ResourceDescriptor(clazz=ResourceName.MediaModel.DASHSCOPE_CONNECTION)``
    and declare ``DashScope*ModelSetup`` resources (such as
    ``DashScopeSpeechSynthesisModelSetup``, ``DashScopeTranscriptionModelSetup``,
    ``DashScopeImageGenerationModelSetup``, or ``DashScopeVideoGenerationModelSetup``)
    referencing it by resource name.

    The connection resolves an omitted API key from ``DASHSCOPE_API_KEY`` at
    construction and creates the shared client in ``open()``.
    SDK retries default to zero. Local SDK configuration files are disabled.
    Closing a setup detaches it. Only the connection closes the shared client.

    Attributes:
    ----------
    api_key : str | None
        DashScope API key. Falls back to ``DASHSCOPE_API_KEY``.
    workspace : str | None
        Bailian workspace id. With ``region``, it selects the workspace
        gateway ``https://{workspace}.{region}.maas.aliyuncs.com``.
    region : str | None
        Gateway region. Omit to use the SDK region settings.
    base_url : str | None
        Replaces the SDK-derived address when set. The value is the API root,
        including its path, and is not given an extra ``/api/v1``.
    max_retries : int
        Maximum SDK retries per request. Defaults to zero.
    timeout : float
        Timeout in seconds for one HTTP request. Defaults to 60.
    """

    _configuration: ClassVar[type[DashScopeClientConfiguration]] = (
        DashScopeMediaConnectionConfiguration
    )

    def __init__(self, **kwargs: Any) -> None:
        """Validate descriptor options before resolving the API key."""
        super().__init__(**self._configuration._parse_resource_arguments(kwargs))


@experimental(since=V1_0_0)
class DashScopeMediaSetupConfiguration(BaseMediaModelSetupConfiguration):
    """DashScope parameters shared by the four media capabilities."""

    ADDITIONAL_KWARGS: ClassVar[ResourceOption[dict]] = ResourceOption(
        "additional_kwargs",
        dict,
        default={},
        description="Extra provider parameters overriding named media options.",
    )
    MODEL_OPTIONS: ClassVar[tuple[ResourceOption, ...]] = ()

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Apply overrides only to the selected capability's model options."""
        super().__init__(
            merge_model_options(arguments, (self.MODEL, *self.MODEL_OPTIONS))
        )


class _DashScopeMediaSetupMixin(BaseMediaModelSetup, ABC):
    """Shared DashScope setup parameters and connection helpers."""

    _setup_configuration: ClassVar[type[DashScopeMediaSetupConfiguration]]
    additional_kwargs: dict[str, Any] = Field(
        default_factory=DashScopeMediaSetupConfiguration.ADDITIONAL_KWARGS.get_default_value
    )

    @property
    @override
    def model_kwargs(self) -> dict[str, Any]:
        """Return the effective parameters for this capability."""
        return model_kwargs(
            self, self._setup_configuration.MODEL_OPTIONS, self.additional_kwargs
        )

    @override
    def open(self) -> None:
        """Resolve and validate the backing DashScope media connection."""
        super().open()
        _require_dashscope_connection(self._get_connection())

    def _connection(self) -> DashScopeMediaModelConnection:
        return cast("DashScopeMediaModelConnection", self._get_connection())

    def _client(self) -> dashscope.Client:
        return self._connection()._sdk_client

    def _request_parameters(
        self, model_parameters: Mapping[str, Any] | None
    ) -> dict[str, Any]:
        if model_parameters is not None and "model" in model_parameters:
            msg = "model_parameters cannot override the setup's model."
            raise ValueError(msg)
        parameters = {**self.model_kwargs, **(model_parameters or {})}
        parameters.pop("model", None)
        return parameters


@experimental(since=V1_0_0)
class DashScopeSpeechSynthesisSetupConfiguration(DashScopeMediaSetupConfiguration):
    """DashScope speech synthesis setup parameters."""

    RESOURCE_NAME: ClassVar[str] = (
        ResourceName.MediaModel.DASHSCOPE_SPEECH_SYNTHESIS_SETUP
    )

    VOICE: ClassVar[ResourceOption[str]] = ResourceOption(
        "voice",
        str,
        description="Default voice identifier. Supply it here or per call.",
    )
    FORMAT: ClassVar[ResourceOption[str]] = ResourceOption(
        "format",
        str,
        description="Output audio format such as mp3, wav, pcm or opus.",
    )
    SAMPLE_RATE: ClassVar[ResourceOption[int]] = ResourceOption(
        "sample_rate",
        int,
        constraint=NumericRange.greater_than(0),
        description="Output audio sample rate in Hz.",
    )
    LANGUAGE_TYPE: ClassVar[ResourceOption[str]] = ResourceOption(
        "language_type",
        str,
        description="Language hint for speech synthesis.",
    )
    MODEL_OPTIONS = (VOICE, FORMAT, SAMPLE_RATE, LANGUAGE_TYPE)

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Check the optional default voice after applying speech overrides."""
        super().__init__(arguments)
        voice = self.get(self.VOICE)
        if voice is not None and not voice.strip():
            msg = "voice must be a non-blank string."
            raise ValueError(msg)


class DashScopeSpeechSynthesisModelSetup(
    BaseSpeechSynthesisModelSetup,
    _DashScopeMediaSetupMixin,
):
    """DashScope text-to-speech model setup (synchronous)."""

    _setup_configuration = DashScopeSpeechSynthesisSetupConfiguration

    format: str | None = None
    sample_rate: int | None = None
    language_type: str | None = None

    @override
    def synthesize(
        self,
        text: str,
        *,
        voice: str | None = None,
        model_parameters: Mapping[str, Any] | None = None,
        timeout: float | None = None,
    ) -> MediaResult[AudioBlock]:
        """Synthesize text with one synchronous HTTP POST request."""
        parameters = self._request_parameters(model_parameters)
        if voice is not None:
            parameters["voice"] = voice
        resolved_voice = parameters.pop("voice", None)
        if not isinstance(resolved_voice, str) or not resolved_voice.strip():
            msg = "Speech synthesis requires a voice."
            raise ValueError(msg)
        audio_format = parameters.pop("format", None)
        sample_rate = parameters.pop("sample_rate", None)
        language_type = parameters.pop("language_type", None)
        if not isinstance(text, str):
            msg = "Speech synthesis requires a string."
            raise TypeError(msg)
        if not text:
            msg = "Speech synthesis requires non-empty text."
            raise ValueError(msg)
        timeout = (
            None
            if timeout is None
            else validate_positive_seconds(timeout, "request timeout")
        )
        synthesized = self._client().audio.tts.http.synthesize(
            text,
            model=self.model,
            voice=resolved_voice,
            format=audio_format,
            sample_rate=sample_rate,
            language_type=language_type,
            extra_input=parameters or None,
            timeout=timeout,
        )
        audio_url = synthesized.audio_url
        if not isinstance(audio_url, str) or not audio_url:
            msg = "Speech synthesis did not return an audio URL."
            raise ValueError(msg)
        expires_at = synthesized.expires_at
        if isinstance(expires_at, int) and not isinstance(expires_at, bool):
            expires_at_ms = expires_at * 1000
        else:
            expires_at_ms = _result_expiry_ms(audio_url)
        return MediaResult[AudioBlock](
            content=[
                AudioBlock.from_url(
                    _audio_media_type(audio_format, audio_url),
                    audio_url,
                )
            ],
            expires_at_ms=expires_at_ms,
            usage=usage_counters(synthesized.usage),
            request_id=synthesized.request_id or None,
        )


def _submitted_job(task_id: str) -> MediaJob:
    submitted_at_ms = int(time.time() * 1000)
    return MediaJob(
        job_id=task_id,
        submitted_at_ms=submitted_at_ms,
        expires_at_ms=submitted_at_ms + _DAY_MS,
    )


def _fetch_task(
    fetch: Callable[[str], "Job"],
    job: MediaJob,
    *,
    normalize: Callable[["_TaskSnapshot"], "_TaskSnapshot"] | None = None,
) -> "_TaskSnapshot":
    """Read one task snapshot, keeping task failures distinct from query failures."""
    try:
        observed = fetch(quote(job.job_id, safe=""))
    except DashScopeError as exc:
        # The SDK raises for a failed task even when the GET itself succeeded.
        body = exc.body if isinstance(exc.body, dict) else {}
        output = body.get("output")
        if not isinstance(output, dict) or (
            _media_job_status(output.get("task_status")) is not MediaJobStatus.FAILED
        ):
            raise
        status = MediaJobStatus.FAILED
        code = body.get("code")
        message = body.get("message")
        request_id = exc.request_id
        usage = body.get("usage")
    else:
        status = _media_job_status(observed.status)
        output = observed.output or {}
        code = observed.code
        message = observed.message
        request_id = observed.request_id
        usage = observed.usage
    snapshot = _TaskSnapshot(
        status=status,
        output=output,
        code=code or output.get("code") or None,
        message=message or output.get("message") or None,
        usage=usage,
        request_id=request_id or None,
    )
    return snapshot if normalize is None else normalize(snapshot)


def _fetch_job_state(
    fetch: Callable[[str], "Job"],
    job: MediaJob,
    state_type: type[MediaJobState[ResultT]],
    media_result: Callable[["_TaskSnapshot"], ResultT],
    *,
    normalize: Callable[["_TaskSnapshot"], "_TaskSnapshot"] | None = None,
) -> MediaJobState[ResultT]:
    """Query the common task endpoint and decode a completed result."""
    snapshot = _fetch_task(fetch, job, normalize=normalize)
    if snapshot.status is MediaJobStatus.SUCCEEDED:
        return state_type(
            job=job,
            status=snapshot.status,
            result=media_result(snapshot),
        )
    return state_type(
        job=job,
        status=snapshot.status,
        error_code=None if snapshot.code is None else str(snapshot.code),
        error_message=None if snapshot.message is None else str(snapshot.message),
    )


def _cancel_task(
    cancel: Callable[[str], "Job"],
    fetch: Callable[[str], "Job"],
    job: MediaJob,
    *,
    normalize: Callable[["_TaskSnapshot"], "_TaskSnapshot"] | None = None,
) -> None:
    """Cancel a pending task, reporting its observed status if it cannot be canceled."""
    try:
        cancel(quote(job.job_id, safe=""))
    except DashScopeError as exc:
        if exc.code != "UnsupportedOperation":
            raise
        try:
            snapshot = _fetch_task(fetch, job, normalize=normalize)
        except (DashScopeError, httpx.HTTPError) as query_error:
            reason = (
                "only a pending task can be canceled, and its status could not be read"
            )
            raise MediaJobError(
                job, MediaJobStatus.UNKNOWN, exc.code, reason
            ) from query_error
        status = snapshot.status
        reason = f"only a pending task can be canceled, got {status.value}"
        raise MediaJobError(job, status, exc.code, reason) from exc


def _normalize_transcription_snapshot(snapshot: "_TaskSnapshot") -> "_TaskSnapshot":
    """Treat a failed file as a failed transcription task."""
    for item in snapshot.output.get("results") or []:
        if not isinstance(item, dict):
            continue
        if str(item.get("subtask_status", "")).upper() == "FAILED":
            return replace(
                snapshot,
                status=MediaJobStatus.FAILED,
                code=item.get("code") or snapshot.code,
                message=item.get("message") or snapshot.message,
            )
    return snapshot


def _image_media_result(snapshot: "_TaskSnapshot") -> MediaResult[ImageBlock]:
    urls = _generated_image_urls(snapshot.output)
    if not urls:
        msg = "A succeeded image task did not return an image URL."
        raise ValueError(msg)
    expiries = [
        expiry for url in urls if (expiry := _result_expiry_ms(url)) is not None
    ]
    return _task_result(
        MediaResult[ImageBlock],
        snapshot,
        [ImageBlock.from_url("image/png", url) for url in urls],
        expires_at_ms=min(expiries) if len(expiries) == len(urls) else None,
    )


def _video_media_result(snapshot: "_TaskSnapshot") -> MediaResult[VideoBlock]:
    url = snapshot.output.get("video_url")
    if not isinstance(url, str) or not url:
        msg = "A succeeded video task did not return a video URL."
        raise ValueError(msg)
    return _task_result(
        MediaResult[VideoBlock],
        snapshot,
        [VideoBlock.from_url("video/mp4", url)],
        expires_at_ms=_result_expiry_ms(url),
    )


@experimental(since=V1_0_0)
class DashScopeTranscriptionSetupConfiguration(DashScopeMediaSetupConfiguration):
    """DashScope transcription setup parameters."""

    RESOURCE_NAME: ClassVar[str] = ResourceName.MediaModel.DASHSCOPE_TRANSCRIPTION_SETUP

    LANGUAGE_HINTS: ClassVar[ResourceOption[list]] = ResourceOption(
        "language_hints",
        list,
        description="BCP-47 or DashScope codes for the spoken languages.",
    )
    DIARIZATION_ENABLED: ClassVar[ResourceOption[bool]] = ResourceOption(
        "diarization_enabled",
        bool,
        description="Enable speaker diarization.",
    )
    SPEAKER_COUNT: ClassVar[ResourceOption[int]] = ResourceOption(
        "speaker_count",
        int,
        constraint=NumericRange.greater_than(0),
        description="Expected number of speakers for diarization.",
    )
    CHANNEL_ID: ClassVar[ResourceOption[list]] = ResourceOption(
        "channel_id",
        list,
        description="Zero-based audio channel indices to transcribe.",
    )
    MODEL_OPTIONS = (LANGUAGE_HINTS, DIARIZATION_ENABLED, SPEAKER_COUNT, CHANNEL_ID)

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate each language hint and audio channel after merging overrides."""
        super().__init__(arguments)
        if any(
            not isinstance(hint, str) or not hint.strip()
            for hint in self.get(self.LANGUAGE_HINTS) or []
        ):
            msg = "language_hints must contain non-blank strings."
            raise ValueError(msg)
        if any(
            type(channel) is not int or channel < 0
            for channel in self.get(self.CHANNEL_ID) or []
        ):
            msg = "channel_id must contain non-negative integers."
            raise ValueError(msg)


class DashScopeTranscriptionModelSetup(
    BaseTranscriptionModelSetup,
    _DashScopeMediaSetupMixin,
    AsyncJobModel[MediaResult[TextBlock]],
):
    """DashScope file-transcription model setup backed by resumable provider jobs."""

    _state_type: ClassVar[type[MediaJobState[MediaResult[TextBlock]]]] = MediaJobState[
        MediaResult[TextBlock]
    ]

    _setup_configuration = DashScopeTranscriptionSetupConfiguration

    language_hints: list[str] | None = None
    diarization_enabled: bool | None = None
    speaker_count: int | None = None
    channel_id: list[int] | None = None

    @override
    def transcribe(
        self,
        audio: AudioBlock | VideoBlock,
        *,
        model_parameters: Mapping[str, Any] | None = None,
        timeout: float | None = None,
    ) -> MediaResult[TextBlock]:
        """Submit one recording and wait for its transcription."""
        return self._submit_and_wait(
            audio, model_parameters=model_parameters, timeout=timeout
        )

    @override
    def submit(
        self,
        audio: AudioBlock | VideoBlock,
        *,
        model_parameters: Mapping[str, Any] | None = None,
    ) -> MediaJob:
        """Submit one recording using the file-transcription protocol."""
        file_url = _transcription_file_url(audio)
        parameters = self._request_parameters(model_parameters)
        created = self._client().audio.asr.jobs.create(
            model=self.model,
            file_urls=[file_url],
            parameters=parameters,
        )
        return _submitted_job(created.task_id)

    @override
    def fetch(self, job: MediaJob) -> MediaJobState[MediaResult[TextBlock]]:
        """Query the transcription task status once."""
        return _fetch_job_state(
            self._client().audio.asr.jobs.fetch,
            job,
            self._state_type,
            self._media_result,
            normalize=_normalize_transcription_snapshot,
        )

    @override
    def cancel(self, job: MediaJob) -> None:
        """Cancel a pending transcription task."""
        client = self._client()
        # DashScope exposes the common task cancellation endpoint on images.jobs.
        _cancel_task(
            client.images.jobs.cancel,
            client.audio.asr.jobs.fetch,
            job,
            normalize=_normalize_transcription_snapshot,
        )

    def _media_result(self, snapshot: "_TaskSnapshot") -> MediaResult[TextBlock]:
        url = _transcription_result_url(snapshot.output)
        # The signed result URL uses a separate request without SDK credentials.
        response = httpx.get(url, timeout=self._connection().timeout)
        response.raise_for_status()
        payload = response.json()
        if not isinstance(payload, dict):
            msg = "A transcription result must be a JSON object."
            raise TypeError(msg)
        return _task_result(
            MediaResult[TextBlock],
            snapshot,
            _transcript_blocks(payload),
            metadata={"transcription": payload},
        )


@experimental(since=V1_0_0)
class _GenerationConfiguration(DashScopeMediaSetupConfiguration):
    """Shared image and video generation parameters."""

    PROMPT_EXTEND: ClassVar[ResourceOption[bool]] = ResourceOption(
        "prompt_extend",
        bool,
        description="Enable prompt extension.",
    )
    WATERMARK: ClassVar[ResourceOption[bool]] = ResourceOption(
        "watermark",
        bool,
        description="Apply a DashScope watermark.",
    )
    SEED: ClassVar[ResourceOption[int]] = ResourceOption(
        "seed",
        int,
        constraint=NumericRange.at_least(0),
        description="Random seed for reproducible generation.",
    )
    MODEL_OPTIONS = (PROMPT_EXTEND, WATERMARK, SEED)


@experimental(since=V1_0_0)
class DashScopeImageGenerationSetupConfiguration(_GenerationConfiguration):
    """DashScope image generation setup parameters."""

    RESOURCE_NAME: ClassVar[str] = (
        ResourceName.MediaModel.DASHSCOPE_IMAGE_GENERATION_SETUP
    )

    SIZE: ClassVar[ResourceOption[str]] = ResourceOption(
        "size",
        str,
        description="Generated image dimensions, for example 1024*1024.",
    )
    N: ClassVar[ResourceOption[int]] = ResourceOption(
        "n",
        int,
        constraint=NumericRange.greater_than(0),
        description="Number of images to generate.",
    )
    NEGATIVE_PROMPT: ClassVar[ResourceOption[str]] = ResourceOption(
        "negative_prompt",
        str,
        description="Elements to exclude from the image.",
    )
    MODEL_OPTIONS = (SIZE, N, NEGATIVE_PROMPT, *_GenerationConfiguration.MODEL_OPTIONS)


class DashScopeImageGenerationModelSetup(
    BaseImageGenerationModelSetup,
    _DashScopeMediaSetupMixin,
    AsyncJobModel[MediaResult[ImageBlock]],
):
    """DashScope image generation and editing setup backed by resumable jobs."""

    _state_type: ClassVar[type[MediaJobState[MediaResult[ImageBlock]]]] = MediaJobState[
        MediaResult[ImageBlock]
    ]

    _setup_configuration = DashScopeImageGenerationSetupConfiguration

    size: str | None = None
    n: int | None = None
    negative_prompt: str | None = None
    prompt_extend: bool | None = None
    watermark: bool | None = None
    seed: int | None = None

    @override
    def generate(
        self,
        prompt: str,
        *,
        images: Sequence[ImageBlock] | None = None,
        model_parameters: Mapping[str, Any] | None = None,
        timeout: float | None = None,
    ) -> MediaResult[ImageBlock]:
        """Submit an image generation task and wait for its result."""
        return self._submit_and_wait(
            prompt, images=images, model_parameters=model_parameters, timeout=timeout
        )

    @override
    def submit(
        self,
        prompt: str,
        *,
        images: Sequence[ImageBlock] | None = None,
        model_parameters: Mapping[str, Any] | None = None,
    ) -> MediaJob:
        """Submit a prompt and optional reference images for image generation."""
        parameters = self._request_parameters(model_parameters)
        image_input = {
            "messages": [
                {
                    "role": "user",
                    "content": _image_generation_content(prompt, images),
                }
            ],
        }
        client = self._client()
        if self.model.startswith(_IMAGE_JOB_MODEL_PREFIXES):
            # Applying the complete input after SDK media preprocessing keeps a
            # prompt that looks like a local filename literal and preserves order.
            created = client.images.jobs.create(
                model=self.model,
                extra_body={"input": image_input},
                parameters=parameters or None,
            )
            task_id = created.task_id
        else:
            body: dict[str, Any] = {"model": self.model, "input": image_input}
            if parameters:
                body["parameters"] = parameters
            response = client.transport.request(
                "POST",
                "/services/aigc/image-generation/generation",
                json=body,
                headers={"X-DashScope-Async": "enable"},
            )
            check_response(response)
            output = response_json(response).get("output")
            task_id = output.get("task_id") if isinstance(output, dict) else None
        if not isinstance(task_id, str) or not task_id:
            msg = "Image generation did not return a task id."
            raise ValueError(msg)
        return _submitted_job(task_id)

    @override
    def fetch(self, job: MediaJob) -> MediaJobState[MediaResult[ImageBlock]]:
        """Query the image generation task status once."""
        return _fetch_job_state(
            self._client().images.jobs.fetch, job, self._state_type, _image_media_result
        )

    @override
    def cancel(self, job: MediaJob) -> None:
        """Cancel a pending image generation task."""
        jobs = self._client().images.jobs
        _cancel_task(jobs.cancel, jobs.fetch, job)


@experimental(since=V1_0_0)
class DashScopeVideoGenerationSetupConfiguration(_GenerationConfiguration):
    """DashScope video generation setup parameters."""

    RESOURCE_NAME: ClassVar[str] = (
        ResourceName.MediaModel.DASHSCOPE_VIDEO_GENERATION_SETUP
    )

    SIZE: ClassVar[ResourceOption[str]] = ResourceOption(
        "size",
        str,
        description="Output video dimensions, for example 1280*720.",
    )
    RESOLUTION: ClassVar[ResourceOption[str]] = ResourceOption(
        "resolution",
        str,
        description="Output resolution preset, for example 720P.",
    )
    RATIO: ClassVar[ResourceOption[str]] = ResourceOption(
        "ratio",
        str,
        description="Output aspect ratio.",
    )
    DURATION: ClassVar[ResourceOption[int]] = ResourceOption(
        "duration",
        int,
        constraint=NumericRange.greater_than(0),
        description="Target video duration in seconds.",
    )
    VIDEO_MEDIA_ROLES: ClassVar[ResourceOption[list]] = ResourceOption(
        "video_media_roles",
        list,
        description="Roles in the order of the input media blocks.",
    )
    MODEL_OPTIONS = (
        SIZE,
        RESOLUTION,
        RATIO,
        DURATION,
        VIDEO_MEDIA_ROLES,
        *_GenerationConfiguration.MODEL_OPTIONS,
    )

    def __init__(self, arguments: Mapping[str, Any]) -> None:
        """Validate role names before a request supplies the matching media."""
        super().__init__(arguments)
        if any(
            not isinstance(role, str) or not role.strip()
            for role in self.get(self.VIDEO_MEDIA_ROLES) or []
        ):
            msg = "video_media_roles must contain non-blank strings."
            raise ValueError(msg)


class DashScopeVideoGenerationModelSetup(
    BaseVideoGenerationModelSetup,
    _DashScopeMediaSetupMixin,
    AsyncJobModel[MediaResult[VideoBlock]],
):
    """DashScope video generation setup backed by resumable provider jobs."""

    _state_type: ClassVar[type[MediaJobState[MediaResult[VideoBlock]]]] = MediaJobState[
        MediaResult[VideoBlock]
    ]

    _setup_configuration = DashScopeVideoGenerationSetupConfiguration

    size: str | None = None
    resolution: str | None = None
    ratio: str | None = None
    duration: int | None = None
    video_media_roles: list[str] | None = None
    prompt_extend: bool | None = None
    watermark: bool | None = None
    seed: int | None = None

    @override
    def generate(
        self,
        prompt: str = "",
        *,
        media: Sequence[ImageBlock | AudioBlock | VideoBlock | DocumentBlock]
        | None = None,
        model_parameters: Mapping[str, Any] | None = None,
        timeout: float | None = None,
    ) -> MediaResult[VideoBlock]:
        """Submit a video generation task and wait for its result."""
        return self._submit_and_wait(
            prompt, media=media, model_parameters=model_parameters, timeout=timeout
        )

    @override
    def submit(
        self,
        prompt: str = "",
        *,
        media: Sequence[ImageBlock | AudioBlock | VideoBlock | DocumentBlock]
        | None = None,
        model_parameters: Mapping[str, Any] | None = None,
    ) -> MediaJob:
        """Submit a prompt and ordered media inputs for video generation."""
        parameters = self._request_parameters(model_parameters)
        explicit_roles = (
            model_parameters is not None and "video_media_roles" in model_parameters
        )
        prompt, media_parts = _video_input(
            prompt,
            media,
            parameters.pop("video_media_roles", None),
            explicit_roles=explicit_roles,
        )
        created = self._client().videos.jobs.create(
            model=self.model,
            prompt=prompt,
            # SDK 2.1 inspects every string in media as an upload candidate.
            # Give it just the URLs for validation and OSS resolution, then
            # attach each role to its URL in the outgoing request.
            media=[{"url": part["url"]} for part in media_parts]
            if media_parts
            else None,
            extra_body={"input": {"media": media_parts}} if media_parts else None,
            parameters=parameters or None,
        )
        return _submitted_job(created.task_id)

    @override
    def fetch(self, job: MediaJob) -> MediaJobState[MediaResult[VideoBlock]]:
        """Query the video generation task status once."""
        return _fetch_job_state(
            self._client().videos.jobs.fetch, job, self._state_type, _video_media_result
        )

    @override
    def cancel(self, job: MediaJob) -> None:
        """Cancel a pending video generation task."""
        jobs = self._client().videos.jobs
        _cancel_task(jobs.cancel, jobs.fetch, job)


@dataclass(frozen=True)
class _TaskSnapshot:
    """Normalized status and result fields from one task query."""

    status: MediaJobStatus
    output: Mapping[str, Any]
    code: str | None
    message: str | None
    usage: Any
    request_id: str | None


def _media_job_status(status: object) -> MediaJobStatus:
    if not isinstance(status, str):
        return MediaJobStatus.UNKNOWN
    return _TASK_STATUS.get(status.upper(), MediaJobStatus.UNKNOWN)


def _task_result(
    result_type: type[ResultT],
    snapshot: _TaskSnapshot,
    content: Sequence[DataContentBlock],
    *,
    expires_at_ms: int | None = None,
    metadata: dict[str, Any] | None = None,
) -> ResultT:
    return result_type(
        content=list(content),
        expires_at_ms=expires_at_ms,
        usage=usage_counters(snapshot.usage),
        request_id=snapshot.request_id,
        metadata=metadata or {},
    )


def _transcription_file_url(block: AudioBlock | VideoBlock) -> str:
    """The single http or https file accepted by one transcription request."""
    if not isinstance(block, AudioBlock | VideoBlock):
        msg = "Transcription requires an AudioBlock or VideoBlock."
        raise TypeError(msg)
    if not isinstance(block.source, UrlSource):
        raise UnsupportedContentBlockError.for_block(
            _PROVIDER_LABEL, block, "transcription accepts an http or https URL"
        )
    return media_source_url(block)


def _transcription_result_url(output: Mapping[str, Any]) -> str:
    for item in output.get("results") or []:
        if isinstance(item, dict) and item.get("transcription_url"):
            url = str(item["transcription_url"])
            parsed = urlparse(url)
            if parsed.scheme not in ("http", "https") or not parsed.netloc:
                msg = "Transcription result URL must be an http or https URL."
                raise ValueError(msg)
            return url
    msg = "A succeeded transcription task did not return a result URL."
    raise ValueError(msg)


def _transcript_blocks(payload: Mapping[str, Any]) -> list[TextBlock]:
    return [
        TextBlock(text=str(item.get("text") or ""))
        for item in payload.get("transcripts") or []
        if isinstance(item, dict)
    ]


def _video_input(
    prompt: str,
    media: Sequence[ImageBlock | AudioBlock | VideoBlock | DocumentBlock] | None,
    roles: Sequence[str] | None,
    *,
    explicit_roles: bool = False,
) -> tuple[str | None, list[dict[str, str]] | None]:
    """Return the prompt and ``media`` array for any video model.

    The model name is forwarded unchanged. Bailian decides whether that model
    accepts the prompt and media roles.
    """
    if not isinstance(prompt, str):
        msg = "Video generation requires a string prompt."
        raise TypeError(msg)
    if media is not None and (
        not isinstance(media, Sequence)
        or isinstance(media, str | bytes | bytearray)
        or any(
            not isinstance(block, ImageBlock | AudioBlock | VideoBlock | DocumentBlock)
            for block in media
        )
    ):
        msg = "Video generation media must be a sequence of image, audio, video or document blocks."
        raise TypeError(msg)
    prompt = prompt or None
    if prompt is None and not media:
        msg = "Video generation requires a prompt or at least one media input."
        raise ValueError(msg)
    if not media:
        if explicit_roles and roles:
            msg = "video_media_roles requires media blocks."
            raise ValueError(msg)
        return prompt, None
    if roles is None:
        raise ValueError(_ROLES_REQUIRED)
    if (
        isinstance(roles, str | bytes | bytearray)
        or not isinstance(roles, Sequence)
        or any(not isinstance(role, str) or not role.strip() for role in roles)
    ):
        msg = "video_media_roles must be an ordered sequence of non-empty role names."
        raise TypeError(msg)
    if len(roles) != len(media):
        msg = "video_media_roles must have one entry for each media block."
        raise ValueError(msg)
    return prompt, [
        {
            "type": role,
            "url": media_source_url(block, allowed_schemes=_VIDEO_MEDIA_SCHEMES),
        }
        for role, block in zip(roles, media, strict=True)
    ]


def _image_generation_content(
    prompt: str, images: Sequence[ImageBlock] | None
) -> list[dict[str, str]]:
    """Return one user message content array for async image generation."""
    if not isinstance(prompt, str):
        msg = "Image generation requires a string prompt."
        raise TypeError(msg)
    if not prompt:
        msg = "Image generation requires a non-empty prompt."
        raise ValueError(msg)
    if images is not None and (
        not isinstance(images, Sequence)
        or isinstance(images, str | bytes | bytearray)
        or any(not isinstance(image, ImageBlock) for image in images)
    ):
        msg = "Image generation images must be a sequence of ImageBlock values."
        raise TypeError(msg)
    parts = [{"image": media_source_url(image)} for image in images or ()]
    parts.append({"text": prompt})
    return parts


def _generated_image_urls(output: Mapping[str, Any]) -> list[str]:
    urls: list[str] = []
    for choice in output.get("choices") or []:
        if not isinstance(choice, dict):
            continue
        message = choice.get("message") or {}
        parts = message.get("content") if isinstance(message, dict) else None
        if not isinstance(parts, list) or not parts:
            msg = "Image generation content must be a non-empty array of parts."
            raise ValueError(msg)
        for part in parts:
            if not isinstance(part, dict) or "image" not in part:
                continue
            url = part["image"]
            parsed = urlparse(url) if isinstance(url, str) else None
            if (
                parsed is None
                or parsed.scheme not in {"http", "https"}
                or not parsed.netloc
            ):
                msg = "Image generation result URL must be an http or https URL."
                raise ValueError(msg)
            urls.append(url)
    return urls


def _audio_media_type(audio_format: str | None, audio_url: str) -> str:
    if not audio_format:
        suffix = PurePosixPath(urlparse(audio_url).path).suffix
        audio_format = suffix.removeprefix(".").lower()
    if not audio_format:
        return "application/octet-stream"
    return _AUDIO_MEDIA_TYPES.get(audio_format, f"audio/{audio_format}")


def _result_expiry_ms(url: str) -> int | None:
    expires = parse_qs(urlparse(url).query).get("Expires")
    if not expires:
        return None
    try:
        return int(expires[0]) * 1000
    except ValueError:
        return None
