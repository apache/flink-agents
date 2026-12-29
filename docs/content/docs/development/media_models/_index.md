---
title: "Media Models"
weight: 9
type: docs
---
<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements. See the NOTICE file
distributed with this work for additional information
regarding copyright ownership. The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License. You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied. See the License for the
specific language governing permissions and limitations
under the License.
-->

# Media Models

## Overview

Use media models when an Agent needs dedicated media operations rather than
conversational chat responses:

- **Image generation and editing**: produce or transform images from prompts and
  optional reference images.
- **Video generation**: generate video clips from text prompts, conditioning
  media blocks, or both.
- **Transcription**: extract text transcripts from audio or video recordings.
- **Speech synthesis**: synthesize spoken audio from text and voice settings.

If your workflow uses conversation-style multimodal messages instead, see
[Chat with Models]({{< ref "docs/development/calling-llms/chat" >}}). For
available implementations and provider options, see
[Built-in Media Model Connections]({{< ref "docs/development/media_models/providers" >}}).

{{< hint info >}}
The Java and Python media model APIs are
[experimental]({{< ref "docs/development/api-stability" >}}) as of 1.0.0.
They can change in a minor or major release.
{{< /hint >}}

## Quick start

### Register a media model {#register-a-connection}

The `PosterAgent` example registers a connection (`MEDIA_MODEL_CONNECTION`)
and an image generation setup (`MEDIA_MODEL`). The setup refers to the
connection by name (`media`), so multiple setups can share one client.

Set `DASHSCOPE_API_KEY` in the job environment. The Java example uses the
[DashScope]({{< ref "docs/development/media_models/providers#alibaba-cloud-model-studio-dashscope" >}})
Python implementation through
[cross-language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).

{{< tabs "Register a media model" >}}
{{< tab "Python" >}}
```python
from flink_agentic_streams.api.agents.agent import Agent
from flink_agentic_streams.api.decorators import media_model_connection, media_model_setup
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceName


class PosterAgent(Agent):
    @media_model_connection
    @staticmethod
    def media() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.MediaModel.DASHSCOPE_CONNECTION,
            timeout=60.0,
        )

    @media_model_setup
    @staticmethod
    def poster_image() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.MediaModel.DASHSCOPE_IMAGE_GENERATION_SETUP,
            connection="media",
            model="qwen-image-3.0",
            size="512*512",
        )
```
{{< /tab >}}
{{< tab "Java" >}}
```java
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.MediaModelConnection;
import org.apache.flink.agenticstreams.api.annotation.MediaModelSetup;
import org.apache.flink.agenticstreams.api.resource.PythonResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

public class PosterAgent extends Agent {
    @MediaModelConnection
    public static ResourceDescriptor media() {
        return PythonResourceDescriptor.Builder.newBuilder(
                        ResourceName.MediaModel.Python.DASHSCOPE_CONNECTION)
                .addInitialArgument("timeout", 60.0)
                .build();
    }

    @MediaModelSetup
    public static ResourceDescriptor posterImage() {
        return PythonResourceDescriptor.Builder.newBuilder(
                        ResourceName.MediaModel.Python.DASHSCOPE_IMAGE_GENERATION_SETUP)
                .addInitialArgument("connection", "media")
                .addInitialArgument("model", "qwen-image-3.0")
                .addInitialArgument("size", "512*512")
                .build();
    }
}
```
{{< /tab >}}
{{< tab "YAML" >}}
At the top level of a YAML file, both Resources are shared across Agents.
To scope them to one Agent, nest both sections under its entry in `agents`.

```yaml
media_model_connections:
  - name: media
    clazz: dashscope
    type: python
    timeout: 60.0
media_model_setups:
  - name: poster_image
    clazz: dashscope_image
    type: python
    connection: media
    model: qwen-image-3.0
    size: "512*512"
```

The default `type` is `python`. For a Java implementation in Java-loaded YAML,
use `type: java` and the Java class name.
{{< /tab >}}
{{< /tabs >}}

To register a shared connection through the execution environment instead, call
`agents_env.add_resource("media", ResourceType.MEDIA_MODEL_CONNECTION, descriptor)`
in Python (or `agentsEnv.addResource(...)` in Java). See
[Registering Resources]({{< ref "docs/development/create-agent/resources#registering-resources" >}})
and [YAML Resources]({{< ref "docs/development/create-agent/yaml#resources" >}}).

