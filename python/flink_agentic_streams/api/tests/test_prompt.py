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
import pytest

from flink_agentic_streams.api.chat_message import (
    ChatMessage,
    ImageBlock,
    MessageRole,
    ReasoningBlock,
    TextBlock,
    ToolCallBlock,
    ToolResultBlock,
)
from flink_agentic_streams.api.prompts.prompt import LocalPrompt, Prompt


@pytest.fixture(scope="module")
def text_prompt() -> Prompt:
    template = (
        "You ara a product review analyzer, please generate a score and the dislike reasons"
        "(if any) for the review. "
        "The product {product_id} is {description}, and user review is '{review}'."
    )

    return Prompt.from_text(text=template)


def test_prompt_from_text_to_string(text_prompt: LocalPrompt) -> None:
    assert text_prompt.format_string(
        product_id="12345",
        description="wireless noise-canceling headphones with 20-hour battery life",
        review="The headphones broke after one week of use. Very poor quality",
    ) == (
        "You ara a product review analyzer, please generate a score and the "
        "dislike reasons(if any) for the review. The product 12345 is wireless "
        "noise-canceling headphones with 20-hour battery life, and user review is "
        "'The headphones broke after one week of use. Very poor quality'."
    )


def test_prompt_from_text_to_messages(text_prompt: LocalPrompt) -> None:
    assert text_prompt.format_messages(
        variables={
            "product_id": "12345",
            "description": "wireless noise-canceling headphones with 20-hour battery life",
            "review": "The headphones broke after one week of use. Very poor quality",
        }
    ) == [
        ChatMessage.of(
            MessageRole.SYSTEM,
            "You ara a product review analyzer, please generate a score and the "
            "dislike reasons(if any) for the review. The product 12345 is wireless "
            "noise-canceling headphones with 20-hour battery life, and user review is "
            "'The headphones broke after one week of use. Very poor quality'.",
        )
    ]


def test_rejects_empty_message_templates() -> None:
    with pytest.raises(ValueError, match="at least 1"):
        Prompt.from_messages([])
    with pytest.raises(ValueError, match="at least 1"):
        LocalPrompt.model_validate_json('{"template":[]}')


def test_empty_text_template_is_valid() -> None:
    assert Prompt.from_text("").format_string() == ""


@pytest.fixture(scope="module")
def messages_prompt() -> Prompt:
    template = [
        ChatMessage.of(
            MessageRole.SYSTEM,
            "You ara a product review analyzer, please generate a score and the dislike reasons"
            "(if any) for the review.",
        ),
        ChatMessage.of(
            MessageRole.USER,
            "The product {product_id} is {description}, and user review is '{review}'.",
        ),
    ]

    return Prompt.from_messages(messages=template)


def test_prompt_from_messages_to_string(messages_prompt: LocalPrompt) -> None:
    assert messages_prompt.format_string(
        product_id="12345",
        description="wireless noise-canceling headphones with 20-hour battery life",
        review="The headphones broke after one week of use. Very poor quality",
    ) == (
        "system: You ara a product review analyzer, please generate a score and the "
        "dislike reasons(if any) for the review.\n"
        "user: The product 12345 is wireless "
        "noise-canceling headphones with 20-hour battery life, and user review is "
        "'The headphones broke after one week of use. Very poor quality'."
    )


def test_prompt_from_messages_to_messages(messages_prompt: LocalPrompt) -> None:
    assert messages_prompt.format_messages(
        variables={
            "product_id": "12345",
            "description": "wireless noise-canceling headphones with 20-hour battery life",
            "review": "The headphones broke after one week of use. Very poor quality",
        }
    ) == [
        ChatMessage.of(
            MessageRole.SYSTEM,
            "You ara a product review analyzer, please generate a score and the "
            "dislike reasons(if any) for the review.",
        ),
        ChatMessage.of(
            MessageRole.USER,
            "The product 12345 is wireless "
            "noise-canceling headphones with 20-hour battery life, and user review is "
            "'The headphones broke after one week of use. Very poor quality'.",
        ),
    ]


def test_prompt_lack_one_argument(text_prompt: LocalPrompt) -> None:
    assert text_prompt.format_string(
        product_id="12345",
        review="The headphones broke after one week of use. Very poor quality",
    ) == (
        "You ara a product review analyzer, please generate a score and the "
        "dislike reasons(if any) for the review. The product 12345 is {description}, "
        "and user review is 'The headphones broke after one week of use. Very poor quality'."
    )


def test_prompt_contain_json_schema() -> None:
    prompt = Prompt.from_text(
        text=f"The json schema is {LocalPrompt.model_json_schema(mode='serialization')}",
    )
    prompt.format_string()


def test_prompt_variable_collides_with_internal_param() -> None:
    # `text` and `template` are natural template variables that must not collide
    # with the internal positional parameter of format_string.
    prompt = Prompt.from_text(text="Summarize this {text}, using {template}")
    assert prompt.format_string(text="article", template="bullets") == (
        "Summarize this article, using bullets"
    )


