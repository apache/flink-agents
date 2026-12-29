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

package org.apache.flink.agenticstreams.integration.test.yaml;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.annotation.Tool;
import org.apache.flink.agenticstreams.api.annotation.ToolParam;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;

import java.io.Serializable;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Functions and POJOs referenced by the e2e YAML fixtures under {@code src/test/resources/yaml/}.
 * Each {@code function:} entry in the YAML points its dotted path at one of the static methods
 * below.
 */
public final class YamlChatActions {

    private YamlChatActions() {}

    /** Input record: a question routed to a chat model. */
    public static final class YamlChatInput implements Serializable {
        public int id;
        public String text;

        public YamlChatInput() {}

        public YamlChatInput(int id, String text) {
            this.id = id;
            this.text = text;
        }
    }

    /** Output record: the chat model's textual answer, tagged with the original input id. */
    public static final class YamlChatOutput implements Serializable {
        public int id;
        public String answer;

        public YamlChatOutput() {}

        public YamlChatOutput(int id, String answer) {
            this.id = id;
            this.answer = answer;
        }
    }

    static final Set<String> STOCK_LOOKUPS = ConcurrentHashMap.newKeySet();

    @Tool(description = "Look up the current stock quantity for a product SKU.")
    public static int getStock(@ToolParam(name = "sku") String sku) {
        STOCK_LOOKUPS.add(sku);
        return "AX-104".equals(sku) ? 137 : 0;
    }

    /**
     * Query an order in the injected tenant. Referenced by the YAML parameter-injection fixture;
     * the {@code tenant_id} parameter is declared as injected in YAML, not on this method.
     */
    @Tool(description = "Query order in the current tenant")
    public static String queryOrder(
            @ToolParam(name = "order_id", description = "The order id") String orderId,
            @ToolParam(name = "tenant_id", description = "The tenant id") String tenantId) {
        return "yaml-checked:" + tenantId + ":" + orderId;
    }

    public static void processInput(Event event, RunnerContext ctx) throws Exception {
        YamlChatInput data = (YamlChatInput) InputEvent.fromEvent(event).getInput();
        String model = data.text.contains("SKU") ? "inventory_chat_model" : "plain_chat_model";
        request(ctx, data.id, model, data.text);
    }

    public static void chatRequest(Event event, RunnerContext ctx) throws Exception {
        YamlChatInput data = (YamlChatInput) InputEvent.fromEvent(event).getInput();
        request(ctx, data.id, "chat_model", data.text);
    }

    public static void formatRequest(Event event, RunnerContext ctx) throws Exception {
        YamlChatOutput data = (YamlChatOutput) InputEvent.fromEvent(event).getInput();
        request(
                ctx,
                data.id,
                "chat_model",
                "Prefix the order number "
                        + data.answer
                        + " with ORD-. Reply with the prefixed number only.");
    }

    private static void request(RunnerContext ctx, int id, String model, String text)
            throws Exception {
        ctx.getShortTermMemory().set("input_id", id);
        ctx.sendEvent(
                new ChatRequestEvent(model, List.of(new ChatMessage(MessageRole.USER, text))));
    }

    /** Emit the model's text response, tagged with the original input id. */
    public static void processChatResponse(Event event, RunnerContext ctx) throws Exception {
        ChatResponseEvent chatResponse = ChatResponseEvent.fromEvent(event);
        ChatResult response = chatResponse.getResponse();
        if (response == null || response.getText() == null) {
            return;
        }
        Integer inputId = (Integer) ctx.getShortTermMemory().get("input_id").getValue();
        ctx.sendEvent(new OutputEvent(new YamlChatOutput(inputId, response.getText())));
    }
}
