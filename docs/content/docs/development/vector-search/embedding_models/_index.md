---
title: "Embedding Models"
weight: 1
type: docs
aliases:
  - /docs/development/embedding_models/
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

# Embedding Models

{{< hint info >}}
Built-in embedding models accept text.
[DashScope multimodal embeddings]({{< ref "docs/development/vector-search/embedding_models/providers#multimodal-embeddings" >}}) also accept images and video files.
{{< /hint >}}

## Overview

Embedding models convert text and supported media into vectors that represent
their meaning. Agents can compare these vectors to find similar content or
retrieve relevant information.

In Flink Agentic Streams, embedding models are essential for:
- **Semantic Search**: Finding relevant documents or information based on meaning rather than exact keyword matches
- **Text Similarity**: Measuring how similar two pieces of text are in meaning
- **Knowledge Retrieval**: Enabling agents to find and retrieve relevant context from large knowledge bases
- **Vector Databases**: Storing and querying embeddings for efficient similarity search

## Getting Started

Register an embedding model connection (`EMBEDDING_MODEL_CONNECTION`) and setup
(`EMBEDDING_MODEL`), then access the setup through the runtime context. The setup's
`connection` field references the connection's registered Resource name. See
[Registering Resources]({{< ref "docs/development/create-agent/resources#registering-resources" >}})
for the Declaration API, programmatic API, YAML, and registration scopes.

### Resource Declaration

The following examples use the Declaration API with Python decorators and Java
annotations.

#### Declare an embedding model connection

The **`@embedding_model_connection`** decorator/ **`@EmbeddingModelConnection`** annotation marks a method that creates an embedding model connection.
This is typically defined once and shared across multiple embedding model setups.

{{< tabs "Declare an embedding model connection" >}}

{{< tab "Python" >}}
```python
@embedding_model_connection
@staticmethod
def embedding_model_connection() -> ResourceDescriptor:
    ...
```
{{< /tab >}}

{{< tab "Java" >}}
```java
@EmbeddingModelConnection
public static ResourceDescriptor embeddingModelConnection() {
    ...
}
```
{{< /tab >}}

{{< /tabs >}}

#### Declare an embedding model setup

The **`@embedding_model_setup`** decorator/ **`@EmbeddingModelSetup`** annotation marks a method that creates an embedding model setup.
Each setup references a registered connection by name.

{{< tabs "Declare an embedding model setup" >}}

{{< tab "Python" >}}
```python
@embedding_model_setup
@staticmethod
def embedding_model_setup() -> ResourceDescriptor:
    ...
```
{{< /tab >}}

{{< tab "Java" >}}
```java
@EmbeddingModelSetup
public static ResourceDescriptor embeddingModelSetup() {
    ...
}
```
{{< /tab >}}

{{< /tabs >}}

### Parameter Configuration

Configure access to the service on the **connection** and request defaults on
the **setup**. Multiple setups can share a connection while using different
models or output dimensions.

| Resource | What to configure | OpenAI examples |
|---|---|---|
| Connection | Credentials, endpoint, and client settings | `api_key`, `base_url`, `timeout`, `max_retries` |
| Setup | The registered connection name, model, and default request parameters | `connection`, `model`, `dimensions`, `encoding_format` |

Use a non-blank string for `model`. You can omit it if the provider supplies a
default. See [Built-in Embedding Model Providers]({{< ref "docs/development/vector-search/embedding_models/providers" >}})
for the options each provider supports.

#### Pass provider-specific parameters

Use `additional_kwargs` when the provider supports a request parameter that
Flink Agentic Streams does not expose as a named setup option. For example, to include
the OpenAI `user` field in embedding requests, add it to the setup descriptor.

- **Python** — `additional_kwargs={"user": "indexer"}`
- **Java** — `.addInitialArgument("additional_kwargs", Map.of("user", "indexer"))`

The OpenAI connection sends `"user": "indexer"` as a top-level field in the
request body. The `additional_kwargs` key itself stays out of the request.

#### Override setup defaults

If a key in `additional_kwargs` also matches a named setup option, its value
takes precedence before validation. For example, an OpenAI setup with
`dimensions=1024` and `additional_kwargs={"dimensions": 512}` uses 512 dimensions
by default.

To change a parameter for one request, pass it directly to `embed`.

| Python | Java | Dimensions |
|---|---|---|
| `setup.embed("first")` | `setup.embed("first")` | 512 |
| `setup.embed("second", dimensions=256)` | `setup.embed("second", Map.of("dimensions", 256))` | 256 |
| `setup.embed("third")` | `setup.embed("third")` | 512 |

