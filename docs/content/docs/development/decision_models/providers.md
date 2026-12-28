---
title: Built-in Decision Model Providers
weight: 1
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

## Built-in Providers

For registration, question types, and result handling, see
[Decision Models]({{< ref "docs/development/decision_models" >}}).

| Service | Connection / setup names in `ResourceName.DecisionModel` | YAML alias |
|---|---|---|
| TypeSafe Jev | `TYPESAFE_CONNECTION` / `TYPESAFE_SETUP` | `typesafe` |
| Alibaba Cloud Model Studio (Bailian) | `TYPESAFE_CONNECTION` / `TYPESAFE_SETUP` | `typesafe` |
| OpenAI Decisions | `OPENAI_CONNECTION` / `OPENAI_SETUP` | `openai` |

The built-in decision models currently have Python implementations only.
To use them from Java, reference the connection and setup constants under
`ResourceName.DecisionModel.Python`. See
[Cross-Language Resources]({{< ref "docs/development/create-agent/resources#cross-language-resources" >}})
for details.

Both YAML loaders support these models with `type: python`.

Every setup requires non-blank strings for `connection` (the registered connection
name) and `model` (a model available to the account). Configure credentials,
the API root and HTTP defaults on the connection. Supply input and questions
on each call.

### TypeSafe Jev

Set `TYPESAFE_API_KEY` and choose a model such as `jev-latest`. The
[quick start]({{< ref "docs/development/decision_models#quick-start" >}})
shows registration and usage.

The following connection options apply to both Jev and Bailian:

| Parameter | Default | Description |
|---|---|---|
| `api_key` | `TYPESAFE_API_KEY` | Service API key. |
| `base_url` | `https://api.typesafe.ai` | API root, without `/v1/systemone`. |
| `timeout` | Default client timeout | Positive timeout in seconds for each HTTP operation. |

Input must be text, a JSON object, or an array. Instructions and score
descriptions accept the same content types. Choice descriptions also accept
`None`. Choice and Score may omit instructions when their criteria fully
describe the question. Predicate requires instructions or a true/false
description. Explicit refusal answers are not supported.

The connection accepts 1–255 choices and nonempty score scales. Question count
and score capacity depend on the selected service; consult the
[TypeSafe API](https://docs.typesafe.ai/api) for Jev's limits.

### Alibaba Cloud Model Studio (Bailian)

Bailian uses the TypeSafe connection and setup. Set `model="decision-model"`
on the setup, and explicitly configure the Bailian `api_key` and `base_url`
on the connection.

Find the endpoint for your account in the
[Bailian API documentation](https://help.aliyun.com/zh/model-studio/decision-model-api).
The TypeSafe SDK automatically appends `/v1/systemone`, so set `base_url` to
the root ending in `/compatible-mode`, without `/v1` or `/v1/systemone`.

#### Images

Supply image data in `request_params["extra_body"]`. The following snippet
uses the registered Bailian setup `model` inside an Action:

```python
from flink_agentic_streams.api.decision_models import ChoiceQuestion, DecisionRequest

request = DecisionRequest(
    input="Review the photograph attached to this ticket.",
    questions={
        "animal": ChoiceQuestion(
            instructions="Which animal is visible?",
            criteria={"dog": "A dog", "cat": "A cat", "other": "Other or none"},
        ),
    },
)
result = model.decide(
    request,
    request_params={
        "extra_body": {
            "image": {
                "url": "https://dashscope.oss-cn-beijing.aliyuncs.com/images/dog_and_girl.jpeg",
            },
        },
    },
)
```

Choose one image field per request:

| Field | Value and visibility |
|---|---|
| `image` | One image object, shared by all questions. |
| `images` | An array of image objects, shared by all questions. |
| `assets` | An ID-to-image map. Each image includes `type: "image"` and must be referenced. |

Each image uses either `url` (HTTP(S) or a Base64 Data URL) or `data_base64`
(pure Base64). For `assets`, an entire string value matching an asset ID is a
reference: in `input` it shares the image with all questions; in a question's
`instructions` or `criteria` it belongs to that question. See the
[Bailian API](https://help.aliyun.com/zh/model-studio/decision-model-api)
for image formats and capacity limits.

The same options work with event-driven calls and Java callers. Images are
request-specific; do not configure them on the shared connection.

### OpenAI Decisions

Set `OPENAI_API_KEY` and choose an available decision model, such as `gpt-6-luna`.
Use `OPENAI_CONNECTION` / `OPENAI_SETUP` in Python or `clazz: openai` in YAML.

| Connection parameter | Default | Description |
|---|---|---|
| `api_key` | `OPENAI_API_KEY` | OpenAI API key. |
| `base_url` | `OPENAI_BASE_URL` or the OpenAI endpoint | API base URL. |
| `timeout` | Default client timeout | Non-negative timeout in seconds. Set `0` to disable it. |
| `max_retries` | Default client retry policy | Non-negative integer. Set `0` to disable SDK retries. |

Input must be non-null JSON. Text is preserved; structured content is sent as
JSON text. Choice and Score require `instructions`; Predicate can instead
supply true/false criteria. Choice and score descriptions may be `None`.
Individual questions may return `RefusalAnswer`.

Requests accept 1–200 questions, 2–255 choices, and 2–10 score levels.
See the [OpenAI Decisions guide](https://developers.openai.com/api/docs/guides/decisions)
for model availability and service limits.

### Per-call options

Pass a JSON-valued map to `model.decide(request, request_params=...)` in Python
or `model.decide(request, requestParams)` in Java. For event-driven calls, pass
the same options to `DecisionRequestEvent`. Options apply only to that request;
they cannot replace its model, input, or questions.

| Option | TypeSafe / Bailian | OpenAI |
|---|---|---|
| `timeout` | Per-call HTTP timeout in seconds | Per-call HTTP timeout in seconds |
| `extra_headers` | Additional HTTP headers | Additional HTTP headers |
| `extra_body` | Additional JSON request fields, including Bailian images | Additional JSON request fields |
| `retry` | Retry settings, e.g. `{"max_retries": 0}` | Configure `max_retries` on the connection |

Provider request failures raise errors. With event-driven calls, the built-in
Action can also retry the entire call according to `model.max-retries`; account for
both retry settings when choosing latency and request budgets.
