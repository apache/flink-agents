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

package org.apache.flink.agents.api.chat.model.routing;

import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.tools.Tool;
import org.apache.flink.agents.api.tools.ToolMetadata;
import org.apache.flink.agents.api.tools.ToolParameters;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.tools.ToolType;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.java.typeutils.runtime.kryo.KryoSerializer;
import org.apache.flink.core.memory.DataInputDeserializer;
import org.apache.flink.core.memory.DataOutputSerializer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Routing values carried by an event must stay readable after a Flink state round trip. */
class RoutingStateTest {
    private static final UUID REQUEST_ID = UUID.randomUUID();
    private static final ChatResult RESPONSE = new ChatResult(ChatMessage.assistant("done"));

    @Test
    void emptyDecisionMetadataSurvivesKryo() throws Exception {
        for (RoutingDecision decision :
                List.of(
                        RoutingDecision.of("fast"),
                        RoutingDecision.abstain(),
                        new RoutingDecision("fast", false, null, null, null, null))) {
            RoutingDecision restored = roundTrip(decision);
            assertThat(restored.getSelectedModel()).isEqualTo(decision.getSelectedModel());
            assertThat(restored.isAbstain()).isEqualTo(decision.isAbstain());
            assertThat(restored.getMetadata()).isEmpty();
            assertThrows(
                    UnsupportedOperationException.class, () -> restored.getMetadata().put("x", 1));
        }
    }

    @Test
    void decisionMetadataKeepsItsOrder() throws Exception {
        RoutingDecision decision =
                RoutingDecision.builder("fast")
                        .metadata("zone", "west")
                        .metadata("tier", 2)
                        .build()
                        .withDecisionMs(1.5);
        RoutingDecision restored = roundTrip(decision);
        assertThat(restored.getDecisionMs()).isEqualTo(1.5);
        assertThat(restored.getMetadata()).containsExactly(entry("zone", "west"), entry("tier", 2));
        assertThrows(UnsupportedOperationException.class, restored.getMetadata()::clear);
    }

    @Test
    void routingContextSurvivesKryo() throws Exception {
        var fast = new RoutingCandidate("fast");
        var large = new RoutingCandidate("large");
        var candidates = new ArrayList<>(List.of(fast, large));
        var args = promptArgs();
        RoutingContext context =
                new RoutingContext(
                        REQUEST_ID,
                        "router",
                        List.of(ChatMessage.user("first"), ChatMessage.user("last")),
                        args,
                        candidates,
                        "fast");
        args.clear();
        candidates.clear();

        RoutingContext restored = roundTrip(context);
        assertThat(restored.getMessages())
                .extracting(ChatMessage::getText)
                .containsExactly("first", "last");
        assertThat(restored.firstUserMessage()).isEqualTo("first");
        assertThat(restored.lastUserMessage()).isEqualTo("last");
        assertThat(restored.getCandidates()).containsExactly(fast, large);
        assertThat(restored.getPromptArgs())
                .containsExactly(entry("zone", "west"), entry("tier", 2));
        assertThat(restored.getDefaultModel()).contains("fast");
        assertThrows(UnsupportedOperationException.class, restored.getMessages()::clear);
        assertThrows(UnsupportedOperationException.class, restored.getCandidates()::clear);
        assertThrows(UnsupportedOperationException.class, restored.getPromptArgs()::clear);
    }

    @Test
    void qualityContextSurvivesKryo() throws Exception {
        var args = promptArgs();
        List<Tool> tools = new ArrayList<>(List.of(new LookupTool()));
        QualityContext context =
                quality(List.of("fast", "large"), List.of(ChatMessage.user("hello")), args, tools);
        args.clear();
        tools.clear();

        QualityContext restored = roundTrip(context);
        assertThat(restored.getTiers()).containsExactly("fast", "large");
        assertThat(restored.getMessages())
                .extracting(ChatMessage::getText)
                .containsExactly("hello");
        assertThat(restored.lastUserMessage()).isEqualTo("hello");
        assertThat(restored.getResponse().getText()).isEqualTo("done");
        assertThat(restored.getPromptArgs())
                .containsExactly(entry("zone", "west"), entry("tier", 2));
        assertThat(restored.getTools()).extracting(Tool::getName).containsExactly("lookup");
        assertThrows(UnsupportedOperationException.class, restored.getTiers()::clear);
        assertThrows(UnsupportedOperationException.class, restored.getMessages()::clear);
        assertThrows(UnsupportedOperationException.class, restored.getPromptArgs()::clear);
        assertThrows(UnsupportedOperationException.class, restored.getTools()::clear);
    }

    @Test
    void emptyAndOmittedCollectionsStayReadable() throws Exception {
        for (RoutingContext context :
                List.of(
                        new RoutingContext(REQUEST_ID, "router", null, null, null),
                        new RoutingContext(REQUEST_ID, "router", List.of(), Map.of(), List.of()))) {
            RoutingContext restored = roundTrip(context);
            assertThat(restored.getMessages()).isEmpty();
            assertThat(restored.getPromptArgs()).isEmpty();
            assertThat(restored.getCandidates()).isEmpty();
        }
        for (QualityContext context :
                List.of(
                        quality(List.of(), List.of(), null, null),
                        quality(List.of(), List.of(), Map.of(), List.of()))) {
            QualityContext restored = roundTrip(context);
            assertThat(restored.getTiers()).isEmpty();
            assertThat(restored.getMessages()).isEmpty();
            assertThat(restored.getPromptArgs()).isEmpty();
            assertThat(restored.getTools()).isEmpty();
        }
    }

    @Test
    void nullMessagesAndTiersAreStillRejected() {
        assertThrows(NullPointerException.class, () -> quality(null, List.of(), null, null));
        assertThrows(NullPointerException.class, () -> quality(List.of(), null, null, null));
        List<ChatMessage> messages = Collections.singletonList(null);
        assertThrows(
                NullPointerException.class,
                () -> new RoutingContext(REQUEST_ID, "router", messages, null, null));
        assertThrows(NullPointerException.class, () -> quality(List.of(), messages, null, null));
        assertThrows(
                NullPointerException.class,
                () -> quality(Collections.singletonList(null), List.of(), null, null));
    }

    private static Map<String, Object> promptArgs() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("zone", "west");
        args.put("tier", 2);
        return args;
    }

    private static QualityContext quality(
            List<String> tiers,
            List<ChatMessage> messages,
            Map<String, Object> args,
            List<Tool> tools) {
        return new QualityContext(
                REQUEST_ID, "router", "fast", 0, tiers, messages, args, RESPONSE, tools);
    }

    @SuppressWarnings("unchecked")
    private static <T> T roundTrip(T value) throws Exception {
        KryoSerializer<Event> serializer =
                new KryoSerializer<>(Event.class, new ExecutionConfig().getSerializerConfig());
        DataOutputSerializer output = new DataOutputSerializer(128);
        serializer.serialize(new OutputEvent(value), output);
        OutputEvent event =
                (OutputEvent)
                        serializer.deserialize(new DataInputDeserializer(output.getCopyOfBuffer()));
        return (T) event.getOutput();
    }

    private static final class LookupTool extends Tool {
        private LookupTool() {
            super(new ToolMetadata("lookup", "Look up a record", "{}"));
        }

        @Override
        public ToolType getToolType() {
            return ToolType.FUNCTION;
        }

        @Override
        public ToolResponse call(ToolParameters parameters) {
            throw new UnsupportedOperationException();
        }
    }
}