Omitted parameters keep their setup values. An explicit `None` or `null` clears
a nullable option. A map replaces the entire previous map. The setup rejects
`additional_kwargs` in an `embed` call, even if the map is empty or null.

### Usage Example

Here's how to define and use embedding models in your agent:

{{< tabs "Usage example" >}}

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
            timeout=30.0
        )

    @embedding_model_setup
    @staticmethod
    def openai_embedding() -> ResourceDescriptor:
        return ResourceDescriptor(
            clazz=ResourceName.EmbeddingModel.OPENAI_SETUP,
            connection="openai_connection",
            model="your-embedding-model-here"
        )

    @action(EventType.InputEvent)
    @staticmethod
    def process_text(event: Event, ctx: RunnerContext) -> None:
        # Get the embedding model from the runtime context
        embedding_model = ctx.get_resource("openai_embedding", ResourceType.EMBEDDING_MODEL)

        # Use the embedding model to generate embeddings
        input_event = InputEvent.from_event(event)
        user_query = str(input_event.input)
        embedding = embedding_model.embed(user_query).embeddings

        # Handle the embedding
        # Process the embedding vector as needed for your use case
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
                .build();
    }

    @Action(EventType.InputEvent)
    public static void processText(Event event, RunnerContext ctx)
            throws Exception {
        InputEvent inputEvent = InputEvent.fromEvent(event);
        // Get the embedding model from the runtime context
        BaseEmbeddingModelSetup embeddingModel =
                (BaseEmbeddingModelSetup)
                        ctx.getResource("ollamaEmbedding", ResourceType.EMBEDDING_MODEL);

        // Use the embedding model to generate embeddings
        String input = (String) inputEvent.getInput();
        float[] embedding = embeddingModel.embed(input).getEmbeddings();

        // Handle the embedding
        // Process the embedding vector as needed for your use case
    }
}
```
{{< /tab >}}

{{< /tabs >}}

## Inputs and Results

Supported inputs depend on the provider and model. See
[Chat Messages]({{< ref "docs/development/calling-llms/chat#message-content-blocks" >}})
for block types and media sources.

Every call returns an `EmbeddingResult` containing the vectors and optional token
usage. Read `.embeddings` in Python or `.getEmbeddings()` in Java to access the
vectors.

| Operation | Python | Java |
|---|---|---|
| Embed a string | `embed("text")`: result contains one vector | `embed("text")`: result contains one `float[]` |
| Embed a batch of strings | `embed(["first", "second"])`: result contains a list of vectors | `embed(List.of(new TextBlock("first"), new TextBlock("second")))`: result contains a `List<float[]>` |
| Embed one block | `embed(block)`: result contains one vector | `embed(block)`: result contains one `float[]` |
| Embed a batch containing media | `embed([text, image, video])`: result contains a list of vectors | `embed(List.of(textBlock, image, video))`: result contains a `List<float[]>` |

A batch returns one vector per input, in input order.

Read `.token_usage` in Python or `.getTokenUsage()` in Java for usage reported by
the provider. It is `None` / `null` when unavailable; batch usage applies to the
whole batch.

For example, `result = embedding_model.embed("hello")` provides both
`result.embeddings` and `result.token_usage`. A one-item batch still contains a
list of vectors; it does not become a single vector.

## Using Cross-Language Providers

For descriptor selection, registration, and runtime requirements, see
[Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}).
[Built-in Providers]({{< ref "docs/development/vector-search/embedding_models/providers" >}}) lists available implementations and their configuration.

## Custom Providers

To add an embedding provider, extend the stable `BaseEmbeddingModelConnection`
and `BaseEmbeddingModelSetup` classes.

### BaseEmbeddingModelConnection

Handles the connection to embedding services and provides the core embedding functionality.
{{< tabs "Custom Embedding Connection" >}}

{{< tab "Python" >}}

```python
class MyEmbeddingConnection(BaseEmbeddingModelConnection):
    def embed(
        self, content: EmbeddingContent, **kwargs: Any
    ) -> EmbeddingResult[list[float] | list[list[float]]]:
        # Validate the input types supported by your provider.
        # Return EmbeddingResult with one vector for a single input, or one per
        # batch item in order. Include token_usage when the provider reports it.
        ...
