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

package org.apache.flink.agenticstreams.examples.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.annotation.ChatModelSetup;
import org.apache.flink.agenticstreams.api.annotation.Prompt;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.chat.messages.MessageRole;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.event.ChatResponseEvent;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.examples.agents.CustomTypesAndResources.ProductReviewSummary;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agenticstreams.examples.agents.CustomTypesAndResources.PRODUCT_SUGGESTION_PROMPT;

/**
 * An agent that uses a large language model (LLM) to generate actionable product improvement
 * suggestions from aggregated product review data.
 *
 * <p>This agent receives a summary of product reviews, including a rating distribution and a list
 * of user dissatisfaction reasons, and produces concrete suggestions for product enhancement. It
 * handles prompt construction, LLM interaction, and output parsing.
 */
public class ProductSuggestionAgent extends Agent {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ID = "id";
    private static final String SCORE_HIST = "score_hist";

    @ChatModelSetup
    public static ResourceDescriptor generateSuggestionModel() {
        return ResourceDescriptor.Builder.newBuilder(ResourceName.ChatModel.OLLAMA_SETUP)
                .addInitialArgument("connection", "ollamaChatModelConnection")
                .addInitialArgument("model", "qwen3:8b")
                .addInitialArgument("extract_reasoning", true)
                .addInitialArgument("prompt", "productSuggestionPrompt")
                .build();
    }

    @Prompt
    public static org.apache.flink.agenticstreams.api.prompt.Prompt productSuggestionPrompt() {
        return PRODUCT_SUGGESTION_PROMPT;
    }

    /** Process input event. */
    @Action(EventType.InputEvent)
    public static void processInput(Event event, RunnerContext ctx) throws Exception {
        InputEvent inputEvent = (InputEvent) event;
        ProductReviewSummary summary = (ProductReviewSummary) inputEvent.getInput();

        ctx.getShortTermMemory().set(ID, summary.getId());
        ctx.getShortTermMemory().set(SCORE_HIST, summary.getScoreHist());

        String content =
                MAPPER.writeValueAsString(
                        Map.of(
                                "id", summary.getId(),
                                "score_histogram", summary.getScoreHist(),
                                "unsatisfied_reasons", summary.getUnsatisfiedReasons()));

        ChatMessage msg = new ChatMessage(MessageRole.USER, "");

        ctx.sendEvent(
                new ChatRequestEvent("generateSuggestionModel", List.of(msg))
                        .withPromptArgs(Map.of("input", content)));
    }

    /** Process chat response event. */
    @Action(EventType.ChatResponseEvent)
    public static void processChatResponse(Event event, RunnerContext ctx) throws Exception {
        ChatResponseEvent chatResponse = (ChatResponseEvent) event;
        // Fail fast on a malformed LLM response: a parse error here propagates and fails the
        // agent, so a dropped input is surfaced instead of silently lost. In production, choose
        // the handling that fits your pipeline: raise to fail the input (as below), emit an
        // OutputEvent carrying an error sentinel, or send a custom error event so downstream
        // operators can detect the failure.
        JsonNode jsonNode = MAPPER.readTree(chatResponse.getResponse().getText());
        JsonNode suggestionsNode = jsonNode.findValue("suggestion_list");
        List<String> suggestions = new ArrayList<>();
        if (suggestionsNode.isArray()) {
            for (JsonNode node : suggestionsNode) {
                suggestions.add(node.asText());
            }
        }

        ctx.sendEvent(
                new OutputEvent(
                        new CustomTypesAndResources.ProductSuggestion(
                                ctx.getShortTermMemory().get(ID).getValue().toString(),
                                (List<String>) ctx.getShortTermMemory().get(SCORE_HIST).getValue(),
                                suggestions)));
    }
}
