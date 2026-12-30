/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.flink.agenticstreams.api.prompt;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.annotation.OptBoolean;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.chat.messages.ToolResultBlock;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.resource.SerializableResource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Abstract base class for prompts.
 *
 * <p>This is the base class for all prompt implementations in Flink Agents. Subclasses must
 * implement the formatting methods to generate text or messages from templates.
 *
 * <p>Common implementations:
 *
 * <ul>
 *   <li>Template-based prompts with placeholders (via {@link #fromText} or {@link #fromMessages})
 *   <li>{@link org.apache.flink.agenticstreams.integrations.mcp.MCPPrompt} - Dynamic prompts from
 *       MCP servers
 * </ul>
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * // String template
 * Prompt prompt = Prompt.fromText("Hello {name}!");
 * String result = prompt.formatString(Map.of("name", "World"));
 * // result: "Hello World!"
 *
 * // Message template
 * List<ChatMessage> messages = List.of(
 *     new ChatMessage(MessageRole.SYSTEM, "You are {role}"),
 *     new ChatMessage(MessageRole.USER, "Help me with {task}")
 * );
 * Prompt prompt2 = Prompt.fromMessages(messages);
 * List<ChatMessage> result2 = prompt2.formatMessages(
 *     MessageRole.SYSTEM,
 *     Map.of("role", "an assistant", "task", "coding")
 * );
 * }</pre>
 *
 * @see org.apache.flink.agenticstreams.integrations.mcp.MCPPrompt
 */
@Stable(since = ApiVersions.V1_0_0)
@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.PROPERTY, property = "@class")
@JsonSubTypes({@JsonSubTypes.Type(value = Prompt.LocalPrompt.class, name = "LocalPrompt")})
public abstract class Prompt extends SerializableResource {

    /**
     * Create a prompt from a text string template.
     *
     * @param text The text template with placeholders like {variable}
     * @return A Prompt instance
     */
    public static Prompt fromText(String text) {
        return new LocalPrompt(text);
    }

    /**
     * Create a prompt from a sequence of chat messages.
     *
     * @param messages The list of chat messages forming the prompt template
     * @return A Prompt instance
     */
    public static Prompt fromMessages(List<ChatMessage> messages) {
        return new LocalPrompt(messages);
    }

    /**
     * Generate a text string from the prompt template with additional arguments.
     *
     * @param kwargs Key-value pairs to substitute in the template
     * @return The formatted prompt as a string
     */
    public abstract String formatString(Map<String, String> kwargs);

    /**
     * Generate a list of ChatMessage from the prompt template with additional arguments.
     *
     * @param defaultRole The default message role (usually SYSTEM)
     * @param kwargs Key-value pairs to substitute in the template
     * @return List of formatted chat messages
     */
    public abstract List<ChatMessage> formatMessages(
            MessageRole defaultRole, Map<String, String> kwargs);

    /**
     * Generate a list of ChatMessage from the prompt template, building a text template as a {@link
     * MessageRole#SYSTEM} message. A message-list template keeps the role of each message. This is
     * the role Python's {@code format_messages} uses when none is given.
     *
     * @param variables Key-value pairs to substitute in the template
     * @return List of formatted chat messages
     */
    public List<ChatMessage> formatMessages(Map<String, String> variables) {
        return formatMessages(MessageRole.SYSTEM, variables);
    }

    @Override
    public ResourceType getResourceType() {
        return ResourceType.PROMPT;
    }