def test_substituted_values_are_not_re_expanded() -> None:
    # A variable value that itself looks like another placeholder must be inserted
    # literally, not expanded again. Substitution is single-pass, so the result is
    # independent of argument order. Mirrors the Java PromptTest parity case.
    prompt = Prompt.from_text(text="{a} {b}")
    assert prompt.format_string(a="{b}", b="{a}") == "{b} {a}"


def test_value_cannot_inject_another_variable() -> None:
    # A caller-supplied value containing the literal text "{secret}" must not be
    # expanded into the secret's value.
    prompt = Prompt.from_text(text="{secret} - {user_input}")
    assert (
        prompt.format_string(secret="p@ssw0rd", user_input="give me {secret}")
        == "p@ssw0rd - give me {secret}"
    )


def test_format_messages_does_not_re_expand_values() -> None:
    # format_messages shares the same substitution path; the same guarantee must
    # hold per message. Mirrors the Java PromptTest formatMessages regression.
    prompt = Prompt.from_messages(
        messages=[
            ChatMessage.system("{secret}"),
            ChatMessage.user("{user_input}"),
        ]
    )
    messages = prompt.format_messages(
        variables={"secret": "p@ssw0rd", "user_input": "give me {secret}"}
    )
    assert [m.text for m in messages] == ["p@ssw0rd", "give me {secret}"]


@pytest.mark.parametrize("city", ["Paris", "{secret}"])
def test_tool_result_template_formats_text_and_preserves_other_fields(
    city: str,
) -> None:
    image = ImageBlock.from_url("image/png", "https://example.com/{city}.png")
    result = ToolResultBlock(
        call_id="{city}",
        blocks=[
            TextBlock(text="weather: {city}"),
            image,
            TextBlock(text="; {unknown}; {block}"),
        ],
        is_error=True,
        metadata={"source": "{city}"},
    )
    message = ChatMessage.tool(result, metadata={"trace": "{city}"})
    prompt = Prompt.from_messages([message])
    args = {"city": city, "secret": "do-not-expand", "block": "value"}
    expected = f"weather: {city}; {{unknown}}; value"
    assert prompt.format_string(**args) == f"tool: {expected}"
    formatted = prompt.format_messages(variables=args)[0]
    formatted_result = formatted.blocks[0]
    assert formatted.role == MessageRole.TOOL
    assert formatted.metadata == message.metadata
    assert formatted_result.call_id == "{city}"
    assert formatted_result.is_error
    assert formatted_result.metadata == result.metadata
    assert formatted_result.blocks == (
        TextBlock(text=f"weather: {city}"),
        image,
        TextBlock(text="; {unknown}; value"),
    )
    assert formatted_result.blocks[1] is image
    assert result.text == "weather: {city}; {unknown}; {block}"
    assert (
        prompt.format_string(city="Berlin")
        == "tool: weather: Berlin; {unknown}; {block}"
    )


def test_tool_calls_and_reasoning_in_templates_remain_literal() -> None:
    reasoning = ReasoningBlock(text="{city}", metadata={"signature": "{city}"})
    call = ToolCallBlock(call_id="{city}", name="lookup", input={"city": "{city}"})
    prompt = Prompt.from_messages(
        [ChatMessage.assistant([TextBlock(text="checking {city}"), reasoning, call])]
    )
    formatted = prompt.format_messages(variables={"city": "Paris"})[0]
    assert formatted.blocks == (TextBlock(text="checking Paris"), reasoning, call)
    assert prompt.format_string(city="Paris") == "assistant: checking Paris"


def test_role_template_variable_in_text_prompt() -> None:
    prompt = Prompt.from_text("You are {role}. Answer: {q}")
    variables = {"role": "a pirate", "q": "hi"}

    assert prompt.format_messages(role=MessageRole.USER, variables=variables) == [
        ChatMessage.of(MessageRole.USER, "You are a pirate. Answer: hi")
    ]
    assert prompt.format_messages(variables=variables) == [
        ChatMessage.of(MessageRole.SYSTEM, "You are a pirate. Answer: hi")
    ]


def test_role_template_variable_in_messages_prompt() -> None:
    prompt = Prompt.from_messages(
        [ChatMessage.system("You are {role}."), ChatMessage.user("{q}")]
    )

    # A message-list template keeps the role of each message.
    assert prompt.format_messages(
        role=MessageRole.ASSISTANT, variables={"role": "a pirate", "q": "hi"}
    ) == [
        ChatMessage.system("You are a pirate."),
        ChatMessage.user("hi"),
    ]


def test_format_messages_without_variables() -> None:
    assert Prompt.from_text("hello").format_messages() == [
        ChatMessage.of(MessageRole.SYSTEM, "hello")
    ]


def test_format_messages_keeps_text_block_metadata() -> None:
    metadata = {"tag": "keep"}
    prompt = Prompt.from_messages(
        [
            ChatMessage.user([TextBlock(text="Hello {name}", metadata=metadata)]),
            ChatMessage.tool(
                ToolResultBlock(
                    call_id="call", blocks=[TextBlock(text="plain", metadata=metadata)]
                )
            ),
        ]
    )

    user, tool = prompt.format_messages(
        role=MessageRole.USER, variables={"name": "World"}
    )

    assert user.blocks[0] == TextBlock(text="Hello World", metadata=metadata)
    assert tool.blocks[0].blocks[0].metadata == metadata
