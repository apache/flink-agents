---
title: "Built-in Chat Model Providers"
weight: 1
type: docs
aliases:
  - /docs/development/calling-llms/declare-resources/providers/
---
<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

  http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing,
software distributed under the License is distributed on an
"AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
KIND, either express or implied.  See the License for the
specific language governing permissions and limitations
under the License.
-->

## Built-in Providers

This page describes built-in provider implementations, dependencies, and
configuration options. Setup parameter tables list the model identifier and
provider-specific options; shared fields such as `connection`, `prompt`, `tools`,
and `skills` are described in
[Configuring Chat Models]({{< ref "docs/development/calling-llms/chat-models#configuring-chat-models" >}}).
For registration methods and scopes, see
[Resources]({{< ref "docs/development/create-agent/resources#registering-resources" >}}).
For message roles, content blocks, and source construction, see
[Chat Messages]({{< ref "docs/development/calling-llms/chat#chat-messages" >}}).

For which providers and models enforce an `output_schema` natively, see [Structured Output]({{< ref "docs/development/calling-llms/structured-output#provider-support" >}}).

### Model Parameter Overrides

These rules apply to Amazon Bedrock, Anthropic, Azure OpenAI, DashScope, Gemini,
IBM watsonx.ai, Ollama, OpenAI Chat Completions, OpenAI Responses, and vLLM.

- Prefer named setup options when available. Use `additional_kwargs` for
  other provider-specific request parameters only when creating a setup.
- If a key in `additional_kwargs` matches a named setup option, its value takes
  precedence before validation.
- Model parameters cannot contain `messages`, `tools`, or `output_schema`.
- Pass overrides directly to `chat()` for a single call. Each override replaces
  the entire value, including maps. Flink Agentic Streams validates only the named model
  parameters you override.

### Provider Capabilities

{{< hint warning >}}
A content block that Flink Agentic Streams can represent is not necessarily supported by
the selected provider integration or model. The table describes the Flink Agentic Streams
integrations on this page, not every capability of the upstream services.
The selected model, deployment, and server must also support the requested
input and tool calling.
{{< /hint >}}