    /**
     * Local prompt implementation for language models.
     *
     * <p>This prompt implementation uses a local template that can be either a string or a sequence
     * of ChatMessage objects. The template supports placeholder substitution using {variable}
     * syntax.
     *
     * <p>While this class is public, users should prefer using {@link Prompt#fromText(String)} or
     * {@link Prompt#fromMessages(List)} factory methods to create prompt instances instead of
     * directly instantiating this class.
     */
    // Python plans identify the concrete class on the provider and omit @class on the prompt.
    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, requireTypeIdForSubtypes = OptBoolean.FALSE)
    public static class LocalPrompt extends Prompt {
        private static final String FIELD_TEMPLATE = "template";

        @JsonProperty(FIELD_TEMPLATE)
        private final transient PromptTemplate template;

        @JsonCreator
        private LocalPrompt(@JsonProperty(FIELD_TEMPLATE) PromptTemplate promptTemplate) {
            this.template = Objects.requireNonNull(promptTemplate, "template cannot be null");
        }

        public LocalPrompt(String template) {
            this.template = PromptTemplate.fromString(template);
        }

        public LocalPrompt(List<ChatMessage> template) {
            this.template = PromptTemplate.fromMessages(template);
        }

        @Override
        public String formatString(Map<String, String> kwargs) {
            return template.match(
                    // Handle string template
                    content -> format(content, kwargs),
                    // Handle messages template
                    messages -> {
                        List<String> formattedMessages = new ArrayList<>();
                        for (ChatMessage message : messages) {
                            String text =
                                    message.getRole() == MessageRole.TOOL
                                            ? ((ToolResultBlock) message.getBlocks().get(0))
                                                    .getText()
                                            : message.getText();
                            String formattedContent = format(text, kwargs);
                            String formatted =
                                    message.getRole().getValue() + ": " + formattedContent;
                            formattedMessages.add(formatted);
                        }
                        return String.join("\n", formattedMessages);
                    });
        }

        @Override
        public List<ChatMessage> formatMessages(
                MessageRole defaultRole, Map<String, String> kwargs) {
            return template.match(
                    // Handle string template
                    content ->
                            new ArrayList<>(
                                    Collections.singletonList(
                                            new ChatMessage(defaultRole, format(content, kwargs)))),
                    // Handle messages template
                    messages ->
                            messages.stream()
                                    .map(
                                            message ->
                                                    message.withBlocks(
                                                            formatBlocks(
                                                                    message.getBlocks(), kwargs)))
                                    .collect(Collectors.toList()));
        }

        /** Formats template text, including tool result text, without changing other content. */
        private List<ContentBlock> formatBlocks(
                List<ContentBlock> blocks, Map<String, String> kwargs) {
            List<ContentBlock> formatted = new ArrayList<>(blocks.size());
            for (ContentBlock block : blocks) {
                if (block instanceof DataContentBlock) {
                    formatted.add(formatDataBlock((DataContentBlock) block, kwargs));
                } else if (block instanceof ToolResultBlock) {
                    ToolResultBlock result = (ToolResultBlock) block;
                    List<DataContentBlock> resultBlocks =
                            result.getBlocks().stream()
                                    .map(data -> formatDataBlock(data, kwargs))
                                    .collect(Collectors.toList());
                    formatted.add(
                            new ToolResultBlock(
                                    result.getCallId(),
                                    resultBlocks,
                                    result.isError(),
                                    result.getMetadata()));
                } else {
                    formatted.add(block);
                }
            }
            return formatted;
        }

        private DataContentBlock formatDataBlock(
                DataContentBlock block, Map<String, String> kwargs) {
            if (!(block instanceof TextBlock)) {
                return block;
            }
            TextBlock text = (TextBlock) block;
            return new TextBlock(format(text.getText(), kwargs), text.getMetadata());
        }

        @Override
        public boolean equals(Object o) {
            if (o == null || getClass() != o.getClass()) return false;
            LocalPrompt that = (LocalPrompt) o;
            return Objects.equals(template, that.template);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(template);
        }

        @Override
        public String toString() {
            return "LocalPrompt{" + "template=" + template + '}';
        }

        /** Matches a {placeholder}; the key may not itself contain braces. */
        private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]+)\\}");

        /**
         * Format a template string with keyword arguments.
         *
         * <p>The template is scanned once and each {@code {key}} placeholder is replaced with its
         * value (or left untouched if the key is absent). Substitution is single-pass: text
         * introduced by a substituted value is never itself re-interpreted as a placeholder. This
         * keeps the result independent of the {@code kwargs} iteration order and prevents a
         * caller-supplied value from expanding into another variable's value. It mirrors the Python
         * {@code SafeFormatter}.
         */
        private static String format(String template, Map<String, String> kwargs) {
            if (template == null) {
                return "";
            }

            Matcher matcher = PLACEHOLDER.matcher(template);
            StringBuilder result = new StringBuilder();
            while (matcher.find()) {
                String key = matcher.group(1);
                String replacement;
                if (kwargs.containsKey(key)) {
                    String value = kwargs.get(key);
                    replacement = value != null ? value : "";
                } else {
                    // Unknown placeholder: leave it as-is.
                    replacement = matcher.group(0);
                }
                matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
            }
            matcher.appendTail(result);
            return result.toString();
        }

        private abstract static class PromptTemplate {
            // The JSON shape selects the template type in both Java and Python plans.
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            public static PromptTemplate fromString(String content) {
                return new StringTemplate(content);
            }

            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            private static PromptTemplate fromMessageMaps(List<Map<String, Object>> items) {
                List<ChatMessage> messages = new ArrayList<>(items.size());
                for (Map<String, Object> item : items) {
                    Objects.requireNonNull(item, "Template message cannot be null");
                    messages.add(ChatMessage.fromMap(item));
                }
                return fromMessages(messages);
            }

            public static PromptTemplate fromMessages(List<ChatMessage> messages) {
                return new MessagesTemplate(messages);
            }

            /**
             * Pattern matching method for type-safe operations. This replaces instanceof checks and
             * casting.
             */
            public abstract <T> T match(
                    Function<String, T> onString, Function<List<ChatMessage>, T> onMessages);
        }

        /** String template implementation. */
        private static class StringTemplate extends PromptTemplate {
            @JsonValue private final String content;

            StringTemplate(String content) {
                this.content = Objects.requireNonNull(content, "content cannot be null");
            }

            @Override
            public <T> T match(
                    Function<String, T> onString, Function<List<ChatMessage>, T> onMessages) {
                return onString.apply(content);
            }

            @Override
            public String toString() {
                return "StringTemplate{content='" + content + "'}";
            }

            @Override
            public boolean equals(Object o) {
                if (o == null || getClass() != o.getClass()) return false;
                StringTemplate that = (StringTemplate) o;
                return Objects.equals(content, that.content);
            }

            @Override
            public int hashCode() {
                return Objects.hashCode(content);
            }
        }

        /** Messages template implementation. */
        private static class MessagesTemplate extends PromptTemplate {
            @JsonValue private final List<ChatMessage> messages;

            MessagesTemplate(List<ChatMessage> messages) {
                Objects.requireNonNull(messages, "messages cannot be null");
                if (messages.isEmpty()) {
                    throw new IllegalArgumentException("Messages cannot be empty");
                }
                this.messages = new ArrayList<>(messages);
            }

            @Override
            public <T> T match(
                    Function<String, T> onString, Function<List<ChatMessage>, T> onMessages) {
                return onMessages.apply(new ArrayList<>(messages));
            }

            @Override
            public String toString() {
                return "MessagesTemplate{messages=" + messages.size() + " items}";
            }

            @Override
            public boolean equals(Object o) {
                if (o == null || getClass() != o.getClass()) return false;
                MessagesTemplate that = (MessagesTemplate) o;
                return Objects.equals(messages, that.messages);
            }

            @Override
            public int hashCode() {
                return Objects.hashCode(messages);
            }
        }
    }
}
