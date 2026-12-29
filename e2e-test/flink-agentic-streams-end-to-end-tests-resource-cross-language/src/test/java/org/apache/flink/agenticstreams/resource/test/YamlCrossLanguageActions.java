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

package org.apache.flink.agenticstreams.resource.test;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;

import java.util.Collections;

/** Java actions loaded by the Python YAML cross-language test. */
public final class YamlCrossLanguageActions {

    private YamlCrossLanguageActions() {}

    public static void processInput(Event event, RunnerContext ctx) throws Exception {
        String text = (String) InputEvent.fromEvent(event).getInput();
        String lower = text.toLowerCase();
        String model =
                (lower.contains("calculate") || lower.contains("bmi"))
                        ? "math_chat_model"
                        : "creative_chat_model";
        ctx.sendEvent(
                new ChatRequestEvent(
                        model, Collections.singletonList(new ChatMessage(MessageRole.USER, text))));
    }

    public static void processChatResponse(Event event, RunnerContext ctx) {
        ChatResponseEvent chatResponse = ChatResponseEvent.fromEvent(event);
        ChatResult response = chatResponse.getResponse();
        if (response == null || response.getText() == null) {
            return;
        }
        ctx.sendEvent(new OutputEvent(response.getText()));
    }
}
