---
title: "Structured Output"
weight: 8
type: docs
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

## Overview

Structured output makes a chat model return an object that matches a schema you define, instead of free text. A [`ChatResponseEvent`]({{< ref "docs/development/calling-llms/chat#handle-success-and-failure" >}}) carries the parsed object in `getStructuredOutput()` (Java) or `structured_output` (Python).

There are two ways to get the model to follow the schema:

- **Native:** the schema is sent in the provider's own structured-output parameter (for example OpenAI `response_format` or Anthropic `output_config.format`). The provider constrains the model's output to the schema.
- **Prompt:** the model is asked in the prompt text to reply in JSON that matches the schema, and the framework parses the reply. This works with every model, but nothing enforces the shape.

You choose a *strategy*, and each provider connection reports whether it can apply the schema natively. The built-in chat action combines the two for each model it tries. Both the ReAct Agent and custom actions that send a `ChatRequestEvent` get the corresponding schema instruction automatically.

If your custom action already includes the schema or JSON formatting rules in its prompt, remove those instructions to avoid duplicates or conflicts. Keep any guidance about what the fields mean.

## Declare a Schema

A schema is one of:

| Schema | Python | Java |
|---|---|---|
| Typed class | Pydantic `BaseModel` subclass | POJO `Class` |
| Flink row type | `RowTypeInfo` | `RowTypeInfo` |

Only a typed class can be applied natively. A `RowTypeInfo` always uses the prompt path. For a flat `RowTypeInfo` whose fields are all string, boolean or numeric types, the chat action describes the schema to the model as JSON Schema with every field required and `additionalProperties: false`. Other row types keep their existing behavior.

Pass the schema to a [ReAct Agent]({{< ref "docs/development/react_agent" >}}) with `output_schema`, or put it on a `ChatRequestEvent` when you [send chat requests yourself]({{< ref "docs/development/calling-llms/chat" >}}).

On a `ChatRequestEvent`:

- **Python:** wrap the schema in `OutputSchema`, as in the example below.
- **Java:** pass a POJO class directly. Wrap a `RowTypeInfo` with `new OutputSchema(rowTypeInfo)`. Only the ReAct Agent wraps it for you. A bare `RowTypeInfo` on the event fails with `Unsupported output schema`.

{{< tabs "Declare a Schema" >}}

{{< tab "Python" >}}
```python
class Review(BaseModel):
    summary: str
    sentiment: Sentiment  # an Enum, see "Enum Fields" below

# ReAct Agent
agent = ReActAgent(chat_model=chat_model_descriptor, output_schema=Review)

# Custom action
ctx.send_event(
    ChatRequestEvent(
        model="my_chat_model",
        messages=[ChatMessage.user(f"Review the text below.\n\n{text}")],
        output_schema=OutputSchema(output_schema=Review),
    )
)
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public class Review {
    public String summary;
    public Sentiment sentiment; // an enum, see "Enum Fields" below
}

// ReAct Agent
ReActAgent agent =
        ReActAgent.builder(chatModelDescriptor)
                .prompt(prompt)
                .outputSchema(Review.class)
                .build();

// Custom action
ctx.sendEvent(
        new ChatRequestEvent(
                "myChatModel",
                List.of(ChatMessage.user("Review the text below.\n\n" + text)))
                .withOutputSchema(Review.class));
```
{{< /tab >}}

{{< /tabs >}}

## Read the Result

A ReAct Agent emits the parsed object as its output. In a custom Action, read the
structured output from a successful `ChatResponseEvent`, as shown below.

For a `RowTypeInfo` schema, the result is a `Row` with each field converted to its
declared type. Use JSON numbers for numeric fields and ISO-8601 strings with a
UTC offset for `Instant` fields. Missing fields or incompatible values cause
parsing to fail. Flink Agentic Streams preserves explicit `null` values and ignores extra
fields.

{{< tabs "Read the Result" >}}

{{< tab "Python" >}}
```python
@action(ChatResponseEvent.EVENT_TYPE)
@staticmethod
def process_response(event: Event, ctx: RunnerContext) -> None:
    response = cast("ChatResponseEvent", event)
    if response.is_failed:
        raise RuntimeError(response.error)
    review = Review.model_validate(response.structured_output)
    ctx.send_event(OutputEvent(output=review.summary))
```
{{< /tab >}}