```

Import `EmbeddingContent` and `EmbeddingResult` from
`flink_agentic_streams.api.embedding_models.embedding_model`.
An input can be a string, a data content block, or a sequence containing either
or both.

{{< /tab >}}

{{< tab "Java" >}}
```java
public class MyEmbeddingConnection extends BaseEmbeddingModelConnection {

    @Override
    public EmbeddingResult<List<float[]>> embed(
            List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
        // Text-only providers validate the entire batch before calling the service.
        List<String> texts = EmbeddingModelUtils.requireTextInputs(blocks, "MyProvider");
        List<float[]> embeddings = ...;
        return new EmbeddingResult<>(embeddings, null);
    }
}
```

Implement the batch `embed` method and return one vector per input, in input
order, with optional token usage. Single-input calls are supported by the base class.

For text-only providers, the experimental `EmbeddingModelUtils.requireTextInputs`
helper extracts text and rejects media before any service call. A multimodal
provider converts its supported block types directly and rejects unsupported ones.
{{< /tab >}}

{{< /tabs >}}

### BaseEmbeddingModelSetup

The setup selects a registered connection and supplies the parameters for each
`embed` request.

#### Declare request options

Extend `BaseEmbeddingModelSetupConfiguration` to declare the parameters your
connection accepts. In this example, `model` is required and `dimensions` is
optional.

{{< tabs "Custom Embedding Setup" >}}

{{< tab "Python" >}}

Set `_setup_configuration` on the setup. List the declared `ResourceOption`
instances in `OPTIONS`. The setup passes their values to the connection by key.
Each key needs a matching setup field. The base class already defines `model`.

```python
from flink_agentic_streams.api.configuration import NonBlank
from flink_agentic_streams.api.embedding_models.embedding_model import (
    BaseEmbeddingModelSetup,
    BaseEmbeddingModelSetupConfiguration,
)
from flink_agentic_streams.api.resource_option import ResourceOption


class MySetupConfig(BaseEmbeddingModelSetupConfiguration):
    RESOURCE_NAME = f"{__name__}.MyEmbeddingSetup"
    MODEL = ResourceOption("model", str, required=True, constraint=NonBlank())
    DIMENSIONS = ResourceOption("dimensions", int)
    OPTIONS = (MODEL, DIMENSIONS)


class MyEmbeddingSetup(BaseEmbeddingModelSetup):
    _setup_configuration = MySetupConfig
    dimensions: int | None = None
```

{{< /tab >}}

{{< tab "Java" >}}

Pass the declared options to the configuration constructor. Pass the parsed
configuration to the setup's superclass and set `model` from that configuration.

```java
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetupConfiguration;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import java.util.List;
import java.util.Map;

class MySetupConfig extends BaseEmbeddingModelSetupConfiguration {
    public static final String RESOURCE_NAME = MyEmbeddingSetup.class.getName();
    public static final ResourceOption<String> MODEL =
            ResourceOption.builder("model", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .build();
    public static final ResourceOption<Integer> DIMENSIONS =
            ResourceOption.builder("dimensions", Integer.class).build();

    MySetupConfig(Map<String, Object> arguments) {
        super(arguments, List.of(MODEL, DIMENSIONS));
    }
}

public class MyEmbeddingSetup extends BaseEmbeddingModelSetup {
    public MyEmbeddingSetup(ResourceDescriptor descriptor, ResourceContext context) {
        this(new MySetupConfig(descriptor.getInitialArguments()), context);
    }

    private MyEmbeddingSetup(MySetupConfig config, ResourceContext context) {
        super(config, context);
        this.model = config.get(MySetupConfig.MODEL);
    }
}
```

{{< /tab >}}

{{< /tabs >}}

When you call `setup.embed("hello")`, the setup passes `model` to the connection.
It also passes `dimensions` if you set it. To see which parameters the setup
will use by default, read `setup.model_kwargs` in Python or call
`setup.getParameters()` in Java. You can override this property or method to
control which parameters the setup passes to the connection.

#### Validation rules

- **Model and connection.** Both names must be non-blank strings. Declare
  `model` with `NonBlank` and either require it or supply a default.
- **Request options.** Include `model` and any other declared options to forward.
  The framework reserves `connection`, `resource_context`, `self`, `content`,
  and `input`.
- **Setup extras.** The base configuration already declares `additional_kwargs`.
  Use it only at setup creation. Each provider decides which extra fields it
  accepts. Configurations without request options reject `additional_kwargs`,
  even as an empty map, unless the provider handles it directly.
