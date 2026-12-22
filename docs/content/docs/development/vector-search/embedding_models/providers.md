---
title: "Built-in Embedding Model Providers"
weight: 1
type: docs
aliases:
  - /docs/development/vector-search/embedding_models_providers/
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

For connection and setup concepts, see
[Embedding Models]({{< ref "docs/development/vector-search/embedding_models" >}});
for registration methods and scopes, see
[Resources]({{< ref "docs/development/create-agent/resources#registering-resources" >}}).
This page describes the built-in implementations and their provider options.

### Alibaba Cloud Model Studio (DashScope) {#alibaba-cloud-model-studio-dashscope}

This integration connects to Alibaba Cloud Model Studio (Bailian) through the DashScope SDK to access embedding models.

{{< hint info >}}
The DashScope integration currently has a Python implementation only. To use it from Java agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

#### Prerequisites

1. Get an API key from [Alibaba Cloud Model Studio](https://dashscope.console.aliyun.com/)

#### Usage Example

```python
class MyAgent(Agent):

    @embedding_model_connection
    @staticmethod
    def dashscope_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.DASHSCOPE_CONNECTION,
            api_key="your-api-key-here",  # Or set DASHSCOPE_API_KEY env var
            timeout=30.0
        )

    @embedding_model_setup
    @staticmethod
    def dashscope_embedding() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.DASHSCOPE_SETUP,
            connection="dashscope_connection",
            model="text-embedding-v4",
            text_type="query"
        )
```

#### Multimodal Embeddings

Set `api_type="multimodal"` and omit `text_type`. Choose a compatible
multimodal model, or omit `model` to use `qwen3-vl-embedding`.

| Input | Supported forms |
|---|---|
| Text | A string or `TextBlock` |
| Image | `ImageBlock` with an HTTP(S) URL or inline Base64 data |
| Video | `VideoBlock` with an HTTP(S) URL |

Provide URLs that DashScope can access. Use `ImageBlock.from_bytes(media_type, data)`
to encode a local image, or `ImageBlock.from_base64(media_type, data)` if you
already have Base64 data. The
[multimodal API reference](https://help.aliyun.com/en/model-studio/multimodal-embedding-api-reference)
lists model-specific format, size, and batch limits.

A batch can mix text, images, and videos. It returns one independent vector per
input, in input order. The integration does not combine inputs into a single
fused vector; leave `enable_fusion` unset or set it to `False`.

`embed` accepts single inputs or batches and returns an `EmbeddingResult` with
optional token usage. See [Inputs and Results]({{< ref "docs/development/vector-search/embedding_models#inputs-and-results" >}})
for accepted inputs and return values.

#### DashScopeEmbeddingModelConnection Parameters

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `api_key` | str | `$DASHSCOPE_API_KEY` | DashScope API key for authentication |
| `region` | str | `None` | Gateway region. If unset, the SDK resolves it. |
| `workspace` | str | `None` | Selects the workspace's gateway in `region` when `base_url` is unset. |
| `base_url` | str | `None` | Custom HTTP API root, including the native API path (usually `/api/v1`). Overrides the gateway URL. Must not be blank or contain credentials. |
| `timeout` | float | `30.0` | Positive HTTP request timeout in seconds. |
| `max_retries` | int | `0` | Maximum SDK retries per request. Must be non-negative. |

Unknown connection and setup parameters are rejected.

#### DashScopeEmbeddingModelSetup Parameters

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `connection` | str | Required | Registered connection Resource name |
| `api_type` | str | `"text"` | Selects the text or multimodal embedding API |
| `model` | str | `"text-embedding-v4"` for text, `"qwen3-vl-embedding"` for multimodal | Non-blank embedding model name |
| `text_type` | str | None | `"query"` or `"document"` for the text API. Rejected with `api_type="multimodal"`. |
| `dimension` | int | None | Positive number of output vector dimensions (model-dependent) |
| `instruct` | str | None | Task instruction for queries. The text API ignores it unless `text_type="query"`. |
| `additional_kwargs` | dict | `{}` | Additional DashScope parameters at initialization only. Omit this field or pass a map, not `None`. |

Entries in `additional_kwargs` that match `model`, `api_type`, `text_type`,
`dimension` or `instruct` override that parameter before validation. The setup
selects the default model using the resulting `api_type`. Additional provider
fields are passed through; misspellings in these fields may not be reported.

Pass overrides directly to the setup's `embed()`, for example
`setup.embed("query", dimension=256)`. The setup converts and validates the
supplied options for this call only. It rejects `additional_kwargs` even when
empty or `None`. `model` and `api_type` cannot be `None` on a call.

To switch from a text setup to multimodal, supply the model for that API and
clear any inherited `text_type`. For example,
`setup.embed("query", api_type="multimodal", model="qwen3-vl-embedding", text_type=None)`.
Leaving a non-null `text_type` in the merged parameters fails before dispatch.
The next call still uses the original text setup.

Validation errors from setup and connection creation, and from these per-call checks,
name the parameter but not its value. Errors from the DashScope SDK or service are
outside this guarantee.

#### Available Models

See the [text embedding API](https://help.aliyun.com/en/model-studio/text-embedding-synchronous-api)
and [multimodal embedding API](https://help.aliyun.com/en/model-studio/multimodal-embedding-api-reference)
for available models and limits.

Text models include:
- **text-embedding-v4** (default, recommended)
- **text-embedding-v3**
- **text-embedding-v2**
- **text-embedding-v1**

{{< hint warning >}}
Model availability and specifications may change. Always check the official Alibaba Cloud Model Studio documentation for the latest information before implementing in production.
{{< /hint >}}

### Amazon Bedrock

Amazon Bedrock provides embedding capabilities through the Amazon Titan Text Embeddings V2 model via the [InvokeModel API](https://docs.aws.amazon.com/bedrock/latest/userguide/titan-embedding-models.html). The integration supports configurable output dimensions (256, 512, or 1024) and parallelizes batch embedding via a configurable thread pool, since the Titan V2 model processes one text per API call. Authentication is handled via SigV4 using the AWS default credentials chain.

{{< hint info >}}
The Amazon Bedrock embedding integration currently has a Java implementation only. To use Amazon Bedrock embeddings from Python agents, see [Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
{{< /hint >}}

#### Prerequisites

1. An AWS account with [Amazon Bedrock model access](https://docs.aws.amazon.com/bedrock/latest/userguide/model-access.html) enabled for Amazon Titan Text Embeddings V2
2. IAM credentials configured via any method supported by the [AWS Default Credentials Provider](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/credentials-chain.html)

#### BedrockEmbeddingModelConnection Parameters

{{< tabs "BedrockEmbeddingModelConnection Parameters" >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `region` | String | AWS SDK default | AWS region for the Bedrock service. When omitted, the AWS SDK resolves it from the `aws.region` system property, `AWS_REGION`, the AWS profile or instance metadata. Must not be blank |
| `embed_concurrency` | int | `4` | Thread pool size for parallel batch embedding. Must be greater than 0 |
| `max_retries` | int | AWS SDK default | Number of retries the AWS SDK makes after the first attempt, so a request is attempted at most `max_retries + 1` times. Which errors are retried is decided by the retry mode. When omitted, the retry mode's default attempt count applies. Must be at least 0 |
| `retry_mode` | String | AWS SDK default | AWS SDK retry mode: `standard`, `adaptive` or `legacy`. When omitted, the AWS SDK resolves it from the `aws.retryMode` system property, `AWS_RETRY_MODE`, the AWS profile or `AWS_DEFAULTS_MODE` |

Unknown parameters are rejected when the connection is created. The connection does not take
`model`; set the model on `BedrockEmbeddingModelSetup`.

{{< /tab >}}

{{< /tabs >}}

#### BedrockEmbeddingModelSetup Parameters

{{< tabs "BedrockEmbeddingModelSetup Parameters" >}}

{{< tab "Java" >}}

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `connection` | String | Required | Registered connection Resource name; must not be blank |
| `model` | String | `"amazon.titan-embed-text-v2:0"` | Non-blank embedding model name. If you omit `model` or set it to null at setup creation, the setup uses the default. Requests use the Titan Text Embeddings V2 format, so other model families are not supported |
| `dimensions` | int | None | Output embedding dimensions: 256, 512, or 1024. Other values are rejected |
| `additional_kwargs` | Map | `{}` | Initialization only. Entries for `model` and `dimensions` override the named parameters before validation. |

The setup accepts only `model` and `dimensions` as request parameters. Other
keys, including `normalize`, are rejected in setup extras and per-call overrides.
Pass overrides directly, for example
`setup.embed("query", Map.of("dimensions", 512))` in Java or
`setup.embed("query", dimensions=512)` from Python using the Java setup.
The size is validated before contacting Bedrock. Passing a null dimension
uses the model's default for that call; omitting it uses the setup value.
Do not pass `additional_kwargs` to `embed`, even when empty or null.

{{< /tab >}}

{{< /tabs >}}

#### Usage Example

{{< tabs "Amazon Bedrock Embedding Usage Example" >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {

    @EmbeddingModelConnection
    public static ResourceDescriptor bedrockEmbeddingConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.BEDROCK_CONNECTION)
                .addInitialArgument("region", "us-east-1")
                .addInitialArgument("embed_concurrency", 8)
                .build();
    }

    @EmbeddingModelSetup
    public static ResourceDescriptor bedrockEmbedding() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.BEDROCK_SETUP)
                .addInitialArgument("connection", "bedrockEmbeddingConnection")
                .addInitialArgument("model", "amazon.titan-embed-text-v2:0")
                .addInitialArgument("dimensions", 1024)
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}

#### Available Models

The Bedrock embedding integration currently supports:
- **Amazon Titan Text Embeddings V2** (`amazon.titan-embed-text-v2:0`): supports 256, 512, or 1024 dimensions

{{< hint info >}}
The integration always requests **normalized** embeddings (unit vectors), which makes cosine similarity equivalent to dot product. If you need raw, un-normalized vectors, use a custom provider.
{{< /hint >}}

Visit the [Amazon Bedrock Embedding Models documentation](https://docs.aws.amazon.com/bedrock/latest/userguide/titan-embedding-models.html) for the latest information.

{{< hint warning >}}
Model availability varies by AWS region and requires explicit model access enablement in the Bedrock console. Always check the [Amazon Bedrock documentation](https://docs.aws.amazon.com/bedrock/latest/userguide/models-regions.html) for regional availability before implementing in production.
{{< /hint >}}

### Ollama

Ollama provides local embedding models that run on your machine, offering privacy and control over your data.

#### Prerequisites

1. Install Ollama from [https://ollama.com/](https://ollama.com/)
2. Start the Ollama server: `ollama serve`
3. Download each embedding model you use beforehand: `ollama pull <model>`, for example `ollama pull nomic-embed-text`. Neither the Python nor the Java connection pulls models; a request for a model that is not available on the server fails.

#### OllamaEmbeddingModelConnection Parameters

{{< tabs "OllamaEmbeddingModelConnection Parameters" >}}

{{< tab "Python" >}}

| Parameter         | Type  | Default  | Description                                                                         |
|-------------------|-------|----------|-------------------------------------------------------------------------------------|
| `host`            | str   | Required | URL of the Ollama server, such as `http://localhost:11434`. Passed to the `ollama` client without validation; an invalid URL fails, or may be normalized by the client, when the first request is made. Must not contain credentials or other sensitive information, because it may appear in logs and error messages |
| `timeout`         | float | `60.0`   | Request timeout in seconds; must be greater than 0                                 |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter         | Type   | Default  | Description                                                                         |
|-------------------|--------|----------|-------------------------------------------------------------------------------------|
| `host`            | String | Required | URL of the Ollama server, such as `http://localhost:11434`. Passed to the ollama4j client without validation; an invalid URL fails, or may be normalized by the client, when the first request is made. Must not contain credentials or other sensitive information, because it may appear in logs and error messages |

The Java connection has no `timeout` parameter: Java embedding requests have no client-side time limit, because ollama4j does not apply a timeout to them. Passing `timeout` is rejected as an unknown parameter.

{{< /tab >}}

{{< /tabs >}}

Unknown parameters are rejected when the connection is created.

#### OllamaEmbeddingModelSetup Parameters

{{< tabs "OllamaEmbeddingModelSetup Parameters" >}}

{{< tab "Python" >}}

| Parameter           | Type | Default              | Description |
|---------------------|------|----------------------|-------------|
| `connection`        | str  | Required             | Registered connection Resource name; must not be blank |
| `model`             | str  | `"nomic-embed-text"` | Non-blank embedding model name; omitted or `None` at initialization uses this setup default |
| `truncate`          | bool | `True`               | Whether Ollama truncates inputs that exceed the model's context length; if `False`, such inputs fail. `None` is rejected |
| `keep_alive`        | str / int / float | None    | How long the model stays loaded after a request: an Ollama duration such as `"5m"` or `"-1m"`, or a finite number of seconds; omitted or `None` uses the Ollama server's default (5 minutes unless `OLLAMA_KEEP_ALIVE` is set). Ollama validates the duration when a request is made |
| `additional_kwargs` | dict | `{}`                 | Additional Ollama parameters sent with each request, such as `num_ctx`; entries named `model`, `truncate`, or `keep_alive` override the named parameters. Keys must be strings; `None` is rejected |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter           | Type    | Default              | Description |
|---------------------|---------|----------------------|-------------|
| `connection`        | String  | Required             | Registered connection Resource name; must not be blank |
| `model`             | String  | `"nomic-embed-text"` | Non-blank embedding model name; omitted or null at initialization uses this setup default |
| `truncate`          | boolean | `true`               | Whether Ollama truncates inputs that exceed the model's context length; if `false`, such inputs fail. Null is rejected |
| `keep_alive`        | String / Number | None         | How long the model stays loaded after a request: an Ollama duration such as `"5m"` or `"-1m"`, or a finite number of seconds, sent as a duration such as `"300s"`; omitted or null uses the Ollama server's default (5 minutes unless `OLLAMA_KEEP_ALIVE` is set). Ollama validates the duration when a request is made |
| `additional_kwargs` | Map     | `{}`                 | Additional Ollama parameters sent with each request, such as `num_ctx`; entries named `model`, `truncate`, or `keep_alive` override the named parameters. Keys must be strings; null is rejected |

{{< /tab >}}

{{< /tabs >}}

Unknown top-level setup parameters are rejected. Use `additional_kwargs` only when creating the setup. Its entries override the matching named parameters before validation. Ollama receives `model`, `truncate`, and `keep_alive` as request fields and the remaining entries as model `options`.

Pass overrides directly to `setup.embed`, never in `additional_kwargs` (even an empty map or null). For example, with `keep_alive="5m"`, the following calls disable truncation for one request, keep the five-minute duration, and send only `num_ctx` in `options`:

- Python: `setup.embed("query", truncate=False, num_ctx=2048)`
- Java: `setup.embed("query", Map.of("truncate", false, "num_ctx", 2048))`

Omitting a field inherits its setup value. To use the server's duration for one call, pass `keep_alive=None` in Python or `Collections.singletonMap("keep_alive", null)` in Java. The next call uses `"5m"` again. A setup rejects a null `model` or `truncate` override before contacting Ollama.

Direct connection calls require a non-blank `model` and flat, provider-ready arguments. Only a direct connection call can pass a null `truncate` to use the server default.

#### Usage Example
{{< tabs "Ollama Usage Example" >}}

{{< tab "Python" >}}

```python
class MyAgent(Agent):

    @embedding_model_connection
    @staticmethod
    def ollama_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.OLLAMA_CONNECTION,
            host="http://localhost:11434",
            timeout=60.0
        )

    @embedding_model_setup
    @staticmethod
    def ollama_embedding() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.OLLAMA_SETUP,
            connection="ollama_connection",
            model="nomic-embed-text",
            truncate=True,
            keep_alive="5m"
        )

    ...
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {
    
    @EmbeddingModelConnection
    public static ResourceDescriptor ollamaConnection() {
        return ResourceDescriptor.Builder.newBuilder(
                        ResourceName.EmbeddingModel.OLLAMA_CONNECTION)
                .addInitialArgument("host", "http://localhost:11434")
                .build();
    }

    @EmbeddingModelSetup
    public static ResourceDescriptor ollamaEmbedding() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.OLLAMA_SETUP)
                .addInitialArgument("connection", "ollamaConnection")
                .addInitialArgument("model", "nomic-embed-text")
                .addInitialArgument("truncate", true)
                .addInitialArgument("keep_alive", "5m")
                .build();
    }
    
    ...
}
```
{{< /tab >}}

{{< /tabs >}}

#### Available Models

Visit the [Ollama Embedding Models Library](https://ollama.com/search?c=embedding) for the complete and up-to-date list of available embedding models.

Some popular options include:
- **nomic-embed-text**
- **all-minilm**
- **mxbai-embed-large**

{{< hint warning >}}
Model availability and specifications may change. Always check the official Ollama documentation for the latest information before implementing in production.
{{< /hint >}}

### OpenAI

OpenAI provides cloud-based embedding models with state-of-the-art performance.

#### Prerequisites

1. Get an API key from [OpenAI Platform](https://platform.openai.com/)

#### Usage Example

{{< tabs "OpenAI Embedding Usage Example" >}}

{{< tab "Python" >}}
```python
class MyAgent(Agent):

    @embedding_model_connection
    @staticmethod
    def openai_connection() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.OPENAI_CONNECTION,
            api_key="your-api-key-here",
            base_url="https://api.openai.com/v1",
            timeout=30.0,
            max_retries=3
        )

    @embedding_model_setup
    @staticmethod
    def openai_embedding() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.OPENAI_SETUP,
            connection="openai_connection",
            model="text-embedding-3-small",
            dimensions=512,
            additional_kwargs={"user": "indexer"},
        )
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class MyAgent extends Agent {

    @EmbeddingModelConnection
    public static ResourceDescriptor openaiConnection() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.OPENAI_CONNECTION)
                .addInitialArgument("api_key", System.getenv("OPENAI_API_KEY"))
                .addInitialArgument("timeout", Duration.ofSeconds(30))
                .addInitialArgument("max_retries", 3)
                .build();
    }

    @EmbeddingModelSetup
    public static ResourceDescriptor openaiEmbedding() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.OPENAI_SETUP)
                .addInitialArgument("connection", "openaiConnection")
                .addInitialArgument("model", "text-embedding-3-small")
                .addInitialArgument("dimensions", 512)
                .addInitialArgument("additional_kwargs", Map.of("user", "indexer"))
                .build();
    }

    ...
}
```
{{< /tab >}}

{{< /tabs >}}

#### OpenAIEmbeddingModelConnection Parameters

{{< tabs "OpenAIEmbeddingModelConnection Parameters" >}}

{{< tab "Python" >}}

| Parameter      | Type  | Default                       | Description |
|----------------|-------|-------------------------------|-------------|
| `api_key`      | str   | Required                      | OpenAI API key; must be a non-blank string. For an OpenAI-compatible server without authentication, pass a placeholder such as `"unused"` |
| `base_url`     | str   | `"https://api.openai.com/v1"` | Base URL of the OpenAI API or of an OpenAI-compatible server; blank strings are rejected. Passed to the OpenAI SDK without validation; an invalid URL fails when the connection is opened or the first request is made. Must not contain credentials or other sensitive information, because it may appear in logs and error messages |
| `timeout`      | float | `30.0`                        | Timeout in seconds for each request attempt, from 0 to 2147483.647; `0` disables timeouts |
| `max_retries`  | int   | `3`                           | Retries after a failed request attempt, an integer from 0 to 2147483647 |
| `default_headers` | dict  | None                          | Extra HTTP headers for every request, such as `OpenAI-Organization` and `OpenAI-Project` (use these exact names), or headers an OpenAI-compatible gateway needs. Names and values must be strings; HTTP rules for header names and values are left to the SDK. Our validation errors never show header values. When it does not set `OpenAI-Organization` or `OpenAI-Project`, the OpenAI Python SDK may send them from `OPENAI_ORG_ID` and `OPENAI_PROJECT_ID` |
| `default_query` | `dict[str, str]` | None | URL query parameters sent with every request. `extra_query` overrides matching keys. |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter      | Type                       | Default                       | Description |
|----------------|----------------------------|-------------------------------|-------------|
| `api_key`      | String                     | Required                      | OpenAI API key; must be a non-blank string. For an OpenAI-compatible server without authentication, pass a placeholder such as `"unused"` |
| `base_url`     | String                     | `"https://api.openai.com/v1"` | Base URL of the OpenAI API or of an OpenAI-compatible server; blank strings are rejected. Passed to the OpenAI SDK without validation; an invalid URL fails when the connection is created or the first request is made. Must not contain credentials or other sensitive information, because it may appear in logs and error messages |
| `timeout`      | Duration / String / Number | `Duration.ofSeconds(30)`      | Timeout for each request attempt in [duration format]({{< ref "docs/operations/configuration#duration-values" >}}), applied to connecting, reading, writing, and the whole request; from 0 to `Integer.MAX_VALUE` milliseconds, rounded up to whole milliseconds; `0` disables timeouts. Integers and unitless integer strings are interpreted as milliseconds |
| `max_retries`  | Integer                    | `3`                           | Retries after a failed request attempt, an integer from 0 to 2147483647 |
| `default_headers` | Map<String, String>       | None                          | Extra HTTP headers for every request, such as `OpenAI-Organization` and `OpenAI-Project`, or headers an OpenAI-compatible gateway needs. Names and values must be strings; HTTP rules for header names and values are left to the SDK. Our validation errors never show header values. When omitted, no extra headers are sent |
| `default_query` | `Map<String, String>` | None | URL query parameters sent with every request. `extra_query` overrides matching keys. |

{{< /tab >}}

{{< /tabs >}}

`null` or `None` is rejected for every parameter that has a default, and for `api_key`. Note that `timeout` is a number of seconds in Python but a duration in Java, where a bare integer means milliseconds. Unknown parameters, including `model`, `request_timeout`, `organization`, and `project`, are rejected when the connection is created. By default, framework-generated validation error messages omit user-provided parameter values in both languages. Errors raised by the OpenAI SDK or service are outside this guarantee.

#### OpenAIEmbeddingModelSetup Parameters

{{< tabs "OpenAIEmbeddingModelSetup Parameters" >}}

{{< tab "Python" >}}

| Parameter           | Type | Default   | Description |
|---------------------|------|-----------|-------------|
| `connection`        | str  | Required  | Registered connection Resource name; must not be blank |
| `model`             | str  | Required  | OpenAI embedding model name, such as `"text-embedding-3-small"`; must not be blank. May instead be given as an `additional_kwargs` entry |
| `encoding_format`   | str  | `"float"` | `"float"` or `"base64"`; base64 responses are decoded to floats |
| `dimensions`        | int  | None      | Number of dimensions of the output embeddings, an integer from 1 to 2147483647 (text-embedding-3 and later models only); omitted uses the model default |
| `extra_headers` | `dict[str, str]` | None | HTTP headers added to `default_headers`. Request values win for matching names. |
| `extra_query` | `dict[str, str]` | None | Additional URL query parameters. |
| `timeout` | float | Connection timeout | Override the timeout in seconds. Set to `0` to disable timeouts. |
| `additional_kwargs` | dict | `{}`      | Setup-only mapping with string keys. Entries override named parameters or supply extra request body fields such as `user`. The mapping itself cannot be `None` |

{{< /tab >}}

{{< tab "Java" >}}

| Parameter           | Type    | Default   | Description |
|---------------------|---------|-----------|-------------|
| `connection`        | String  | Required  | Registered connection Resource name; must not be blank |
| `model`             | String  | Required  | OpenAI embedding model name, such as `"text-embedding-3-small"`; must not be blank. May instead be given as an `additional_kwargs` entry |
| `encoding_format`   | String  | `"float"` | `"float"` or `"base64"`; base64 responses are decoded to floats |
| `dimensions`        | Integer | None      | Number of dimensions of the output embeddings, an integer from 1 to 2147483647 (text-embedding-3 and later models only); omitted uses the model default |
| `extra_headers` | `Map<String, String>` | None | HTTP headers added to `default_headers`. Request values win for matching names. |
| `extra_query` | `Map<String, String>` | None | Additional URL query parameters. |
| `timeout` | Duration / String / Number | Connection timeout | Override the timeout using the connection's duration format. Set to `0` to disable timeouts. |
| `additional_kwargs` | Map     | `{}`      | Setup-only map with string keys. Entries override named parameters or supply extra request body fields such as `user`. The map itself cannot be null, and extra values must be convertible to JSON |

{{< /tab >}}

{{< /tabs >}}

#### Extra body fields and per-call overrides

At setup creation, including in YAML, put extra fields such as `user` in `additional_kwargs`. Unknown top-level setup keys are rejected. Entries matching a named parameter take precedence over its top-level value before conversion and validation. The setup's `model_kwargs` (Python) or `getParameters()` (Java) returns a fresh, flat map: read `user` directly, not through `additional_kwargs`.

When calling the setup's `embed`, pass overrides **directly** instead of wrapping them in `additional_kwargs`. The setup rejects the wrapper even if empty or null. Each override replaces just that field for one request, including the entire `extra_headers` or `extra_query` map. Pass `None` or `null` for `extra_headers`, `extra_query` or `timeout` to use the connection default for that option. For the setup above:

{{< tabs "OpenAI embedding overrides" >}}
{{< tab "Python" >}}
```python
setup.embed("first", user="batch")     # 512 dimensions, user "batch"
setup.embed("second", dimensions=None)  # Model default dimensions, user "indexer"
setup.embed("third")                    # 512 dimensions, user "indexer"
```
{{< /tab >}}
{{< tab "Java" >}}
```java
setup.embed("first", Map.of("user", "batch")); // 512 dimensions, user "batch"
Map<String, Object> overrides = new HashMap<>();
overrides.put("dimensions", null);
setup.embed("second", overrides); // Model default dimensions, user "indexer"
setup.embed("third");             // 512 dimensions, user "indexer"
```
{{< /tab >}}
{{< /tabs >}}

The setup converts and validates overrides as it does at creation, even for an empty batch. Both languages accept a decimal integer string such as `"256"` for `dimensions`. A null or `None` `dimensions` or extra field is omitted from the request; `model` and `encoding_format` cannot be null. The input always comes from `embed`'s content. Do not pass `input`, resource references, or connection settings such as `api_key` as request fields. Only supply extra JSON fields supported by your endpoint.

Calling the connection's `embed` directly skips setup parsing and validation. Supply the resolved `model`, optional integer `dimensions`, `encoding_format` (`"float"` when null or omitted), and any extra body fields in the same flat form. The connection rejects input overrides and client settings such as `api_key`. It sends other non-null extras as request body fields, so supply only fields intended for the endpoint. In Python, call `open()` before calling the connection's `embed` directly and `close()` when done; an unopened or closed connection raises a `RuntimeError`.

A batch of texts is embedded in a single request, so it must stay within OpenAI's per-request limits (2048 inputs at the time of writing); split larger batches before calling. Token usage reported by the API is available in the `EmbeddingResult` returned by `embed`.

#### Available Models

Visit the [OpenAI Embeddings documentation](https://platform.openai.com/docs/guides/embeddings#embedding-models) for the complete and up-to-date list of available embedding models.

Current popular models include:
- **text-embedding-3-small**
- **text-embedding-3-large**
- **text-embedding-ada-002**

{{< hint warning >}}
Model availability and specifications may change. Always check the official OpenAI documentation for the latest information before implementing in production.
{{< /hint >}}