{{< tab "Java" >}}
```java
@Action(EventType.ChatResponseEvent)
public static void processResponse(Event event, RunnerContext ctx) throws Exception {
    ChatResponseEvent response = ChatResponseEvent.fromEvent(event);
    if (response.isFailed()) {
        throw new IllegalStateException(response.getError());
    }
    Review review = (Review) response.getStructuredOutput();
    ctx.sendEvent(new OutputEvent(review.summary));
}
```
{{< /tab >}}

{{< /tabs >}}

The structured output may sometimes arrive as a `Map` or `dict` instead of an instance
of your application type. In that case, deserialize it into your application type
before accessing its fields. See
[Serialization and Typed Values]({{< ref "docs/development/create-agent/events#json-serialization" >}}).

## Choose a Strategy

Set `structured_output_strategy` on the chat model **setup** (not the connection). The value is case-insensitive.

| Strategy | Behavior |
|---|---|
| `AUTO` (default) | Native when the connection recommends native output for the model (see [Provider Support](#provider-support)). Otherwise the prompt path, silently. This includes a request that cannot carry the schema. |
| `NATIVE` | Native whenever the request can carry the schema, even for a model that is not on the recommended list. If it cannot (for example a `RowTypeInfo` schema, or a blocker listed in [Provider Support](#provider-support)), it raises `IllegalArgumentException` (Java) or `ValueError` (Python) before any model call. |
| `PROMPT` | Ask the model for JSON matching the schema and parse its reply. |

{{< tabs "Choose a Strategy" >}}

{{< tab "Python" >}}
```python
ResourceDescriptor(
    clazz=ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP,
    connection="openai_connection",
    model="gpt-4o-mini",
    structured_output_strategy="native",
)
```
{{< /tab >}}

{{< tab "Java" >}}
```java
ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OPENAI_COMPLETIONS_SETUP)
        .addInitialArgument("connection", "openaiConnection")
        .addInitialArgument("model", "gpt-4o-mini")
        .addInitialArgument("structured_output_strategy", "native")
        .build();
```
{{< /tab >}}

{{< /tabs >}}

{{< hint info >}}
`AUTO` falling back is silent. If a request you expect to be native is not, check the model name against [Provider Support](#provider-support), or set `NATIVE` to get an error that names the reason.
{{< /hint >}}

## How Native Output Behaves

The events your actions send and handle are the same on both paths. These points differ:

```text
Prompt path:  ChatRequestEvent → model call (tool loop)
                               → parse JSON answer → ChatResponseEvent

Native path:  ChatRequestEvent → model call (tool loop, schema in prompt only)
                               → one conversion call (schema, no tools)
                               → parse answer → ChatResponseEvent
```

- **Native constraints apply only to the final answer.** During the tool loop the schema is described in the prompt, so tools work as usual.
- **Native output normally adds one conversion call after the tool loop.** The model converts its answer into the schema's format without adding information. This adds latency and cost. The conversion response is the `response` on the `ChatResponseEvent`. When a soft budget limit forces a final answer, the chat action disables tools and applies the native schema directly in that call.
- **The prompt path has no conversion call.** The chat action asks the model to return JSON matching the schema. This also applies when `AUTO` falls back to the prompt path.
- **The native path asks for the information needed for every required field.** The model can answer in prose because the conversion call handles formatting.
- **Instructions follow the selected model.** Each model receives one schema instruction per tool-loop request. The chat action inserts it after the first system message in the rendered prompt, or at the start if there is none. Skill discovery follows the schema instruction when enabled. These instructions stay out of conversation history and quality checks, so a fallback or escalation can use a different strategy.
- **A reply that cannot be parsed fails the request.** You get a failed `ChatResponseEvent` after the configured retries. See [Handle Success and Failure]({{< ref "docs/development/calling-llms/chat#handle-success-and-failure" >}}).

## Provider Support

"Recommended" is what `AUTO` needs to go native. Models outside it still go native under `NATIVE`, unless the last column lists a blocker. A blocked request uses the prompt path under `AUTO` and `PROMPT`, and fails under `NATIVE`.

| Provider | Languages | Recommended models (`AUTO` goes native) | Blocked (besides a non-typed-class schema) |
|---|---|---|---|
| OpenAI | Java, Python | `gpt-4o-mini`, `gpt-4o-search-preview`, `gpt-4.1`, `gpt-5`, `gpt-6` and `o3`, `o4-mini` families (names that start with these), plus `gpt-4o`, `gpt-4o-2024-08-06`, `gpt-4o-2024-11-20`, `o1`, `o1-2024-12-17`. Audio, realtime, TTS and transcribe variants are excluded. | The schema has an open-keyed field |
| OpenAI Responses | Java | none | Always. Use the prompt path. |
| Azure OpenAI | Java, Python | The model named by `model_of_azure_deployment` is one of `gpt-5.1`, `gpt-5.1-chat`, `gpt-5`, `gpt-5-mini`, `gpt-5-nano`, `o3`, `o3-mini`, `o4-mini`, `o1`, `gpt-4o-mini`, `gpt-4.1`, `gpt-4.1-mini`, `gpt-4.1-nano`. | `api_version` older than `2024-08-01`, or not a date. The schema has an open-keyed field. |
| vLLM | Java, Python | Any model | Java only: the schema has an open-keyed field |
| Anthropic | Java, Python | `claude-opus-4-6`, `-4-7`, `-4-8`, `-5`; `claude-sonnet-4-6`, `-5`; `claude-fable-5`; `claude-mythos-5`; `claude-mythos-preview`; and the `claude-opus-4-5`, `claude-sonnet-4-5`, `claude-haiku-4-5` aliases and their dated versions | You supply `output_config.format`. The schema has an open-keyed field. |
| Amazon Bedrock | Java | A fixed list of Converse models (a regional or global inference-profile prefix is ignored). ARNs are never recommended. | |
| Gemini | Java | `gemini-*` text models. Image, TTS, audio, live, transcribe, embedding and omni variants are excluded. | The request binds tools. The schema has a `JsonNode` field. |
| LiteLLM Router | Python | None. A group can route to different backends. | Use `NATIVE` only with backends that accept the requested JSON schema, including all fallbacks. |
| Ollama | Java, Python | Any model | |
| watsonx | Java, Python | Any model | |
| DashScope | Python | Models such as `qwen3.7-max`, `qwen3.7-plus`, `qwen3.7-flash`, `qwen3.8-max`, and `qwen3.8-flash`. See [DashScope's JSON Schema support](https://help.aliyun.com/en/model-studio/qwen-structured-output) and [Flink Agentic Streams usage requirements]({{< ref "docs/development/calling-llms/chat-models/providers#dashscope-structured-output" >}}). | |

Notes:

- **DashScope speech recognition and image generation or editing do not accept `output_schema`.** This applies to Java and Python, regardless of the structured-output strategy.
- **Azure OpenAI** matches `model_of_azure_deployment`, not the deployment name, because a deployment name can be anything. If you do not set it, `AUTO` stays on the prompt path (`NATIVE` still goes native). Set it to get `AUTO` native on Azure, as in the example below.
- **Gemini** blocks native output when the request binds tools. The conversion call is tool-free, so this only affects direct connection calls. A newer model that does not support the schema field fails with `400 INVALID_ARGUMENT`. Constraints such as `pattern` and `minLength` are ignored by the server.
- **Ollama** needs a server at v0.5.0 or later. Ollama Cloud and the MLX runner accept the schema but do not enforce it.
- **Bedrock** rejects recursive schemas, and map values are untyped.
- **An open-keyed field blocks native output on OpenAI, Azure OpenAI, Anthropic and Java vLLM.** That is a field whose keys are not fixed in advance, at any depth: a Java `Map` or Jackson `JsonNode` field, or a Python `dict` field or a Pydantic model with `extra="allow"`. These providers need every object in the schema to list its keys. Gemini blocks only a `JsonNode` field, because it can type a `Map`'s values. Python vLLM keeps the field native, because vLLM's guided decoding enforces it. To stay native, use a nested class with named fields.
- **A native parameter you set yourself conflicts.** Do not put `response_format` (OpenAI-compatible providers) or `output_config.format` (Anthropic) in `additional_kwargs` or model parameters when you use an output schema. Azure OpenAI, watsonx and DashScope raise an error when the schema would overwrite your value. For Anthropic, an explicit format blocks native schema generation. Setting only `effort` leaves the framework free to add `format` to the same `output_config`.
- **Cross-language setups never go native.** A chat model from the other language, reached through a [cross-language resource]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}}), cannot carry a schema across the bridge. `AUTO` and `PROMPT` use the prompt path, and `NATIVE` raises. To use a provider natively, declare the agent in that provider's language.

For example, this Azure OpenAI setup goes native under `AUTO`, because the deployment's model is `gpt-4o-mini`. Without `model_of_azure_deployment`, the same setup would use the prompt path.

{{< tabs "Azure OpenAI Example" >}}

{{< tab "Python" >}}
```python
@chat_model_setup
@staticmethod
def azure_openai_chat_model() -> ResourceDescriptor:
    return ResourceDescriptor(
        clazz=ResourceName.ChatModel.AZURE_OPENAI_SETUP,
        connection="azure_openai_connection",
        model="my-deployment",  # Your Azure deployment name
        model_of_azure_deployment="gpt-4o-mini",  # The model behind it
    )
```
{{< /tab >}}

{{< tab "Java" >}}
```java
@ChatModelSetup
public static ResourceDescriptor azureOpenAIChatModel() {
    return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.AZURE_OPENAI_SETUP)
            .addInitialArgument("connection", "azureOpenAIConnection")
            .addInitialArgument("model", "my-deployment") // Your Azure deployment name
            .addInitialArgument("model_of_azure_deployment", "gpt-4o-mini") // The model behind it
            .build();
}
```
{{< /tab >}}

{{< /tabs >}}

The connection's `api_version` must be `2024-08-01` or later, for example `2024-10-21`.

## Schema Rules

### Enum Fields

List the values the model should return, in the form the model reads back:

- **Python:** a Pydantic `Enum` lists its values. A string enum gives `"type": "string"` and a numeric enum gives `"type": "integer"`.
- **Java:** the native schema lists each constant under the value Jackson serializes it to, typed as that value: a `@JsonProperty` name, a `@JsonValue` result, or the Java name. An integer `@JsonValue` gives `"type": "integer"`. An enum with `@JsonFormat(shape = OBJECT)` and no other Jackson customization is listed by its constant names, which a default `ObjectMapper` reads back. Jackson reads the values back by default when a `@JsonValue` method returns a `String` or an integral primitive or wrapper; other return types, such as floating-point, `boolean`, `BigInteger` or `Object`, may need matching deserialization support, such as a `@JsonCreator`. The chat action's prompt text uses a different generator (see [Java POJOs](#java-pojos)).

{{< tabs "Enum Fields" >}}

{{< tab "Python" >}}
```python
class Sentiment(str, Enum):
    POSITIVE = "positive"
    NEGATIVE = "negative"
```
{{< /tab >}}

{{< tab "Java" >}}
```java
public enum Sentiment {
    @JsonProperty("positive") POSITIVE,
    @JsonProperty("negative") NEGATIVE
}

// or
public enum Sentiment {
    POSITIVE("positive"),
    NEGATIVE("negative");

    private final String label;

    Sentiment(String label) {
        this.label = label;
    }

    @JsonValue
    public String label() {
        return label;
    }
}
```
{{< /tab >}}

{{< /tabs >}}

### Java POJOs

Java POJOs used as output schemas must support JSON round-tripping with a default Jackson `ObjectMapper`.

- **Descriptions and required fields.** `@JsonPropertyDescription` and `@JsonClassDescription` are sent in the native schema, and every field is required (an `Optional` field is required but nullable on OpenAI, Azure OpenAI and Anthropic). The chat action's *prompt text* is rendered by a different generator, which has no descriptions, and lists a field as required only when it has `@JsonProperty(required = true)`. The prompt path therefore describes the schema less fully than the native path.
- **`Map` and `JsonNode` fields.** On OpenAI, Azure OpenAI, Anthropic and vLLM, a schema with either field uses the prompt path under `AUTO` and fails under `NATIVE`. The native schema would describe the field as an empty object that allows no keys, so the model could only return `{}`. Gemini keeps a `Map` native and types its values, but blocks a `JsonNode` field the same way. Ollama and watsonx type the map values. To stay native everywhere, use a nested class.
- **Recursive types.** A self-referential POJO cannot be rendered as a schema instruction. The ReAct Agent rejects it at construction time. A custom chat request fails before the model call.

### Python Models

The schema comes from Pydantic's `model_json_schema()`, so field descriptions and defaults are included. A model that Pydantic cannot express raises a `TypeError` naming the schema when it is rendered. A `dict` field, or a model with `extra="allow"`, blocks native output on OpenAI, Azure OpenAI and Anthropic, as a `Map` does in Java. Use a nested model to stay native there. vLLM keeps the field native.

## Next Steps

- See [Built-in Chat Model Providers]({{< ref "docs/development/calling-llms/chat-models/providers" >}}) for how to declare each connection and setup.
- Use the [ReAct Agent]({{< ref "docs/development/react_agent" >}}) to get structured output from an agent with tools.