| Integration | Implementation language | Media input accepted by the integration |
|---|---|---|
| [Alibaba Cloud Model Studio (DashScope)](#alibaba-cloud-model-studio-dashscope) | Python | User messages: images, video files, and audio for speech recognition. |
| [OpenAI Chat Completions](#multimodal-input), [Azure OpenAI](#azure-openai), [vLLM](#vllm) | Java, Python | User messages: images by URL or Base64; WAV/MP3 audio and documents by Base64. See the conversion and model restrictions below. |
| [OpenAI Responses](#responses-api) | Java | User messages: images by URL or Base64; documents by URL or Base64. No audio or video. |
| [Anthropic](#anthropic) | Java, Python | User messages: JPEG/PNG/GIF/WebP images and PDF documents by URL or Base64; plain-text documents by Base64. |
| [LiteLLM Router](#litellm-router) | Python | Text only. |
| [Ollama](#ollama) | Java, Python | User messages: Base64 images, sent separately from text; requires a vision model. |
| [Gemini](#gemini) | Java | User messages: images, audio, video and documents by URL or Base64. |
| [Amazon Bedrock](#amazon-bedrock) | Java | User messages: images, documents, video and audio by Base64 or `s3://` URI, in the Converse formats listed below. |
| [IBM watsonx.ai](#watsonx-ibm-watsonxai) | Java, Python | No media input; media blocks are rejected. |

All listed integrations can send tool definitions and return tool calls when the
selected model supports them. Register the tools and reference them from the setup;
see [Tool Use]({{< ref "docs/development/calling-llms/tool_use" >}}) for declaration
and execution behavior. Media support above applies to user messages; tool results and
responses are covered below, and system messages carry text only. Media that the integration does
not support raises `UnsupportedContentBlockException` in Java or
`UnsupportedContentBlockError` in Python before the request is sent. Media accepted
by the integration can still be rejected by the model service if the selected model
or deployment does not support it.

**Media in tool results.** An integration that doesn't support media in tool results raises
`UnsupportedContentBlockException` (Java) or `UnsupportedContentBlockError` (Python) before the
request is sent.

| Integration | Media in tool results |
|---|---|
| [Alibaba Cloud Model Studio (DashScope)](#alibaba-cloud-model-studio-dashscope) | Not supported |
| [OpenAI Chat Completions](#multimodal-input), [Azure OpenAI](#azure-openai), [vLLM](#vllm) | Not supported |
| [OpenAI Responses](#responses-api) | Images and documents by URL or Base64. No audio or video. |
| [Anthropic](#anthropic) | JPEG/PNG/GIF/WebP images and PDF documents by URL or Base64; plain-text documents by Base64. |
| [LiteLLM Router](#litellm-router) | Not supported |
| [Ollama](#ollama) | Not supported |
| [Gemini](#gemini) | PNG/JPEG/WebP images and PDF or plain-text documents by URL or Base64. No audio or video. |
| [Amazon Bedrock](#amazon-bedrock) | Not supported |
| [IBM watsonx.ai](#watsonx-ibm-watsonxai) | Not supported |

**Media in responses.** Gemini returns media that the model generates as media blocks of the
response message, the Chat Completions integrations (OpenAI, Azure OpenAI and vLLM) return
generated audio, Amazon Bedrock returns generated images, and DashScope returns generated images
for `task="image_generation"`. The other integrations do not return generated media. Gemini accepts
media in an assistant message, and the Chat Completions integrations accept the audio they
returned, so a conversation history that contains a response with media cannot be sent to another
integration. Amazon Bedrock leaves images out of an assistant message, since Converse accepts
images only in user messages.

The implementation language does not limit the Agent API you can use: see
[Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}})
for dependencies and execution requirements.

### Alibaba Cloud Model Studio (DashScope) {#alibaba-cloud-model-studio-dashscope}

This integration connects to Alibaba Cloud Model Studio (Bailian) through the DashScope SDK to access chat models.

{{< hint info >}}
The DashScope integration currently has a Python implementation only. To use it from Java agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

#### Prerequisites

1. Get an API key from [Alibaba Cloud Model Studio](https://dashscope.aliyun.com/)

#### DashScopeChatModelConnection Parameters

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | str | `$DASHSCOPE_API_KEY` | DashScope API key for authentication |
| `region` | str | `None` | Gateway region. If unset, the SDK resolves it. |
| `workspace` | str | `None` | Selects the workspace's gateway in `region` when `base_url` is unset. |
| `base_url` | str | `None` | Custom HTTP API root, including the native API path (usually `/api/v1`). Overrides the gateway URL. |
| `timeout` | float | `60.0` | Positive HTTP request timeout in seconds. |
| `max_retries` | int | `0` | Maximum SDK retries per request. Must be non-negative. |

#### DashScopeChatModelSetup Parameters

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `model` | str | `"qwen-plus"` | Name of the chat model to use. See [Structured Output](#dashscope-structured-output) for native `output_schema` support. |
| `api_type` | str | `"auto"` | Selects the text or multimodal API. See [Interface Selection](#interface-selection). |
| `task` | str | `None` | Omit for chat and media understanding. Set `asr` for speech recognition or `image_generation` for image generation and editing. Both require an explicit `model` and select the multimodal API. |
| `temperature` | float | `None` | Sampling temperature in `[0, 2)`. Defaults to the model’s setting. |
| `extract_reasoning` | bool | `False` | Extract reasoning content from response |
| `additional_kwargs` | dict | `{}` | Additional model parameters such as `top_p`. |

#### Usage Example

```python
class MyAgent(Agent):

    @chat_model_connection
    @staticmethod
    def dashscope_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.DASHSCOPE_CONNECTION,
            api_key="your-api-key-here",  # Or set DASHSCOPE_API_KEY env var
            timeout=60.0
        )

    @chat_model_setup
    @staticmethod
    def dashscope_chat_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.DASHSCOPE_SETUP,
            connection="dashscope_connection",
            model="qwen-plus",
            temperature=0.7,
            extract_reasoning=True
        )

    ...
```

#### Interface Selection

The setup options below apply to Python, Java, and YAML configurations.
Adding media to a message does not automatically select the multimodal interface.

| Operation | Configuration |
|---|---|
| Chat with text, [images](#image-input), or [video](#video-input) | Leave `task` unset. [Automatic routing](#automatic-routing) selects the interface by model name unless you specify `text` or `multimodal`. |
| [Speech recognition](#audio-input-speech-recognition) | Set `task="asr"` and a compatible model such as `qwen-audio-3.1-asr-flash`; `api_type` can be omitted. |
| [Image generation and editing](#synchronous-image-generation-and-editing) | Set `task="image_generation"` and a compatible model such as `qwen-image-3.0`; `api_type` can be omitted. |

Image and video inputs require the multimodal interface and a compatible model,
such as `qwen3.7-plus`.

Setting `task="asr"` or `task="image_generation"` selects the multimodal API,
even when `api_type` is set to `text` or `auto`.

DashScope chat requires a model that supports non-streaming requests. See
[DashScope streaming output](https://help.aliyun.com/en/model-studio/stream)
and [deep thinking](https://help.aliyun.com/en/model-studio/deep-thinking) for
model-specific requirements.

#### Automatic Routing

With `task` unset, `api_type="auto"` selects `multimodal` when the model name
matches the integration's built-in routing rules. Otherwise, it selects `text`.
For example, `qwen3.7-plus` selects `multimodal`, while `qwen-plus` selects `text`.

When you know which interface your model requires, set `api_type="text"` or
`api_type="multimodal"` explicitly. This also works for deployment aliases.
Routing selects the SDK interface; it does not verify model availability or
capabilities.

See {{< gh_link file="python/flink_agentic_streams/integrations/chat_models/dashscope_chat_model.py" name="Complete automatic routing rules" >}}.

#### Image Input

Use `ImageBlock` in a user message with a compatible model on the
[multimodal interface](#interface-selection). The message can contain multiple
image and text blocks in the order you want the model to read them. Supply images
as HTTP(S) URLs or inline Base64 data. To use a local image, read it as bytes and
call `ImageBlock.from_bytes`. See
[DashScope image understanding](https://help.aliyun.com/en/model-studio/vision#multiple-image-inputs)
for model-specific format and size limits.

#### Video Input

Send a `VideoBlock` in a user message with a video-capable model on the
[multimodal interface](#interface-selection). Use an HTTP(S) video file URL or
inline Base64 data. To use a local video, read it as bytes and call
`VideoBlock.from_bytes`. You can mix text, images, and video in the same message.

The integration uses DashScope's default frame sampling. It does not expose
per-video sampling options or accept lists of video frames. Video understanding
analyzes the visual frames. See
[DashScope video understanding](https://help.aliyun.com/en/model-studio/vision#video-understanding-2)
for supported formats and limits.

#### Audio Input: Speech Recognition

Set `task="asr"` with a Qwen-Audio-ASR model such as
`qwen-audio-3.1-asr-flash`; `api_type` can be omitted. Send one user message
containing only an `AudioBlock`. Provide the audio as an HTTP(S) URL or inline
Base64 data. Read the transcript from
`ChatResult.text` in Python or `ChatResult.getText()` in Java.

For this task, leave `prompt`, `tools`, `skills`, and `subagents` unset on
the setup and omit `output_schema` and `response_format`.

The connection infers the audio format from the block's media type, such as
`mp3` for `audio/mpeg`. If the media type does not identify the format, set
`format` in `additional_kwargs` or as a keyword argument to `chat()`. See
[DashScope non-streaming ASR](https://help.aliyun.com/en/model-studio/qwen-audio-asr-http-api#non-streaming-h4)
for supported formats and recording limits.

#### Synchronous Image Generation and Editing

Set `task="image_generation"` with a compatible model such as
`qwen-image-3.0`; `api_type` can be omitted. Send one user message with one
non-empty text prompt. For editing, include reference images as `ImageBlock`
values with HTTP(S) URLs or inline Base64 data.

For this task, leave `prompt`, `tools`, `skills`, and `subagents` unset on
the setup and omit `output_schema` and `response_format`.

The result contains `ImageBlock` values in the order returned by DashScope.
Read them from `ChatResult.blocks` in Python or `ChatResult.getBlocks()` in Java. You can reuse
the blocks as editing references. DashScope's image URLs expire after 24 hours,
so save any images you need to keep. See the
[DashScope synchronous image API](https://help.aliyun.com/en/model-studio/qwen-image-generation-and-editing-api-reference#dashscope-synchronous-api-recommended).

#### Structured Output {#dashscope-structured-output}

Use `output_schema` to request structured results for text chat, image
understanding, or video understanding. See
[Structured Output]({{< ref "docs/development/calling-llms/structured-output" >}})
for how to define a schema, choose a strategy, and read the result.

Speech recognition (`task="asr"`) and image generation or editing
(`task="image_generation"`) do not accept `output_schema`.

To use `structured_output_strategy="NATIVE"`, choose a model that supports
JSON Schema. For supported models and versions, see
[DashScope structured output](https://help.aliyun.com/en/model-studio/qwen-structured-output).

Native structured output is supported in Python with a Pydantic schema.
Java callers using a cross-language setup use prompting with `AUTO` or `PROMPT`.
The bridge cannot pass a schema for native output, so selecting `NATIVE` raises
an error.

For native structured output, Flink Agentic Streams builds `response_format` from
`output_schema`. Setting `response_format` yourself, either in `additional_kwargs`
or as a keyword argument to `chat()`, causes an error. When native structured
output is not used for chat or media understanding, Flink Agentic Streams passes through
any supplied `response_format` unchanged.

#### Run the DashScope Example

After [setting up PyFlink]({{< ref "docs/get-started/setup" >}}), activate the
Python environment and set `DASHSCOPE_API_KEY`. Run
{{< gh_link file="python/flink_agentic_streams/examples/dashscope_multimodal_example.py" name="`dashscope_multimodal_example.py`" >}} with the following command.

```shell
python -m flink_agentic_streams.examples.dashscope_multimodal_example
```

The job sends an image URL and a text prompt to `qwen3-vl-plus` and prints the
description. See [Chat with Models]({{< ref "docs/development/calling-llms/chat" >}})
for how to call a chat model and handle its responses.

#### Available Models

See the [Alibaba Cloud Model Studio model catalog](https://help.aliyun.com/en/model-studio/models) for available models.

Some popular options include:
- **qwen-plus**
- **qwen-max**
- **qwen-turbo**
- **qwen-long**

{{< hint warning >}}
Model availability and specifications may change. Always check the official Alibaba Cloud Model Studio documentation for the latest information before implementing in production.
{{< /hint >}}

### Amazon Bedrock

Amazon Bedrock provides access to a wide range of foundation models from leading AI providers through a unified API. The Flink Agentic Streams Bedrock integration uses the [Converse API](https://docs.aws.amazon.com/bedrock/latest/userguide/conversation-inference.html), which provides a consistent interface across all supported models with native tool calling support. Authentication is handled via SigV4 using the AWS default credentials chain. No API keys are required.

{{< hint info >}}
The Amazon Bedrock chat integration currently has a Java implementation only. To use Amazon Bedrock from Python agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

#### Prerequisites

1. An AWS account with [Amazon Bedrock model access](https://docs.aws.amazon.com/bedrock/latest/userguide/model-access.html) enabled for the models you plan to use
2. IAM credentials configured via any method supported by the [AWS Default Credentials Provider](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/credentials-chain.html) (environment variables, `~/.aws/credentials`, IAM role, etc.)

#### BedrockChatModelConnection Parameters

{{< tabs "BedrockChatModelConnection Parameters" >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `region` | String | AWS SDK region provider chain | Non-blank AWS region. If omitted, configure a region through the SDK, for example with `AWS_REGION`. |
| `retry_mode` | String | AWS SDK setting | [SDK retry mode](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/retry-strategy.html) for this connection. Accepted values are `standard`, `adaptive`, and `legacy`. |
| `max_retries` | int | AWS SDK setting | Maximum retries after the initial Converse attempt. Set `0` for one attempt. Setting a limit preserves the selected retry mode. |

{{< /tab >}}

{{< /tabs >}}

The SDK handles retries within each Converse call. The built-in Chat action can
retry the entire call separately through
[`model.max-retries`]({{< ref "docs/operations/configuration#model-calls-tools-and-retries" >}}).
Account for both settings when limiting attempts.

#### BedrockChatModelSetup Parameters

{{< tabs "BedrockChatModelSetup Parameters" >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `model` | String | Required | Non-blank Bedrock model or inference profile ID (e.g. `"us.anthropic.claude-sonnet-4-20250514-v1:0"`) |
| `temperature` | double | Model default | Sampling temperature from 0.0 to 1.0 inclusive. Omit for models that do not support it. |
| `max_tokens` | int | Model limit | Maximum number of tokens to generate, at least 1. |
| `additional_kwargs` | Map<String, Object> | `{}` | Use for `top_p`, `stop_sequences`, and model-specific options such as `top_k`. |

{{< /tab >}}

{{< /tabs >}}

The setup sends only the [inference parameters](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_InferenceConfiguration.html)
you supply. For example, you can set `max_tokens` and omit `temperature` for
[Claude Opus 4.7](https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-anthropic-claude-opus-4-7.html).
An explicit `temperature` of `0` still sends a value. Pass `null` for `temperature`
or `max_tokens` to omit a configured value for one call.

#### Usage Example

{{< tabs "Amazon Bedrock Usage Example" >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    @ChatModelConnection
    public static ResourceDescriptor bedrockConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.BEDROCK_CONNECTION)
                .addInitialArgument("region", "us-east-1")
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor bedrockChatModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.BEDROCK_SETUP)
                .addInitialArgument("connection", "bedrockConnection")
                .addInitialArgument("model", "us.anthropic.claude-sonnet-4-20250514-v1:0")
                .addInitialArgument("temperature", 0.1d)
                .addInitialArgument("max_tokens", 4096)
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}

**Multimodal input.** The media blocks of a user message are sent as Converse content blocks, in block order, next to its text blocks. Media is sent as Base64 data or, for an `s3://` URI, as an S3 location; other URLs are not supported. The Converse API takes a format instead of a media type, so the integration maps media types (ignoring case and parameters such as `charset`):

| Block | Sent as | Media types |
|---|---|---|
| `TextBlock` | a `text` block | |
| `ImageBlock` | an `image` block | `image/png`, `image/jpeg`, `image/gif`, `image/webp` |
| `DocumentBlock` | a `document` block named after the block's `name` (characters the Converse API does not allow become spaces; `document-<n>` when unnamed) | `application/pdf`, `text/csv`, `application/msword`, `application/vnd.openxmlformats-officedocument.wordprocessingml.document`, `application/vnd.ms-excel`, `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet`, `text/html`, `text/plain`, `text/markdown` |
| `VideoBlock` | a `video` block | `video/x-matroska`, `video/quicktime`, `video/mp4`, `video/webm`, `video/x-flv`, `video/mpeg`, `video/x-ms-wmv`, `video/3gpp` |
| `AudioBlock` | an `audio` block | `audio/mpeg`, `audio/opus`, `audio/wav`, `audio/x-wav`, `audio/aac`, `audio/x-aac`, `audio/flac`, `audio/mp4`, `audio/x-m4a`, `audio/ogg`, `audio/x-matroska`, `audio/webm` |

Other media types, URLs other than `s3://`, media in tool results, and media other than images in assistant messages raise `UnsupportedContentBlockException` before the request is sent. Which media a model accepts, and whether it can read from S3, varies by model; see [Supported models and model features](https://docs.aws.amazon.com/bedrock/latest/userguide/conversation-inference-supported-models-features.html). The Converse API also limits the number and size of images and documents, requires a text block next to a document, and restricts media by role; see the [Converse message restrictions](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_Message.html).

**Multimodal output.** An `image` block in a Converse response becomes an `ImageBlock` of the response message, in content order, with the media type `image/` followed by the returned format, such as `image/png`. The [Amazon Nova 2 response schema](https://docs.aws.amazon.com/nova/latest/nova2-userguide/request-response-schema.html) lists such blocks for Nova 2 Omni. The Converse API accepts images only in user messages, so when the conversation history is sent back, images in an assistant message are left out and the rest of the message is sent. An assistant message with nothing but images raises `UnsupportedContentBlockException`.

#### Available Models

Amazon Bedrock supports models from multiple providers through a single API. Visit the [Amazon Bedrock Model IDs documentation](https://docs.aws.amazon.com/bedrock/latest/userguide/models-supported.html) for the complete and up-to-date list of available models.

Some popular options include:
- **Claude** (Anthropic): `us.anthropic.claude-sonnet-4-6`, `us.anthropic.claude-opus-4-7`, `us.anthropic.claude-opus-4-6-v1`
- **Llama** (Meta): `us.meta.llama4-scout-17b-16e-instruct-v1:0`
- **Mistral**: `mistral.mistral-large-2402-v1:0`
- **Amazon Nova**: `us.amazon.nova-pro-v1:0`, `us.amazon.nova-lite-v1:0`

{{< hint warning >}}
Model availability varies by AWS region and requires explicit model access enablement in the Bedrock console. Always check the [Amazon Bedrock documentation](https://docs.aws.amazon.com/bedrock/latest/userguide/models-regions.html) for regional availability before implementing in production.
{{< /hint >}}

{{< hint warning >}}
**Current limitations:** The integration uses text content blocks only. Extended thinking / reasoning content blocks (e.g. Claude extended thinking), citation blocks, and image / document content blocks are not yet supported; a message with a media block raises `UnsupportedContentBlockException`.
{{< /hint >}}

### Anthropic

Anthropic provides cloud-based chat models featuring the Claude family, known for their strong reasoning, coding, and safety capabilities.

#### Prerequisites

1. Create an account at [Anthropic Console](https://console.anthropic.com/)
2. Navigate to [API Keys](https://console.anthropic.com/settings/keys) and create a new secret key

#### AnthropicChatModelConnection Parameters

{{< tabs "AnthropicChatModelConnection Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | str | Required | Non-blank Anthropic API key |
| `base_url` | str | SDK default | Optional non-blank endpoint for this connection, for example a proxy URL. |
| `default_headers` | dict[str, str] | SDK defaults | HTTP headers sent with every request on this connection. |
| `default_query` | dict[str, str] | Empty | URL query parameters sent with every request on this connection. |
| `max_retries` | int | `3` | SDK retries after the first attempt. Set to `0` to disable SDK retries. |
| `timeout` | float | `60.0` | Non-negative timeout in seconds. Set to `0` to disable timeouts. |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | String | Required | Non-blank Anthropic API key |
| `base_url` | String | SDK default | Optional non-blank endpoint for this connection, for example a proxy URL. |
| `default_headers` | Map&lt;String, String&gt; | SDK defaults | HTTP headers sent with every request on this connection. |
| `default_query` | Map&lt;String, String&gt; | Empty | URL query parameters sent with every request on this connection. |
| `timeout` | Duration / String / Number | SDK default | Request timeout in [duration format]({{< ref "docs/operations/configuration#duration-values" >}}). Unitless integers are milliseconds. Use `0` to disable timeouts. |
| `max_retries` | int | `2` | SDK retries after the first attempt. Set to `0` to disable SDK retries. |

{{< /tab >}}

{{< /tabs >}}

Use `default_headers` on the connection for gateway routing or to override the SDK's
`anthropic-version` header. The Java SDK 3.24.0 and the minimum supported Python SDK 2.0.0
default to `2026-10-21`. Omit the version header to follow the SDK default.

For example, to route requests through a gateway that requires an older API version, add
these fields to the connection in YAML. Quote the version so YAML treats it as a string.

```yaml
default_headers:
  X-Gateway-Tenant: team-a
  anthropic-version: "2023-06-01"
```

Header names are case-insensitive and must be unique. Values must be strings without line breaks.
Use `additional_kwargs` on the setup for request body fields.

`max_retries` must be a non-negative integer. For example, `1` allows up to two HTTP attempts for a retryable error.
Omitting it keeps the SDK default in Java (currently two retries) and the connector default in Python (three).
The built-in Chat action can retry the entire call independently through
[`model.max-retries`]({{< ref "docs/operations/configuration#model-calls-tools-and-retries" >}}).

Java accepts timeouts up to `2147483647 ms` and rounds a positive fractional millisecond up to the next millisecond.

#### AnthropicChatModelSetup Parameters

{{< tabs "AnthropicChatModelSetup Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `connection` | str | Required | Name of the Anthropic connection resource |
| `model` | str | `"claude-sonnet-4-6"` | Non-blank model name. Omit or set to null to use the default. |
| `max_tokens` | int | `1024` | Maximum output tokens. Use a positive 64-bit integer. |
| `effort` | str | Model default | [Reasoning effort](https://platform.claude.com/docs/en/build-with-claude/effort). Choose `low`, `medium`, `high`, `xhigh` or `max` where supported by the model. |
| `stop_sequences` | list[str] | Omitted | Stop generating when the model emits one of these strings. |
| `strict_tools` | bool | `False` | Set `strict` on each tool to enforce its input schema. |
| `extra_headers` | dict[str, str] | Empty | HTTP headers that override matching connection defaults. |
| `extra_query` | dict[str, str] | Empty | URL query parameters that override matching connection defaults. |
| `timeout` | float | Connection timeout | Override the timeout in seconds. Set to `0` to disable timeouts. |
| `additional_kwargs` | dict | `{}` | Extra Messages API body fields, such as `thinking` or `cache_control`. |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `connection` | String | Required | Name of the Anthropic connection resource |
| `model` | String | `"claude-sonnet-4-6"` | Non-blank model name. Omit or set to null to use the default. |
| `max_tokens` | long | `1024` | Maximum output tokens. Use a positive 64-bit integer. |
| `effort` | String | Model default | [Reasoning effort](https://platform.claude.com/docs/en/build-with-claude/effort). Choose `low`, `medium`, `high`, `xhigh` or `max` where supported by the model. |
| `stop_sequences` | List&lt;String&gt; | Omitted | Stop generating when the model emits one of these strings. |
| `strict_tools` | boolean | `false` | Set `strict` on each tool to enforce its input schema. |
| `extra_headers` | Map&lt;String, String&gt; | Empty | HTTP headers that override matching connection defaults. |
| `extra_query` | Map&lt;String, String&gt; | Empty | URL query parameters that override matching connection defaults. |
| `timeout` | Duration / String / Number | Connection timeout | Use the connection duration format. Unitless integers are milliseconds. Set to `0` to disable timeouts. |
| `additional_kwargs` | Map&lt;String, Object&gt; | `{}` | Extra Messages API body fields, such as `thinking` or `cache_control`. |

{{< /tab >}}

{{< /tabs >}}

**Request overrides.** Both languages accept flat body fields in `additional_kwargs` and
as overrides on `chat()`. For example, use the following setup options for a gateway
that routes requests by query parameter.

```yaml
extra_query:
  route: standard
additional_kwargs:
  thinking:
    type: adaptive
```

The URL includes `route=standard` and the JSON body contains `"thinking": {"type": "adaptive"}`.
Pass `extra_query` with a different route to change it for one call. Header and query maps
require string keys and values. A call replaces the whole setup map for that option.
The SDK retains any connection defaults with different keys. Passing `null` (Python `None`)
for a request HTTP option restores the connection default for that call.
At setup, an entry in `additional_kwargs` wins over the same named option.

**Combining options.** When you supply an output schema and `effort="high"`, the request carries
both `output_config.effort` and the generated `output_config.format`. Supplying your own
`output_config.format` prevents the framework from generating a format.
The effective `effort` takes precedence over `output_config.effort`.

When `strict_tools` is enabled, use [compatible tool schemas](https://platform.claude.com/docs/en/build-with-claude/structured-outputs#json-schema-limitations)
with `additionalProperties: false` on each object. The connector preserves the tool's input schema.

**Upgrading an existing descriptor**

- Java now treats `extra_headers`, `extra_query` and `timeout` as HTTP options.
  These keys previously appeared in the JSON body. Python now validates them as setup
  and call options. Use `0` to disable the timeout.
- Both languages now send a caller-supplied `extra_body` as a literal JSON field.
  If you used the Python SDK wrapper to send custom fields, move them up one level.
  For example, replace `additional_kwargs={"extra_body": {"thinking": {"type": "adaptive"}}}`
  with `additional_kwargs={"thinking": {"type": "adaptive"}}`.
- Remove `temperature` and `json_prefill` from the setup. In Python, also remove any fourth positional
  argument to `AnthropicChatModelSetup`. Use an [output schema]({{< ref "docs/development/calling-llms/structured-output" >}})
  for structured responses. The connector no longer adds an opening brace to requests or responses.
- Check whether the endpoint supports `temperature`, `top_p` and `top_k`. The
  [2026-10-21 API](https://platform.claude.com/docs/en/api/migration-2026-10-21#sampling-parameters-are-removed)
  rejects these fields. If the target endpoint and model support sampling, pass the fields
  through `additional_kwargs`, for example `additional_kwargs={"temperature": 0.5}`.
- Unknown initialization options now fail when the resource is created. Move any connection-level `model`
  to the setup. Extra body fields cannot
  replace the messages, system prompt or tools assembled for the request.

#### Usage Example

{{< tabs "Anthropic Usage Example" >}}

{{< tab "Python" >}}
```python
class MyAgent(Agent):

    @chat_model_connection
    @staticmethod
    def anthropic_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.ANTHROPIC_CONNECTION,
            api_key="<your-api-key>",
            max_retries=3,
            timeout=60.0
        )

    @chat_model_setup
    @staticmethod
    def anthropic_chat_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.ANTHROPIC_SETUP,
            connection="anthropic_connection",
            model="claude-sonnet-4-6",
            max_tokens=2048,
            effort="high",
            stop_sequences=["END"]
        )

    ...
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    @ChatModelConnection
    public static ResourceDescriptor anthropicConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.ANTHROPIC_CONNECTION)
                .addInitialArgument("api_key", "<your-api-key>")
                .addInitialArgument("timeout", Duration.ofSeconds(120))
                .addInitialArgument("max_retries", 3)
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor anthropicChatModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.ANTHROPIC_SETUP)
                .addInitialArgument("connection", "anthropicConnection")
                .addInitialArgument("model", "claude-sonnet-4-6")
                .addInitialArgument("effort", "high")
                .addInitialArgument("stop_sequences", List.of("END"))
                .addInitialArgument("max_tokens", 2048)
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}

**Multimodal input.** The media blocks of a user message are sent as Anthropic content blocks, in block order, next to its text blocks. The media blocks of a tool result are sent the same way, with its text blocks, inside its `tool_result` content:

| Block | Sent as |
|---|---|
| `TextBlock` | a `text` block |
| `ImageBlock` | an `image` block, by URL or Base64 data, for `image/jpeg`, `image/png`, `image/gif` or `image/webp` |
| `DocumentBlock` | a `document` block titled by the block's `name`: `application/pdf` by URL or Base64 data, or `text/plain` Base64 data sent as decoded UTF-8 text |
| `AudioBlock`, `VideoBlock` | not supported |

Other image or document types, plain text given by URL, audio, video, and media in assistant messages raise `UnsupportedContentBlockException` (Java) or `UnsupportedContentBlockError` (Python) before the request is sent.

#### Available Models

Visit the [Anthropic Models documentation](https://docs.anthropic.com/en/docs/about-claude/models) for the complete and up-to-date list of available chat models.

Some popular options include:
- **Claude Opus 4.6** (claude-opus-4-6)
- **Claude Sonnet 4.6** (claude-sonnet-4-6)
- **Claude Haiku 4.5** (claude-haiku-4-5)

{{< hint warning >}}
Model availability and specifications may change. Always check the official Anthropic documentation for the latest information before implementing in production.
{{< /hint >}}

### Azure OpenAI

Azure OpenAI provides access to OpenAI models (GPT-4, GPT-4o, etc.) through Azure's cloud infrastructure, using the same OpenAI SDK with Azure-specific authentication and endpoints. This offers enterprise security, compliance, and regional availability while using familiar OpenAI APIs.

#### Prerequisites

1. Create an Azure OpenAI resource in the [Azure Portal](https://portal.azure.com/)
2. Deploy a model in [Azure OpenAI Studio](https://oai.azure.com/)
3. Obtain your endpoint URL, API key, API version, and deployment name from the Azure portal

#### AzureOpenAIChatModelConnection Parameters

{{< tabs "AzureOpenAIChatModelConnection Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | str | Required | Azure OpenAI API key for authentication |
| `api_version` | str | Required | Azure OpenAI REST API version (e.g., "2024-10-21"). See [API versions](https://learn.microsoft.com/en-us/azure/ai-services/openai/reference#rest-api-versioning) |
| `azure_endpoint` | str | Required | Azure OpenAI endpoint URL (e.g., `https://{resource-name}.openai.azure.com`) |
| `default_headers` | `dict[str, str]` | None | HTTP headers to include on every request |
| `default_query` | `dict[str, str]` | None | URL query parameters to include on every request |
| `timeout` | float | `60.0` | Request timeout in seconds, up to `2147483.647`. Set to `0` to disable timeouts. |
| `max_retries` | int | `3` | Retries after the first attempt, from 0 to 2147483647. Set to `0` to make a single attempt. |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | String | Required | Azure OpenAI API key for authentication |
| `api_version` | String | Required | Azure OpenAI REST API version (e.g., "2024-10-21"). See [API versions](https://learn.microsoft.com/en-us/azure/ai-services/openai/reference#rest-api-versioning) |
| `azure_endpoint` | String | Required | Azure OpenAI endpoint URL (e.g., `https://{resource-name}.openai.azure.com`) — either a direct Azure resource or a proxy/gateway URL that fronts an Azure OpenAI service |
| `default_headers` | `Map<String, String>` | None | HTTP headers to include on every request |
| `default_query` | `Map<String, String>` | None | URL query parameters to include on every request |
| `timeout` | Duration / String / Number | `Duration.ofSeconds(60)` | Request timeout in [duration format]({{< ref "docs/operations/configuration#duration-values" >}}). Unitless integers count as milliseconds. Positive durations round up to whole milliseconds, up to `2147483647` ms. Set to `0` to disable timeouts. |
| `max_retries` | int | `3` | Retries after the first attempt, from 0 to 2147483647. Set to `0` to make a single attempt. |
| `azure_url_path_mode` | String | `"AUTO"` | Controls how the SDK constructs Azure OpenAI request URLs. Accepts `"AUTO"`, `"LEGACY"`, or `"UNIFIED"` regardless of case. Custom gateways that proxy Azure OpenAI typically need `"LEGACY"` to force the `/openai/deployments/{model}` path |

{{< /tab >}}

{{< /tabs >}}

The connection requires nonblank strings for `api_key`, `api_version`, and
`azure_endpoint`. Quote the API version in YAML, for example `api_version: "2024-10-21"`.

Header and query maps require string keys and values. Header names must be
unique within each map, ignoring case. Use printable ASCII for header
values, with no leading or trailing whitespace. Tabs are allowed within a
value. Set the API key and version through `api_key` and `api_version`.
The `api-key` header and `api-version` query parameter are reserved,
regardless of case.

When upgrading, omit optional settings to use their defaults. Unknown
connection options, explicit nulls for `timeout` or `max_retries`, and a
blank Java `azure_url_path_mode` fail validation. For `max_retries`, use an
integer or an integer string such as `"0"`. Replace floating-point values
such as `1.0` with `1`.

#### AzureOpenAIChatModelSetup Parameters

{{< tabs "AzureOpenAIChatModelSetup Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `model` | str | Required | Name of the Azure deployment that receives the request |
| `model_of_azure_deployment` | str | None | Model behind the deployment. Used for token metrics and [native structured output]({{< ref "docs/development/calling-llms/structured-output#provider-support" >}}) |
| `temperature` | float | None | Sampling temperature (0.0 to 2.0). Not supported by reasoning models |
| `max_completion_tokens` | int | None | Maximum number of generated tokens, including reasoning tokens. Accepts integers from 1 to 2147483647. |
| `extra_headers` | `dict[str, str]` | None | HTTP headers for this setup. Matching names override `default_headers`. |
| `extra_query` | `dict[str, str]` | None | URL query parameters for this setup. Matching keys override `default_query`. |
| `timeout` | float | Connection timeout | Override the timeout in seconds, up to `2147483.647`. Set to `0` to disable timeouts. |
| `additional_kwargs` | dict | `{}` | Additional parameters for this setup. A matching entry overrides the named option before validation. |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `model` | String | Required | Name of the Azure deployment that receives the request |
| `model_of_azure_deployment` | String | None | Model behind the deployment. Used for token metrics and [native structured output]({{< ref "docs/development/calling-llms/structured-output#provider-support" >}}) |
| `temperature` | double | None | Sampling temperature (0.0 to 2.0). Not supported by reasoning models |
| `max_completion_tokens` | int | None | Maximum number of generated tokens, including reasoning tokens. Accepts integers from 1 to 2147483647. |
| `extra_headers` | `Map<String, String>` | None | HTTP headers for this setup. Matching names override `default_headers`. |
| `extra_query` | `Map<String, String>` | None | URL query parameters for this setup. Matching keys override `default_query`. |
| `timeout` | Duration / String / Number | Connection timeout | Use the same duration format and limits as the connection. Set to `0` to disable timeouts. |
| `additional_kwargs` | Map<String, Object> | `{}` | Additional parameters for this setup. A matching entry overrides the named option before validation. |

{{< /tab >}}

{{< /tabs >}}

Use `additional_kwargs` only when creating the setup. To override a parameter
for one call, pass it directly to `chat()`. For example, if the setup specifies
`seed=7`, passing `seed=9` changes only that request. The next call uses `7`.
A map such as `metadata` replaces the entire configured map for that call.
An explicit null override for `temperature` or `max_completion_tokens` sends
JSON null. Omit the override to keep the setup value.

When upgrading, move any per-call entries out of `additional_kwargs` into the
Java model parameter map or Python keyword arguments. Omit `additional_kwargs`
to use its empty default. An explicit null is invalid. Use a nonblank
deployment name and omit `model_of_azure_deployment` if the backing model is
unknown. Fractional or out-of-range `max_completion_tokens` values in the
setup or its call overrides now fail before the request.

Move any top-level `logprobs` setting into `additional_kwargs`. Both clients
forward `logprobs` and `top_logprobs` as provider parameters, either through
`additional_kwargs` or directly on a single `chat()` call. These fields are
omitted by default. `ChatResult` does not expose token probabilities.

**Custom request fields.** Put provider-specific fields directly in
`additional_kwargs`. Both clients send them at the top level of the JSON
body and preserve nested values. If your Python code used
`additional_kwargs={"extra_body": {"custom_option": 7}}`, switch to
`additional_kwargs={"custom_option": 7}`. An explicit `extra_body` now
becomes a literal JSON field in both languages. Check that your endpoint
accepts the fields you send.

**HTTP options.** Both clients use `extra_headers`, `extra_query` and
`timeout` to configure the HTTP request. Java callers that previously used
these names as JSON fields should update their configurations. Passing
`None` or `null` for one of these options on a call restores its connection
default for that call.

For example, with `default_query={"team": "search", "route": "a"}` on the
connection and `extra_query={"route": "b"}` on the setup, requests include
`team=search` and `route=b`. Passing `extra_query={"trace": "1"}` for one
call replaces the setup map. That call sends `team=search`, `route=a` and
`trace=1`. The next call uses `route=b` again.

{{< hint info >}}
Azure OpenAI accepts `max_completion_tokens` from API version `2024-10-21` (and `2024-09-01-preview`) and on the v1 API, and documents `max_tokens` as deprecated. Some older models don't accept it: Microsoft's FAQ names `gpt-4` (`turbo-2024-04-09`). For such a deployment, an older `api_version`, or a gateway that only takes `max_tokens`, leave `max_completion_tokens` unset and pass the limit as `additional_kwargs={"max_tokens": ...}` (in Java, an `additional_kwargs` map with `max_tokens`). It is sent as given, under that name. Don't set both: each is sent as configured.
{{< /hint >}}

#### Usage Example

{{< tabs "Azure OpenAI Usage Example" >}}

{{< tab "Python" >}}
```python
class MyAgent(Agent):

    @chat_model_connection
    @staticmethod
    def azure_openai_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.AZURE_OPENAI_CONNECTION,
            api_key="<your-api-key>",
            api_version="2024-10-21",
            azure_endpoint="https://your-resource.openai.azure.com"
        )

    @chat_model_setup
    @staticmethod
    def azure_openai_chat_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.AZURE_OPENAI_SETUP,
            connection="azure_openai_connection",
            model="my-gpt4o-deployment",  # Your Azure deployment name
            model_of_azure_deployment="gpt-4o",  # Underlying model for metrics
            max_completion_tokens=1000
        )

    ...
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    @ChatModelConnection
    public static ResourceDescriptor azureOpenAIConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.AZURE_OPENAI_CONNECTION)
                .addInitialArgument("api_key", "<your-api-key>")
                .addInitialArgument("api_version", "2024-10-21")
                .addInitialArgument("azure_endpoint", "https://your-resource.openai.azure.com")
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor azureOpenAIChatModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.AZURE_OPENAI_SETUP)
                .addInitialArgument("connection", "azureOpenAIConnection")
                .addInitialArgument("model", "my-gpt4o-deployment")         // Your Azure deployment name
                .addInitialArgument("model_of_azure_deployment", "gpt-4o")  // Underlying model for metrics
                .addInitialArgument("temperature", 0.3d)
                .addInitialArgument("max_completion_tokens", 1000)
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}

Azure OpenAI sends media blocks the same way as the OpenAI Chat Completions API; see [Multimodal Input](#multimodal-input).

#### Available Models

Azure OpenAI supports OpenAI models deployed through your Azure subscription. Visit the [Azure OpenAI Models documentation](https://learn.microsoft.com/en-us/azure/ai-services/openai/concepts/models) for the complete and up-to-date list of available models.

Some popular options include:
- **GPT-4o** (gpt-4o)
- **GPT-4** (gpt-4)
- **GPT-4 Turbo** (gpt-4-turbo)
- **GPT-3.5 Turbo** (gpt-35-turbo)

{{< hint warning >}}
Model availability depends on your Azure region and subscription. Always check the official Azure OpenAI documentation for regional availability before implementing in production.
{{< /hint >}}

### Gemini

Google Gemini provides cloud-based chat models through the Gemini Developer API and Vertex AI. The Flink Agentic Streams Gemini integration uses the official Google Gen AI SDK and supports text conversations, system instructions, tool calling, and media in user messages and tool results.

{{< hint warning >}}
Vertex AI support is experimental. The connection path has been smoke-tested during construction but has not yet been verified end to end.
{{< /hint >}}

{{< hint info >}}
The Gemini integration currently has a Java implementation only. To use Gemini from Python agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

#### Prerequisites

1. For the Gemini Developer API, create an API key in [Google AI Studio](https://aistudio.google.com/app/apikey)
2. For Vertex AI, enable Vertex AI in your Google Cloud project and configure Google Cloud credentials

#### GeminiChatModelConnection Parameters

{{< tabs "GeminiChatModelConnection Parameters" >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | String | None | Developer API only. Required unless a proxy at `base_url` supplies the key. |
| `base_url` | String | SDK endpoint | Custom endpoint for the selected backend |
| `timeout` | int | SDK default | Non-negative integer milliseconds. Use numeric `0` to disable the timeout. |
| `max_retries` | int | SDK default (currently 5 total attempts) | Maximum SDK retries after the initial request (experimental). Accepts `0` through `2147483646`. Set `0` to disable SDK retries. |
| `vertex_ai` | boolean | `false` | Select Vertex AI (experimental). This setting takes precedence over SDK backend environment variables. |
| `project` | String | SDK default | Vertex AI project ID (experimental) |
| `location` | String | SDK default | Vertex AI location (experimental) |

Use `project` and `location` only with `vertex_ai=true`. Omit `api_key` for Vertex AI and configure Google Cloud credentials. String options must be non-blank when supplied.

With the default Vertex AI endpoint, the SDK can resolve `project` and `location` from the environment.
If you set both `vertex_ai=true` and `base_url`, you must supply `project` and `location` explicitly, even when the environment defines them.

`max_retries` applies to each SDK call. The built-in Chat action can retry the entire call separately through [`model.max-retries`]({{< ref "docs/operations/configuration#model-calls-tools-and-retries" >}}).

{{< /tab >}}

{{< /tabs >}}

#### GeminiChatModelSetup Parameters

{{< tabs "GeminiChatModelSetup Parameters" >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `connection` | String | Required | Name of the Gemini connection resource |
| `model` | String | `"gemini-3.1-pro-preview"` | Non-blank model name. Omitting it or passing `null` selects the default. |
| `temperature` | double | Model default | Sampling temperature from 0.0 to 2.0. Omit it for models that do not support sampling controls. |
| `max_output_tokens` | long | Model default | Positive integer that fits in the SDK's signed 32-bit field. The model may impose a lower limit. Omit it for image generation models, which do not support it. |
| `additional_kwargs` | Map<String, Object> | `{}` | Also supports `top_k`, `top_p`, and `stop_sequences`. Other keys are ignored. |

{{< /tab >}}

{{< /tabs >}}

A `null` override clears `temperature`, `max_output_tokens`, `top_p`, `top_k`, or
`stop_sequences` for that call.
Direct calls to the connection must supply a model.

If you previously relied on a temperature of `0.1` or a `max_output_tokens` of `1024`, set it explicitly. Move any connection-level `model` to the setup. Both resources reject unknown initialization parameters. Omit `additional_kwargs` in the setup to use its default instead of passing `null`.

#### Usage Example

{{< tabs "Gemini Usage Example" >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    @ChatModelConnection
    public static ResourceDescriptor geminiConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.GEMINI_CONNECTION)
                .addInitialArgument("api_key", System.getenv("GEMINI_API_KEY"))
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor geminiChatModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.GEMINI_SETUP)
                .addInitialArgument("connection", "geminiConnection")
                .addInitialArgument("model", "gemini-3.1-pro-preview")
                .addInitialArgument("max_output_tokens", 1024)
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}

**Multimodal input.** The media blocks of a user message are sent as Gemini parts, in block order, next to its text parts. A tool result can carry PNG, JPEG or WebP images and PDF or plain-text documents, which needs a Gemini 3 or later model; they are sent the same way, in block order:

| Block | Sent as |
|---|---|
| `TextBlock` | a `text` part |
| `ImageBlock`, `AudioBlock`, `VideoBlock`, `DocumentBlock` | Base64 data as an `inlineData` part, or a URL as a `fileData` part with `fileUri`; both carry the block's media type as `mimeType` |

The integration does not restrict URLs, or media types in user messages: the model must accept the media type, and the endpoint must be able to fetch the URL, which differs between the Gemini Developer API and Vertex AI. Audio, video and other media types in tool results raise `UnsupportedContentBlockException` before the request is sent.

**Multimodal output.** Media parts of a response become image, audio, video or document blocks by their MIME type, in response order: inline data becomes a Base64 source and file data a URL source. Interim images that the model marks as thoughts are left out. An assistant message with media can be sent back in the conversation history, in the same form as in a user message. If Gemini returned a thought signature with a media or text part, such as the first text part after the model's thoughts, the block keeps it in its `metadata` under `thought_signature`, and it goes back with that part in an assistant message.

#### Available Models

Visit the [Gemini models documentation](https://ai.google.dev/gemini-api/docs/models) for the complete and up-to-date list of available models.

{{< hint warning >}}
Model availability and names may differ between the Gemini Developer API and Vertex AI. Always check the official Gemini documentation before implementing in production.
{{< /hint >}}

### LiteLLM Router {#litellm-router}

Install `flink-agents[litellm]` in the Python job environment to use this experimental integration. The [LiteLLM Router SDK](https://docs.litellm.ai/docs/routing) runs inside the worker. An agent can call a setup directly or use a Flink [model router]({{< ref "docs/development/calling-llms/model_routing" >}}) to select it. The setup keeps its prompt, tools and skills while LiteLLM chooses a backend.

#### Bailian primary and backup

Set `DASHSCOPE_API_KEY` in the worker environment. Choose the [DashScope API base](https://docs.litellm.ai/docs/providers/dashscope) for your region. This example uses the international endpoint. Register both descriptors on your agent and send chat requests to `assistant`.

```python
from flink_agentic_streams.api.resource import ResourceDescriptor, ResourceName, ResourceType


def register_models(agent):
    base = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1"
    agent.add_resource(
        "pool",
        ResourceType.CHAT_MODEL_CONNECTION,
        ResourceDescriptor(
            clazz=ResourceName.ChatModel.LITELLM_ROUTER_CONNECTION,
            model_list=[
                {
                    "model_name": "primary",
                    "litellm_params": {
                        "model": "dashscope/qwen-plus",
                        "api_base": base,
                    },
                },
                {
                    "model_name": "backup",
                    "litellm_params": {
                        "model": "dashscope/qwen-turbo",
                        "api_base": base,
                    },
                },
            ],
            router_kwargs={
                "routing_strategy": "simple-shuffle",
                "num_retries": 1,
                "timeout": 30,
                "fallbacks": [{"primary": ["backup"]}],
            },
        ),
    )
    agent.add_resource(
        "assistant",
        ResourceType.CHAT_MODEL,
        ResourceDescriptor(
            clazz=ResourceName.ChatModel.LITELLM_ROUTER_SETUP,
            connection="pool",
            model="primary",
            additional_kwargs={"temperature": 0.2},
        ),
    )
```

The equivalent YAML uses the `litellm_router` alias for both resources.

```yaml
agents:
  - name: support
    chat_model_connections:
      - name: pool
        clazz: litellm_router
        model_list:
          - model_name: primary
            litellm_params:
              model: dashscope/qwen-plus
              api_base: https://dashscope-intl.aliyuncs.com/compatible-mode/v1
          - model_name: backup
            litellm_params:
              model: dashscope/qwen-turbo
              api_base: https://dashscope-intl.aliyuncs.com/compatible-mode/v1
        router_kwargs:
          routing_strategy: simple-shuffle
          num_retries: 1
          timeout: 30
          fallbacks:
            - primary: [backup]
    chat_model_setups:
      - name: assistant
        clazz: litellm_router
        connection: pool
        model: primary
        additional_kwargs:
          temperature: 0.2
```

#### Choosing deployments

Give deployments the same `model_name` to balance traffic across them. To use a different model after a failure, give it a separate group name and add it to `fallbacks`. Use model group names as fallback targets. The connection rejects dictionary targets because they can override request parameters during failover. The setup selects the initial group. Each result records that group in `metadata["model_group"]` and the model LiteLLM reports in `model`.

Set `routing_strategy` in `router_kwargs`. The connection supports `simple-shuffle` (the default), `least-busy`, `latency-based-routing` and `usage-based-routing`. The same choices apply to entries in `routing_groups`. Flink runs asynchronous chat calls on worker threads, so each call still uses LiteLLM's synchronous API.

For a custom strategy, omit `routing_strategy`, `routing_strategy_args` and `routing_groups`. Put the following class in an importable module such as `my_app.routing` on each worker. This example always selects the same deployment, even if it is unhealthy.

```python
from litellm.router import CustomRoutingStrategyBase


class FixedDeployment(CustomRoutingStrategyBase):
    def __init__(self, router, index):
        self.router = router
        self.index = index

    def get_available_deployment(self, model, **kwargs):
        return self.router.registry().deployments(model)[self.index]
```

Set `custom_strategy_class="my_app.routing.FixedDeployment"` and `custom_strategy_args={"index": 0}` on the connection. The connection supplies the Router at runtime. Only the class path and arguments travel in the job plan.

#### Execution and recovery

Setups that use the same connection share a Router. Calls can overlap, so custom strategies must handle concurrent requests. Each worker rebuilds its Router after restart. Flink checkpoints exclude local routing counters. To share cooldowns and usage across workers, set `redis_host` and `redis_port` in `router_kwargs` and use consistent deployment IDs. Shared counters do not guarantee a strict global quota.

LiteLLM tries the configured deployments within one durable call. Its `num_retries` defaults to zero. Flink's `max-retries` repeats the entire call after LiteLLM runs out of candidates. One retry at each layer can send four requests to a failing endpoint. Flink counts only its own retries. Recovery reuses recorded results, but an interruption before recording can repeat a request.

#### Requests and results

Use `additional_kwargs` for generation settings. Per-call values take precedence. Flink executes tools and sends their results back through the same setup. Every backend should support the tools you bind. Leave `tools` unset in Router defaults and deployments so Flink can make tool-free finalization calls. Keep `drop_params` disabled when binding tools. The connection rejects streaming and media, and leaves out audio in a response. Keep routing settings on the connection and avoid overriding messages, tools, model, streaming or schema settings through `extra_body`.

LiteLLM 1.114.0 returns the same token counts when a provider omits usage and when it reports two zeros. In both cases the connection returns `usage=None`. It preserves a zero count alongside a positive count.

`AUTO` and `PROMPT` describe the output schema in the prompt. In Python, `NATIVE` sends a Pydantic JSON schema to the selected backend and its fallbacks. Choose backends that accept the schema. For native calls, leave `response_format` unset and `drop_params` disabled in the request, Router defaults and every deployment on the connection. Flink checks these settings before LiteLLM selects a backend. If another group needs a fixed format, give it a separate connection. The connection rejects `additional_drop_params` that remove `response_format`, `tools` or any of their nested fields. If every backend rejects the schema, the call fails.

Java jobs can use `PythonResourceDescriptor` with the `LITELLM_ROUTER_CONNECTION` and `LITELLM_ROUTER_SETUP` constants under `ResourceName.ChatModel.Python`. Install the Python extra on the TaskManagers and set `type: python` for these YAML resources. When calling a Python setup from Java, use prompt-based structured output and bind tools on the setup. The bridge cannot pass a native schema or a nonempty per-call tool list.

### Ollama

Ollama provides local chat models that run on your machine, offering privacy, control, and no API costs.

#### Prerequisites

{{< hint info >}}
Ollama server **0.9.0** or higher is required.
{{< /hint >}}

1. Install Ollama from [https://ollama.com/](https://ollama.com/)
2. Start the Ollama server: `ollama serve`
3. Download a chat model: `ollama pull qwen3:8b`

#### OllamaChatModelConnection Parameters

{{< tabs "OllamaChatModelConnection Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `host` | str | Required | Ollama server URL |
| `timeout` | float | `60.0` | HTTP timeout in seconds; must be positive. Fractional seconds are supported. |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter        | Type   | Default                    | Description |
|------------------|--------|----------------------------|-------------|
| `host`       | String | Required | Ollama server URL |
| `timeout` | long | `60` | HTTP request timeout in seconds; must be positive. |

{{< /tab >}}

{{< /tabs >}}

#### OllamaChatModelSetup Parameters

{{< tabs "OllamaChatModelSetup Parameters" >}}

{{< tab "Python" >}}

| Parameter           | Type                                     | Default  | Description                                     |
|---------------------|------------------------------------------|----------|-------------------------------------------------|
| `model`             | str                                      | Required | Name of the chat model to use                   |
| `temperature`       | float                                    | None     | Non-negative, finite sampling temperature |
| `num_ctx`           | int                                      | None     | Positive context token limit |
| `keep_alive`        | str \| float                             | None     | How long to keep model loaded in memory         |
| `think`             | bool \| Literal["low", "medium", "high"] | None     | Thinking mode |
| `extract_reasoning` | bool                                     | True     | Extract reasoning content from response         |
| `additional_kwargs` | dict                                     | `{}`     | Additional model parameters such as `top_k` and `top_p`. |
{{< /tab >}}

{{< tab "Java" >}}

| Parameter           | Type                                        | Default  | Description                                     |
|---------------------|---------------------------------------------|----------|-------------------------------------------------|
| `model`             | String                                      | Required | Name of the chat model to use                   |
| `temperature`       | Double                                      | null     | Non-negative, finite sampling temperature |
| `num_ctx`           | Integer                                     | null     | Positive context token limit |
| `keep_alive`        | String \| Number                            | null     | Duration string or seconds to keep the model loaded; zero unloads it, negative values keep it loaded |
| `think`             | Boolean \| String                           | null     | Thinking mode. Accepts `true`, `false`, `"low"`, `"medium"`, or `"high"`. |
| `extract_reasoning` | Boolean                                     | true     | Extract reasoning content from response         |
| `additional_kwargs` | Map<String, Object>                         | `{}`     | Additional model parameters such as `top_k` and `top_p`. |

{{< /tab >}}

{{< /tabs >}}

Unset optional model parameters use the model or server defaults.

#### Usage Example

{{< tabs "Ollama Usage Example" >}}

{{< tab "Python" >}}
```python
class MyAgent(Agent):

    @chat_model_connection
    @staticmethod
    def ollama_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OLLAMA_CONNECTION,
            host="http://localhost:11434",
            timeout=120.0
        )

    @chat_model_setup
    @staticmethod
    def my_chat_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OLLAMA_SETUP,
            connection="ollama_connection",
            model="qwen3:8b",
            temperature=0.7,
            num_ctx=4096,
            keep_alive="10m",
            think=True,
            extract_reasoning=True
        )

    ...
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    @ChatModelConnection
    public static ResourceDescriptor ollamaConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_CONNECTION)
                .addInitialArgument("host", "http://localhost:11434")
                .addInitialArgument("timeout", 120)
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor ollamaChatModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_SETUP)
                .addInitialArgument("connection", "ollamaConnection")
                .addInitialArgument("model", "qwen3:8b")
                .addInitialArgument("extract_reasoning", true)
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}


**Multimodal input.** The `ImageBlock`s of a user message are sent as the message's `images`, in block order, next to its text; Ollama's API does not interleave images with text. The images must be Base64 data, and the model must support vision. Images given by URL, other media, and media in system, assistant or tool messages raise `UnsupportedContentBlockException` (Java) or `UnsupportedContentBlockError` (Python) before the request is sent.

**Nullable tool parameters (Java).** Ollama4j takes a single type name per tool parameter, so a parameter declared with `@ToolParam(nullable = true)`, whose schema type is `[<type>, "null"]`, is sent to the model with its non-null type only. The `null` in its `enum`, if it has one, is left out as well. The model is not told that it may pass `null`, although the framework still accepts `null` for that parameter when it validates the tool call arguments.

**Tool parameter schemas (Java).** Ollama4j describes a tool parameter by a type name, a description and string `enum` values. The Java connection sends these and leaves out the other schema keywords. In particular, the element schema (`items`) of an array parameter is not sent, and neither is an `enum` that has a value which is neither a string nor `null`.

#### Available Models

Visit the [Ollama Models Library](https://ollama.com/library) for the complete and up-to-date list of available chat models.

Some popular options include:
- **qwen3** series (qwen3:8b, qwen3:14b, qwen3:32b)
- **llama3** series (llama3:8b, llama3:70b)
- **deepseek** series (deepseek-r1, deepseek-v3.1)
- **gpt-oss**

{{< hint warning >}}
Model availability and specifications may change. Always check the official Ollama documentation for the latest information before implementing in production.
{{< /hint >}}

### OpenAI

OpenAI provides cloud-based chat models with state-of-the-art performance for a wide range of natural language tasks.

#### Prerequisites

1. Create an account at [OpenAI Platform](https://platform.openai.com/)
2. Navigate to [API Keys](https://platform.openai.com/api-keys) and create a new secret key

#### Completions API

##### OpenAICompletionsConnection Parameters

{{< tabs "OpenAICompletionsConnection Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | str | Required | Pass a non-blank key or set `OPENAI_API_KEY`. The SDK module key is the last fallback. |
| `api_base_url` | str | `"https://api.openai.com/v1"` | Base URL. When omitted, Python checks `OPENAI_API_BASE_URL` and then the SDK module before using the default. |
| `max_retries` | int | `3` | Maximum retries after the initial request. Set to `0` to disable retries. |
| `timeout` | float | `60.0` | Request timeout in seconds, up to `2147483.647`. Set to `0` to disable timeouts. |
| `default_headers` | dict | None | Default headers for API requests |
| `default_query` | `dict[str, str]` | None | URL query parameters sent with every request. `extra_query` overrides matching keys. |
| `reuse_client` | bool | `True` | Whether to reuse the OpenAI client between requests |
| `http_client` | httpx.Client or httpx2.Client | None | Custom synchronous HTTP transport for direct Python construction |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | String | Required | OpenAI API key for authentication |
| `api_base_url` | String | `"https://api.openai.com/v1"` | Base URL for OpenAI API |
| `max_retries` | int | `3` | Maximum retries after the initial request. Set to `0` to disable retries. |
| `timeout` | Duration / String / Number | `Duration.ofSeconds(60)` | API request timeout in [duration format]({{< ref "docs/operations/configuration#duration-values" >}}). Unitless integers are milliseconds. Positive durations round up to whole milliseconds, up to `2147483647` ms. Set to `0` to disable timeouts. |
| `default_headers` | Map<String, String> | None | Default headers for API requests |
| `default_query` | `Map<String, String>` | None | URL query parameters sent with every request. `extra_query` overrides matching keys. |

{{< /tab >}}

{{< /tabs >}}

##### OpenAICompletionsSetup Parameters

{{< tabs "OpenAICompletionsSetup Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `model` | str | `"gpt-6-luna"` | Name of the chat model to use |
| `temperature` | float | None | Sampling temperature (0.0 to 2.0) |
| `max_completion_tokens` | int | None | Maximum generated tokens, including reasoning tokens (`1` to `2147483647`). |
| `top_p` | float | None | Nucleus sampling probability from 0 to 1. For `gpt-6-luna`, omit this option or set `reasoning_effort` to `"none"` and use a value greater than 0. |
| `parallel_tool_calls` | bool | None | Allow the model to request multiple tools in one turn. Omitted when no tools are available. |
| `store` | bool | `False` | Store the completion for later retrieval. |
| `strict` | bool | `False` | Enable strict schemas for function tools |
| `reasoning_effort` | str | None | Reasoning effort (`none`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`). Supported values depend on the model. |
| `extra_headers` | `dict[str, str]` | None | HTTP headers added to `default_headers`. Request values win for matching names. |
| `extra_query` | `dict[str, str]` | None | Additional URL query parameters. |
| `timeout` | float | Connection timeout | Override the timeout in seconds. Set to `0` to disable timeouts. |
| `additional_kwargs` | dict | `{}` | Additional request body fields, such as `metadata` or `seed` |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `model` | String | `"gpt-6-luna"` | Name of the chat model to use |
| `temperature` | double | None | Sampling temperature (0.0 to 2.0) |
| `max_completion_tokens` | int | None | Maximum generated tokens, including reasoning tokens (`1` to `2147483647`). |
| `top_p` | double | None | Nucleus sampling probability from 0 to 1. For `gpt-6-luna`, omit this option or set `reasoning_effort` to `"none"` and use a value greater than 0. |
| `parallel_tool_calls` | boolean | None | Allow the model to request multiple tools in one turn. Omitted when no tools are available. |
| `store` | boolean | `false` | Store the completion for later retrieval. |
| `strict` | boolean | `false` | Enable strict schemas for function tools |
| `reasoning_effort` | String | None | Reasoning effort (`none`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`). Supported values depend on the model. |
| `extra_headers` | `Map<String, String>` | None | HTTP headers added to `default_headers`. Request values win for matching names. |
| `extra_query` | `Map<String, String>` | None | Additional URL query parameters. |
| `timeout` | Duration / String / Number | Connection timeout | Override the timeout using the connection's duration format. Set to `0` to disable timeouts. |
| `additional_kwargs` | Map<String, Object> | `{}` | Additional request body fields, such as `metadata` or `seed` |

{{< /tab >}}

{{< /tabs >}}

Pass extra request body fields directly without wrapping them in `extra_body`.

For Chat Completions, Responses and vLLM, a per-call `extra_headers` or `extra_query`
replaces the entire setup map. Pass `None` or `null` for `extra_headers`, `extra_query`
or `timeout` to use the connection default for that option.

{{< hint info >}}
`gpt-6-luna` and `gpt-6-sol` support function calling in Chat Completions only with `reasoning_effort` set to `"none"`. The setup sends `"none"` on a request to one of these two models that carries at least one tool, counting the tools added for skills and sub-agents, when `reasoning_effort` is not set directly, in `additional_kwargs` or for the call. The request's own model and tools decide, so a call that switches `model` to another model gets no default. A value you set is sent as given.
{{< /hint >}}

##### Usage Example

{{< tabs "OpenAI Chat Completions Usage Example" >}}

{{< tab "Python" >}}
```python
class MyAgent(Agent):

    @chat_model_connection
    @staticmethod
    def openai_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION,
            api_key="<your-api-key>",
            api_base_url="https://api.openai.com/v1",
            max_retries=3,
            timeout=60.0
        )

    @chat_model_setup
    @staticmethod
    def openai_chat_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP,
            connection="openai_connection",
            model="gpt-4",
            temperature=0.7,
            max_completion_tokens=1000
        )

    ...
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    @ChatModelConnection
    public static ResourceDescriptor openaiConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OPENAI_COMPLETIONS_CONNECTION)
                .addInitialArgument("api_key", "<your-api-key>")
                .addInitialArgument("api_base_url", "https://api.openai.com/v1")
                .addInitialArgument("timeout", Duration.ofSeconds(60))
                .addInitialArgument("max_retries", 3)
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor openaiChatModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP)
                .addInitialArgument("connection", "openaiConnection")
                .addInitialArgument("model", "gpt-4")
                .addInitialArgument("temperature", 0.7d)
                .addInitialArgument("max_completion_tokens", 1000)
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}

#### Multimodal Input

For the framework's content blocks and source factories, see
[Multimodal Messages]({{< ref "docs/development/calling-llms/chat#message-content-blocks" >}}).
The following conversion applies to Chat Completions, including Azure OpenAI and
vLLM; it does not apply to the OpenAI Responses integration.

The Chat Completions connections (OpenAI, Azure OpenAI and vLLM) send the media blocks of a user message as content parts, in block order:

| Block | Sent as |
|---|---|
| `TextBlock` | a `text` part |
| `ImageBlock` | an `image_url` part: the URL, or a `data:` URI for Base64 data |
| `AudioBlock` | an `input_audio` part, for Base64 WAV or MP3 data (accepted MIME types listed below) |
| `DocumentBlock` | a `file` part: the Base64 data as a `data:` URI, with the block's `name` as the file name (`document` when unset). OpenAI accepts PDF documents only |
| `VideoBlock` | not supported |

Accepted audio MIME types are `audio/wav`, `audio/wave`, `audio/x-wav`, and
`audio/vnd.wave` for WAV, and `audio/mpeg` and `audio/mp3` for MP3.

A user message with only text blocks is still sent as a plain string. Media in system, assistant or tool messages, apart from returned audio (see **Multimodal output** below), audio or documents given by URL, other audio types, and video raise `UnsupportedContentBlockException` (Java) or `UnsupportedContentBlockError` (Python) before the request is sent. Whether a model accepts a given part depends on the model and the server.

**Multimodal output.** When the request asks for audio, for example with `modalities: ["text", "audio"]` and `audio: {"voice": "alloy", "format": "wav"}` in `additional_kwargs`, the returned audio becomes an `AudioBlock` with a Base64 source. Its media type follows the requested format: `audio/wav`, `audio/mpeg` for `mp3`, `audio/flac`, `audio/opus`, `audio/aac`, or `audio/pcm;rate=24000` for `pcm16`. The block keeps the audio ID and when it expires, in Unix seconds, in its `metadata` under `audio_id` and `audio_expires_at`. When the response has no text, the audio transcript becomes a `TextBlock` before the audio. In an assistant message of the conversation history, the audio is sent back by its ID instead of the message text until the ID expires; after that only the text is sent.

See [Provider Capabilities](#provider-capabilities) for other integrations.

#### Responses API

{{< hint info >}}
The OpenAI Responses integration currently has a Java implementation only. To use OpenAI Responses API from Python agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

The Flink Agentic Streams Responses integration sends images and documents from user messages
and tool results, but not audio or video; see **Multimodal input** below. Its capabilities
differ from the Chat Completions integration above, even when both connect to OpenAI.

##### OpenAIResponsesModelConnection Parameters

{{< tabs "OpenAIResponsesModelConnection Parameters" >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | String | Required | OpenAI API key for authentication |
| `api_base_url` | String | `"https://api.openai.com/v1"` | Base URL for OpenAI API (useful for proxies) |
| `max_retries` | int | `3` | Maximum retries after the initial request. Set to `0` to disable retries. |
| `timeout` | Duration / String / Number | `Duration.ofSeconds(60)` | API request timeout in [duration format]({{< ref "docs/operations/configuration#duration-values" >}}). Unitless integers are milliseconds. Positive durations round up to whole milliseconds, up to `2147483647` ms. Set to `0` to disable timeouts. |
| `default_headers` | Map<String, String> | None | Default headers for API requests |
| `default_query` | `Map<String, String>` | None | URL query parameters sent with every request. `extra_query` overrides matching keys. |

{{< /tab >}}

{{< /tabs >}}

##### OpenAIResponsesModelSetup Parameters

{{< tabs "OpenAIResponsesModelSetup Parameters" >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `model` | String | `"gpt-6-luna"` | Name of the chat model to use |
| `temperature` | double | None | Sampling temperature (0.0 to 2.0) |
| `top_p` | double | None | Nucleus sampling probability from 0 to 1. For `gpt-6-luna`, omit this option or set `reasoning.effort` to `"none"`. |
| `parallel_tool_calls` | boolean | None | Allow the model to request multiple tools in one turn. Omitted when no tools are available. |
| `max_output_tokens` | int | None | Maximum generated tokens, including reasoning tokens (`1` to `2147483647`). |
| `strict` | boolean | `false` | Enable strict mode for tool calling schemas |
| `reasoning` | Map<String, Object> | None | Set the reasoning effort and summary, e.g. `{"effort": "medium", "summary": "auto"}`. Supported values depend on the model. A per-call value replaces the entire map. |
| `store` | boolean | `false` | Whether to store the response for later retrieval |
| `instructions` | String | None | System-level instructions for the model |
| `extra_headers` | `Map<String, String>` | None | HTTP headers added to `default_headers`. Request values win for matching names. |
| `extra_query` | `Map<String, String>` | None | Additional URL query parameters. |
| `timeout` | Duration / String / Number | Connection timeout | Override the timeout using the connection's duration format. Set to `0` to disable timeouts. |
| `additional_kwargs` | Map<String, Object> | `{}` | Additional request body fields, such as `metadata` |

{{< /tab >}}

{{< /tabs >}}

##### Usage Example

{{< tabs "OpenAI Responses API Usage Example" >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    @ChatModelConnection
    public static ResourceDescriptor openaiResponsesConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OPENAI_RESPONSES_CONNECTION)
                .addInitialArgument("api_key", "<your-api-key>")
                .addInitialArgument("timeout", Duration.ofSeconds(120))
                .addInitialArgument("max_retries", 3)
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor openaiResponsesChatModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OPENAI_RESPONSES_SETUP)
                .addInitialArgument("connection", "openaiResponsesConnection")
                .addInitialArgument("model", "gpt-5")
                .addInitialArgument("reasoning", Map.of("effort", "medium", "summary", "auto"))
                .addInitialArgument("max_output_tokens", 2048)
                .addInitialArgument("store", true)
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}

**Multimodal input.** The media blocks of a user message are sent as Responses input content, in block order, next to its text blocks. The media blocks of a tool result are sent the same way, with its text blocks, as the output items of its `function_call_output`:

| Block | Sent as |
|---|---|
| `TextBlock` | an `input_text` part |
| `ImageBlock` | an `input_image` part: the URL, or a `data:` URI for Base64 data, with `detail: auto` |
| `DocumentBlock` | an `input_file` part: Base64 data as `file_data` (a `data:` URI) with the block's `name` as `filename` (`document` when unset), or a URL as `file_url` |
| `AudioBlock`, `VideoBlock` | not supported |

A user message or tool result with only text blocks is sent as before. Audio, video, and media in assistant messages raise `UnsupportedContentBlockException` before the request is sent. Which image and file types a model accepts is up to OpenAI.

#### Available Models

Visit the [OpenAI Models documentation](https://platform.openai.com/docs/models) for the complete and up-to-date list of available chat models.

Some popular options include:
- **GPT-5** series (GPT-5, GPT-5 mini, GPT-5 nano)
- **GPT-4.1**
- **gpt-oss** series (gpt-oss-120b, gpt-oss-10b)

{{< hint warning >}}
Model availability and specifications may change. Always check the official OpenAI documentation for the latest information before implementing in production.
{{< /hint >}}

### vLLM

[vLLM](https://docs.vllm.ai) serves open-weight models behind an OpenAI-compatible API and is a popular choice for self-hosted production deployments. Flink Agentic Streams provides a dedicated connection that reuses the OpenAI integration with vLLM-friendly defaults, in both Java and Python.

#### Prerequisites

1. Install vLLM and start a server. For agent use, enable automatic tool calling — Flink Agentic Streams sends tools without a named `tool_choice`, so the server needs `--enable-auto-tool-choice` plus a model-specific `--tool-call-parser` (for Qwen2.5, vLLM recommends `hermes`):

   ```bash
   vllm serve Qwen/Qwen2.5-7B-Instruct --enable-auto-tool-choice --tool-call-parser hermes
   ```

   Without these flags the server can chat but tool calls are not parsed into the OpenAI `tool_calls` field, so the model cannot drive an agent's tools. The parser is model-specific; see the [vLLM tool calling docs](https://docs.vllm.ai/en/stable/features/tool_calling/).
2. By default the server listens on `http://localhost:8000` and requires no API key. If the server is started with `--api-key`, pass the same key in the connection.

#### VLLMChatModelConnection Parameters

{{< tabs "VLLMChatModelConnection Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_base_url` | str | `"http://localhost:8000/v1"` | vLLM server URL |
| `api_key` | str | `"EMPTY"` | Only needed when the server is started with `--api-key`; the placeholder default works for unauthenticated servers. Unlike the OpenAI connection, the `OPENAI_API_KEY` / `OPENAI_API_BASE_URL` environment variables are not consulted |
| `timeout` | float | `60.0` | HTTP request timeout in seconds. Set to `0` to disable timeouts. |
| `max_retries` | int | `3` | Maximum number of API retries |
| `default_headers` | dict | None | Extra HTTP headers for every request |
| `default_query` | `dict[str, str]` | None | URL query parameters sent with every request. `extra_query` overrides matching keys. |
| `reuse_client` | bool | `True` | Reuse the client between requests |
| `http_client` | httpx.Client or httpx2.Client | None | Custom synchronous HTTP transport for direct Python construction |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_base_url` | String | `"http://localhost:8000/v1"` | vLLM server URL |
| `api_key` | String | `"EMPTY"` | Only needed when the server is started with `--api-key`; the placeholder default works for unauthenticated servers |
| `timeout` | Duration / String / Number | `Duration.ofSeconds(60)` | API request timeout in [duration format]({{< ref "docs/operations/configuration#duration-values" >}}); `0` disables timeouts. Integers and unitless integer strings are interpreted as milliseconds. |
| `max_retries` | int | `3` | Retry attempts on failure |
| `default_headers` | Map<String, String> | None | Extra HTTP headers for every request |
| `default_query` | `Map<String, String>` | None | URL query parameters sent with every request. `extra_query` overrides matching keys. |

{{< /tab >}}

{{< /tabs >}}

#### VLLMChatModelSetup Parameters

vLLM shares the [Chat Completions setup](#openaicompletionssetup-parameters) options with these differences.

- `model` is required. Use a name served by the endpoint (see `GET /v1/models`).
- `top_p` must be greater than 0 and at most 1.
- The setup omits `store` and does not accept it as a named parameter.
- The setup leaves `reasoning_effort` unset unless you specify it, even if a served model name matches an OpenAI model.

For vLLM-specific options, set `additional_kwargs` to a map such as
`{"top_k": 20, "chat_template_kwargs": {"enable_thinking": false}}`.

#### Usage Example

{{< tabs "vLLM Usage Example" >}}

{{< tab "Python" >}}

```python
class MyAgent(Agent):

    @chat_model_connection
    @staticmethod
    def vllm_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.VLLM_CONNECTION,
            api_base_url="http://localhost:8000/v1",
        )

    @chat_model_setup
    @staticmethod
    def vllm_chat_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.VLLM_SETUP,
            connection="vllm_connection",
            model="Qwen/Qwen2.5-7B-Instruct",
            temperature=0.3,
        )

    ...
```

{{< /tab >}}

{{< tab "Java" >}}

```java
public class MyAgent extends Agent {

    @ChatModelConnection
    public static ResourceDescriptor vllmConnection() {
        return ResourceDescriptor.Builder.newBuilder(
                        ResourceName.ChatModel.VLLM_CONNECTION)
                .addInitialArgument("api_base_url", "http://localhost:8000/v1")
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor vllmChatModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.VLLM_SETUP)
                .addInitialArgument("connection", "vllmConnection")
                .addInitialArgument("model", "Qwen/Qwen2.5-7B-Instruct")
                .addInitialArgument("temperature", 0.3d)
                .build();
    }

    // ...
}
```

{{< /tab >}}

{{< /tabs >}}

vLLM receives media blocks the same way as the OpenAI Chat Completions API; see [Multimodal Input](#multimodal-input). The model must be multimodal; see the [vLLM multimodal inputs docs](https://docs.vllm.ai/en/stable/features/multimodal_inputs/).

#### Available Models

A vLLM server serves the model(s) it was started with. Query `GET /v1/models` on the server to list them; the `model` value in the setup must match one of the returned names.

### Watsonx (IBM watsonx.ai)

IBM watsonx.ai provides cloud-based chat models, including the IBM Granite series, with enterprise-grade governance and deployment options on IBM Cloud.

#### Prerequisites

1. Provision [watsonx.ai](https://www.ibm.com/products/watsonx-ai) on [IBM Cloud](https://cloud.ibm.com/) and note the service URL for your region.
2. Create a project or deployment space and copy its ID.
3. Create an IBM Cloud API key or supply a bearer token.

#### WatsonxChatModelConnection Parameters

For each of `url`, `api_key`, `token`, `project_id` and `space_id`, a non-blank
argument takes precedence over the corresponding environment variable.
The connection needs a URL, exactly one credential and exactly one project or space.
For example, if you pass `space_id` while `WATSONX_PROJECT_ID` is set, the connection
rejects the combination. Unset `WATSONX_PROJECT_ID` to use the space.

{{< tabs "WatsonxChatModelConnection Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `url` | str | `$WATSONX_URL` | watsonx.ai service endpoint of your region |
| `api_key` | str | `$WATSONX_API_KEY` | IBM Cloud API key |
| `token` | str | `$WATSONX_TOKEN` | Bearer token. It must remain valid for the job lifetime because the connection does not refresh it. |
| `project_id` | str | `$WATSONX_PROJECT_ID` | watsonx.ai project id (or use `space_id`) |
| `space_id` | str | `$WATSONX_SPACE_ID` | Deployment space id, as an alternative to `project_id` |
| `request_timeout` | float | `120.0` | Positive, finite HTTP request timeout in seconds |
| `max_retries` | int | `3` | Retries after the first attempt (0 to 2147483647) |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `url` | String | `$WATSONX_URL` | watsonx.ai service endpoint of your region |
| `api_key` | String | `$WATSONX_API_KEY` | IBM Cloud API key |
| `token` | String | `$WATSONX_TOKEN` | Bearer token. It must remain valid for the job lifetime because the connection does not refresh it. |
| `project_id` | String | `$WATSONX_PROJECT_ID` | watsonx.ai project id (or use `space_id`) |
| `space_id` | String | `$WATSONX_SPACE_ID` | Deployment space id, as an alternative to `project_id` |
| `api_version` | String | `"2025-04-23"` | watsonx.ai REST API version date |
| `iam_url` | String | `"https://iam.cloud.ibm.com"` | IAM endpoint used to exchange the API key for a token |
| `request_timeout` | Duration / String / Integer | `Duration.ofSeconds(120)` | Positive HTTP request timeout in [duration format]({{< ref "docs/operations/configuration#duration-values" >}}). Integers and unitless integer strings are interpreted as milliseconds. |
| `max_retries` | int | `3` | Retries after the first attempt (0 to 2147483647) |

{{< /tab >}}

{{< /tabs >}}

Set `max_retries=0` to disable connection retries for transport failures and
HTTP 408, 429, 500, 502, 503 and 504 responses. The Chat action has a separate
retry budget (`model.max-retries`). In Java, a 401 or 403 can still trigger
one IAM token refresh and a second request when using an API key.

#### WatsonxChatModelSetup Parameters

{{< tabs "WatsonxChatModelSetup Parameters" >}}

{{< tab "Python" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `model` | str | `"ibm/granite-4-h-small"` | Non-blank model ID. An omitted or null model selects the default. |
| `temperature` | float | Unset | Optional sampling temperature. Must be finite and between 0 and 2 inclusive. |
| `max_completion_tokens` | int | Unset | Maximum generated tokens (0 to 2147483647). Use `0` for the model's configured maximum. |
| `extract_reasoning` | bool | `False` | Extract reasoning content (e.g. `<think>` blocks) from response |
| `additional_kwargs` | dict | `{}` | Additional model parameters such as `top_p` and `seed`. |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `model` | String | `"ibm/granite-4-h-small"` | Non-blank model ID. An omitted or null model selects the default. |
| `temperature` | Double | Unset | Optional sampling temperature. Must be finite and between 0 and 2 inclusive. |
| `max_completion_tokens` | Integer | Unset | Maximum generated tokens (0 to 2147483647). Use `0` for the model's configured maximum. |
| `extract_reasoning` | Boolean | `false` | Extract reasoning content (e.g. `<think>` blocks) from response |
| `additional_kwargs` | Map | `{}` | Additional model parameters such as `top_p` and `seed`. |

{{< /tab >}}

{{< /tabs >}}

Omit `temperature` to use the model default. Pass `null` for `temperature` or
`max_completion_tokens` to omit it for one call.

#### Usage Example

The examples read `WATSONX_URL`, `WATSONX_API_KEY` and `WATSONX_PROJECT_ID`
from the environment. They set `top_p` without sending a temperature.

{{< tabs "Watsonx Usage Example" >}}

{{< tab "Python" >}}
```python
class MyAgent(Agent):

    @chat_model_connection
    @staticmethod
    def watsonx_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.WATSONX_CONNECTION,
            max_retries=0,
        )

    @chat_model_setup
    @staticmethod
    def watsonx_chat_model() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.ChatModel.WATSONX_SETUP,
            connection="watsonx_connection",
            model="ibm/granite-4-h-small",
            max_completion_tokens=1024,
            additional_kwargs={"top_p": 0.9},
        )

    ...
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    @ChatModelConnection
    public static ResourceDescriptor watsonxConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.WATSONX_CONNECTION)
                .addInitialArgument("max_retries", 0)
                .build();
    }

    @ChatModelSetup
    public static ResourceDescriptor watsonxChatModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.WATSONX_SETUP)
                .addInitialArgument("connection", "watsonxConnection")
                .addInitialArgument("model", "ibm/granite-4-h-small")
                .addInitialArgument("max_completion_tokens", 1024)
                .addInitialArgument("additional_kwargs", Map.of("top_p", 0.9))
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}

#### Available Models

Visit the [watsonx.ai foundation models documentation](https://www.ibm.com/products/watsonx-ai/foundation-models) for the complete and up-to-date list of available chat models.

Some popular options include:
- **ibm/granite** series (ibm/granite-4-h-small, ibm/granite-3-3-8b-instruct)
- **meta-llama** series (meta-llama/llama-3-3-70b-instruct)
- **mistralai** series (mistralai/mistral-large)

{{< hint warning >}}
Model availability and specifications may change. Always check the official IBM watsonx.ai documentation for the latest information before implementing in production.
{{< /hint >}}