### Use the media model in an Action {#declare-and-use-a-media-model-setup}

Retrieve the setup by its registered name and call `generate()`. The YAML
example registers `poster_image` in both languages. If you load that YAML in
Java, use `"poster_image"` in place of `"posterImage"` below.

{{< tabs "Generate an image" >}}
{{< tab "Python" >}}
```python
from flink_agentic_streams.api.resource import ResourceType

image_model = ctx.get_resource("poster_image", ResourceType.MEDIA_MODEL)
result = image_model.generate(
    "A navy notebook on a white desk.",
    model_parameters={"n": 1},
    timeout=180,
)
generated_image = result.content[0]
```
{{< /tab >}}
{{< tab "Java" >}}
```java
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.media.BaseImageGenerationModelSetup;
import org.apache.flink.agenticstreams.api.media.ImageGenerationRequest;
import org.apache.flink.agenticstreams.api.media.MediaResult;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import java.time.Duration;

BaseImageGenerationModelSetup imageModel =
        (BaseImageGenerationModelSetup) ctx.getResource("posterImage", ResourceType.MEDIA_MODEL);
MediaResult<ImageBlock> result =
        imageModel.generate(
                ImageGenerationRequest.builder("A navy notebook on a white desk.")
                        .modelParameter("n", 1)
                        .build(),
                Duration.ofMinutes(3));
ImageBlock generatedImage = result.getContent().get(0);
```
{{< /tab >}}
{{< /tabs >}}

Each call returns a `MediaResult` containing typed output blocks in `content`
(`getContent()`), along with optional `expires_at_ms`, `usage`, `request_id`,
and `metadata`. Calls accept optional `model_parameters` (and `voice` on speech
synthesis) plus `timeout` to override setup defaults for that invocation;
callers must not mutate request parameter containers while a call is in flight.
See [Built-in Media Model Connections]({{< ref "docs/development/media_models/providers" >}})
for provider-specific parameters and defaults.

## Supported Media Models

All task APIs return a `MediaResult` carrying typed media or text blocks. For
creating `ImageBlock`, `AudioBlock`, and `VideoBlock` inputs, see
[Multimodal Messages]({{< ref "docs/development/calling-llms/chat#message-content-blocks" >}}).
Supported sources, YAML aliases, and provider options depend on the connection;
see [Built-in Media Model Connections]({{< ref "docs/development/media_models/providers" >}}).

| Media task | API | Input | Result content |
|---|---|---|---|
| Image generation and editing | `generate(...)` | Prompt and optional reference `ImageBlock`s | `ImageBlock`s |
| Video generation | `generate(...)` | Prompt, ordered media blocks, or both | `VideoBlock`s |
| Transcription | `transcribe(...)` | `AudioBlock` or `VideoBlock` | `TextBlock`s |
| Speech synthesis | `synthesize(...)` | Text and optional `voice` | `AudioBlock`s |

## Asynchronous jobs

Synchronous setups (such as DashScope speech synthesis) complete within a single
request. A per-call `timeout` overrides the connection's HTTP timeout.
Asynchronous setups backed by cloud jobs (such as image
generation, video generation, and file transcription on DashScope) implement
`AsyncJobModel`. On those setups, calling `generate()` or `transcribe()`
directly submits the job. The per-call `timeout` limits how long the caller
waits for completion. The connection timeout still applies to each HTTP request.

To split submission and completion—so you can track the job handle, inspect
intermediate status, poll with a custom interval, or cancel a pending task—check
for `AsyncJobModel` and call `submit()`, `fetch()`, `wait()`, and `cancel()`:

