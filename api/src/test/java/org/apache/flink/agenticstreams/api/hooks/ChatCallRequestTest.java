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

package org.apache.flink.agenticstreams.api.hooks;

import org.apache.flink.agenticstreams.api.agents.OutputSchema;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChatCallRequestTest {
    @Test
    void replacingArgumentsPreservesTheOriginalCollections() {
        List<String> tools = new ArrayList<>(List.of("search"));
        ChatCallArguments original =
                ChatCallArguments.builder(List.of(ChatMessage.user("question")))
                        .setToolNames(tools)
                        .setModelParam("temperature", null)
                        .build();
        tools.clear();
        ChatCallArguments updated =
                original.toBuilder()
                        .setModelName("fast")
                        .setMessages(List.of(ChatMessage.user("updated")))
                        .setToolNames(List.of())
                        .build();

        assertThat(original.getMessages()).containsExactly(ChatMessage.user("question"));
        assertThat(original.getToolNames()).containsExactly("search");
        assertThat(original.getModelName()).isNull();
        assertThat(updated.getMessages()).containsExactly(ChatMessage.user("updated"));
        assertThat(updated.getToolNames()).isEmpty();
        assertThat(updated.getModelName()).isEqualTo("fast");
        assertThat(updated.getModelParams()).containsEntry("temperature", null);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "model",
                "messages",
                "tools",
                "prompt_args",
                "output_schema",
                "schema_instruction"
            })
    void rejectsReservedModelParams(String name) {
        assertThatThrownBy(
                        () ->
                                ChatCallArguments.builder(List.of())
                                        .setModelParam(name, null)
                                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(name);
    }

    @Test
    void distinguishesDisabledToolsFromAnEmptySelection() {
        ChatCallArguments empty = ChatCallArguments.builder(List.of()).build();
        ChatCallArguments selected = empty.toBuilder().setToolNames(List.of("search")).build();
        assertThat(ChatCallRequest.of("setup", empty, null, true).areToolsAllowed()).isTrue();
        assertThat(ChatCallRequest.of("setup", selected, null, true).getArguments().getToolNames())
                .containsExactly("search");

        ChatCallRequest request = ChatCallRequest.of("setup", empty, null, false);
        assertThat(request.areToolsAllowed()).isFalse();
        assertThat(request.getSetupName()).isEqualTo("setup");
        assertThatThrownBy(() -> ChatCallRequest.of("setup", selected, null, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("disabled");
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "search"})
    void rejectsBlankOrDuplicateToolNames(String second) {
        assertThatThrownBy(
                        () ->
                                ChatCallArguments.builder(List.of())
                                        .setToolNames(List.of("search", second))
                                        .build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void isolatesRowSchemaFromChangesByTheCallerAndTheHook() {
        RowTypeInfo row =
                new RowTypeInfo(new TypeInformation<?>[] {Types.STRING}, new String[] {"value"});
        ChatCallArguments args = ChatCallArguments.builder(List.of()).build();
        ChatCallRequest request = ChatCallRequest.of("setup", args, new OutputSchema(row), true);
        row.getFieldNames()[0] = "caller";
        ((OutputSchema) request.getOutputSchema()).getSchema().getFieldNames()[0] = "hook";
        assertThat(((OutputSchema) request.getOutputSchema()).getSchema().getFieldNames())
                .containsExactly("value");
        assertThat(ChatCallRequest.of("setup", args, String.class, true).getOutputSchema())
                .isSameAs(String.class);
    }
}