{{< tabs "Asynchronous media jobs" >}}
{{< tab "Python" >}}
```python
from flink_agentic_streams.api.media import AsyncJobModel, MediaJobStatus
from flink_agentic_streams.api.resource import ResourceType

image_model = ctx.get_resource("poster_image", ResourceType.MEDIA_MODEL)
if isinstance(image_model, AsyncJobModel):
    job = image_model.submit("A navy notebook on a white desk.")
    state = image_model.fetch(job)
    if state.status in (MediaJobStatus.PENDING, MediaJobStatus.RUNNING):
        # Poll until completion, or call image_model.cancel(job) if no longer needed.
        result = image_model.wait(job, timeout=180, poll_interval=2)
    else:
        result = image_model.wait(job)
    generated_image = result.content[0]
```
{{< /tab >}}
{{< tab "Java" >}}
```java
import org.apache.flink.agenticstreams.api.chat.messages.ImageBlock;
import org.apache.flink.agenticstreams.api.media.AsyncJobModel;
import org.apache.flink.agenticstreams.api.media.BaseImageGenerationModelSetup;
import org.apache.flink.agenticstreams.api.media.ImageGenerationRequest;
import org.apache.flink.agenticstreams.api.media.MediaJob;
import org.apache.flink.agenticstreams.api.media.MediaJobState;
import org.apache.flink.agenticstreams.api.media.MediaJobStatus;
import org.apache.flink.agenticstreams.api.media.MediaResult;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import java.time.Duration;

BaseImageGenerationModelSetup imageModel =
        (BaseImageGenerationModelSetup) ctx.getResource("posterImage", ResourceType.MEDIA_MODEL);
if (imageModel instanceof AsyncJobModel) {
    @SuppressWarnings("unchecked")
    AsyncJobModel<ImageGenerationRequest, MediaResult<ImageBlock>> asyncModel =
            (AsyncJobModel<ImageGenerationRequest, MediaResult<ImageBlock>>) imageModel;
    MediaJob job =
            asyncModel.submit(ImageGenerationRequest.of("A navy notebook on a white desk."));
    MediaJobState<MediaResult<ImageBlock>> state = asyncModel.fetch(job);
    MediaResult<ImageBlock> result;
    if (state.getStatus() == MediaJobStatus.PENDING
            || state.getStatus() == MediaJobStatus.RUNNING) {
        // Poll until completion, or call asyncModel.cancel(job) if no longer needed.
        result = asyncModel.wait(job, Duration.ofMinutes(3), Duration.ofSeconds(2));
    } else {
        result = asyncModel.wait(job);
    }
    ImageBlock generatedImage = result.getContent().get(0);
}
```
{{< /tab >}}
{{< /tabs >}}

`MediaJob` is JSON-serializable, and callers are responsible for passing each
job handle back to a setup compatible with the connection and capability that
created it. `fetch(job)` returns a `MediaJobState` with `status`, `result`
(when `SUCCEEDED`), and any `error_code` or `error_message`. `wait()` defaults
to a 30-minute polling budget (`1800` s) and a `5`-second `poll_interval`; pass
`timeout=None` (Java: `null`) for unlimited polling, or a strictly positive
duration.

If a job ends in `FAILED`, `CANCELED`, or `UNKNOWN`, `wait()` raises
`MediaJobError` (Java: `MediaJobException`). When the polling budget elapses
first, it raises `MediaJobTimeoutError` (Java: `MediaJobTimeoutException`) with
the `job` handle attached so you can continue waiting or call `cancel(job)`
explicitly. On Java, interrupting a wait stops local polling and throws a
cancellation exception without canceling the remote job.

## Custom connections and setups

### Implement a connection

Extend `BaseMediaModelConnection` to hold shared configuration (credentials,
endpoints, request timeouts) and manage the shared SDK client.
Create the client in `open()` and release it in `close()`.

### Implement a model setup

Extend the task-specific setup base class matching the operation—`BaseImageGenerationModelSetup`,
`BaseVideoGenerationModelSetup`, `BaseTranscriptionModelSetup`, or
`BaseSpeechSynthesisModelSetup`. The base class resolves the shared connection
in `open()` and releases its reference in `close()` without closing the connection.
While the setup is open, use `getConnection()` in Java or `_get_connection()`
in Python. Keep setup instances stateless so they remain safe across recovery
and cross-language calls.

### Support asynchronous jobs (optional)

For capabilities backed by resumable provider jobs, also implement
`AsyncJobModel`. Provide `submit()`, single-observation `fetch()`, and
`cancel()`, reuse the default `wait()` polling loop on `AsyncJobModel`, and
compose the blocking task method (`generate()` or `transcribe()`) over
`submit()` and `wait()`.
