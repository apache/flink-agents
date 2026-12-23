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

package org.apache.flink.agents.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agents.api.chat.messages.AudioBlock;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.DocumentBlock;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.VideoBlock;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.MemoryRef;
import org.apache.flink.agents.api.decision.DecisionRequest;
import org.apache.flink.agents.api.decision.DecisionResult;
import org.apache.flink.agents.api.event.AgentRunBeginEvent;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.event.ContextRetrievalRequestEvent;
import org.apache.flink.agents.api.event.ContextRetrievalResponseEvent;
import org.apache.flink.agents.api.event.DecisionRequestEvent;
import org.apache.flink.agents.api.event.DecisionResponseEvent;
import org.apache.flink.agents.api.event.MemoryEvent;
import org.apache.flink.agents.api.event.ModelRoutingEvent;
import org.apache.flink.agents.api.event.ShortTermWriteEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.vectorstores.Document;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Cross-language event SerDe snapshot tests. */
class CrossLanguageEventSnapshotTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final UUID FIXED_EVENT_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID FIXED_REQUEST_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID FIXED_CHAT_REQUEST_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final String FIXED_TOOL_CALL_ID = "call_aaaa";
    private static final String FIXED_TOOL_CALL_ID_NUMERIC = "call_bbbb";
    private static final String FIXED_TOOL_CALL_ID_BOOL = "call_cccc";
    private static final String FIXED_TOOL_CALL_ID_FAILED = "call_dddd";
    private static final String FIXED_TOOL_FAILURE_TEXT = "Tool `get_weather` execute failed.";
    private static final String FIXED_TOOL_ERROR = "ValueError: boom";
    private static final String MEMORY_REF_ATTACHMENT_EVENT_TYPE = "_memory_ref_attachment_event";
    private static final String GENERIC_EVENT_TYPE = "_my_custom_event";

    private static Path snapshotDir;

    @BeforeAll
    static void resolveSnapshotDir() {
        Path repoRoot = Paths.get(System.getProperty("user.dir")).getParent();
        snapshotDir = repoRoot.resolve("e2e-test/cross-language-event-snapshots");
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    private static boolean regenerateRequested() {
        return Boolean.parseBoolean(System.getProperty("regenerate.snapshots", "false"));
    }

    private static void writeJavaSnapshot(String fileName, Event event) throws Exception {
        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(event);
        Path target = snapshotDir.resolve("java/" + fileName);
        Files.createDirectories(target.getParent());
        Files.writeString(target, json + "\n");
    }

    private static void assertJavaSnapshotStable(String fileName, Event event) throws Exception {
        String actualJson = MAPPER.writeValueAsString(event);
        JsonNode actual = MAPPER.readTree(actualJson);

        Path committed = snapshotDir.resolve("java/" + fileName);
        assertTrue(
                Files.exists(committed),
                "Java snapshot "
                        + fileName
                        + " missing from "
                        + committed
                        + ". If you added a new event, regenerate with -Dregenerate.snapshots=true and commit alongside the test.");
        JsonNode expected = MAPPER.readTree(Files.readString(committed));

        assertEquals(
                expected,
                actual,
                "Java serialization of "
                        + fileName
                        + " drifted from committed snapshot; if intentional, regenerate.");
    }

    private static Event readPythonSnapshot(String fileName) throws Exception {
        Path pythonSnapshot = snapshotDir.resolve("python/" + fileName);
        assertTrue(
                Files.exists(pythonSnapshot),
                "Python snapshot "
                        + fileName
                        + " missing from "
                        + pythonSnapshot
                        + ". Regenerate the Python side with REGENERATE_SNAPSHOTS=1 and commit alongside this test.");
        return Event.fromJson(Files.readString(pythonSnapshot));
    }

    @Test
    void pythonModelRoutingEventRestoresItsTypedSchema() throws Exception {
        ModelRoutingEvent event =
                assertInstanceOf(
                        ModelRoutingEvent.class, readPythonSnapshot("model_routing_event.json"));
        assertEquals(FIXED_REQUEST_ID, event.getRequestId());
        assertEquals("router", event.getRouter());
        assertEquals(List.of("small", "big"), event.getCandidates());
        assertEquals("big", event.getSelectedModel());
        assertEquals(0.5, event.getScore());
        assertEquals(Map.of("tag", "python"), event.getMetadata());
    }

    // ── InputEvent ─────────────────────────────────────────────────────────

    private static InputEvent buildInputEvent() {
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("input", "hello");
        return new InputEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateInputEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("input_event.json", buildInputEvent());
    }

    @Test
    void inputEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("input_event.json", buildInputEvent());
    }

    @Test
    void javaCanDeserializeInputEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("input_event.json");
        InputEvent typed = InputEvent.fromEvent(base);

        assertEquals(
                FIXED_EVENT_ID, typed.getId(), "ID lost when deserializing Python InputEvent.");
        assertEquals(InputEvent.EVENT_TYPE, typed.getType());
        assertEquals("hello", typed.getInput(), "InputEvent.input mismatch.");
    }

    // ── OutputEvent ────────────────────────────────────────────────────────

    private static OutputEvent buildOutputEvent() {
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("output", "world");
        return new OutputEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateOutputEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("output_event.json", buildOutputEvent());
    }

    @Test
    void outputEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("output_event.json", buildOutputEvent());
    }

    @Test
    void javaCanDeserializeOutputEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("output_event.json");
        OutputEvent typed = OutputEvent.fromEvent(base);

        assertEquals(
                FIXED_EVENT_ID, typed.getId(), "ID lost when deserializing Python OutputEvent.");
        assertEquals(OutputEvent.EVENT_TYPE, typed.getType());
        assertEquals("world", typed.getOutput(), "OutputEvent.output mismatch.");
    }

    // ── ChatRequestEvent ───────────────────────────────────────────────────

    private static ChatRequestEvent buildRawMediaChatRequestEvent() {
        byte[] data = {(byte) 0xff, 0, (byte) 0x80, (byte) 0xfb};
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("model", "test-model");
        attrs.put(
                "messages",
                List.of(
                        ChatMessage.user(
                                List.of(
                                        ImageBlock.fromBytes("image/png", data),
                                        AudioBlock.fromBytes("audio/wav", data),
                                        VideoBlock.fromBytes("video/mp4", data),
                                        DocumentBlock.fromBytes("application/pdf", data)))));
        return new ChatRequestEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateRawMediaChatRequestEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("raw_media_chat_request_event.json", buildRawMediaChatRequestEvent());
    }

    @Test
    void rawMediaChatRequestEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable(
                "raw_media_chat_request_event.json", buildRawMediaChatRequestEvent());
    }

    @Test
    void javaCanDeserializeRawMediaChatRequestEventFromPythonSnapshot() throws Exception {
        ChatRequestEvent event =
                ChatRequestEvent.fromEvent(readPythonSnapshot("raw_media_chat_request_event.json"));
        assertEquals(
                buildRawMediaChatRequestEvent().getMessages().get(0).getBlocks(),
                event.getMessages().get(0).getBlocks());
    }

    private static ChatRequestEvent buildChatRequestEvent() {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("model", "test-model");
        attrs.put("messages", List.of(new ChatMessage(MessageRole.USER, "hello world")));
        return new ChatRequestEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateChatRequestEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("chat_request_event.json", buildChatRequestEvent());
    }

    @Test
    void chatRequestEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("chat_request_event.json", buildChatRequestEvent());
    }

    @Test
    void javaCanDeserializeChatRequestEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("chat_request_event.json");
        ChatRequestEvent typed = ChatRequestEvent.fromEvent(base);

        assertEquals(FIXED_EVENT_ID, typed.getId());
        assertEquals(ChatRequestEvent.EVENT_TYPE, typed.getType());
        assertEquals("test-model", typed.getModel());
        assertNotNull(typed.getMessages());
        assertEquals(1, typed.getMessages().size(), "Expected one message.");
        ChatMessage msg = typed.getMessages().get(0);
        assertEquals(MessageRole.USER, msg.getRole(), "Role mismatch on Python-produced message.");
        assertEquals("hello world", msg.getText());
    }

    /**
     * Known 0.3 gap — {@link RowTypeInfo}-typed {@code output_schema} does not round-trip across
     * the language boundary. Java emits {@code {"fieldNames": [...], "types": [<Class>]}} while
     * Python emits {@code {"names": [...], "types": [<BasicTypeInfo ordinal>]}}, so a {@link
     * ChatRequestEvent} carrying a {@code RowTypeInfo} schema cannot be deserialized on the other
     * side. The {@code BaseModel} (Pydantic class) branch is symmetric and works. Reconciling the
     * {@code RowTypeInfo} wire format requires a canonical shape + bilateral {@code OutputSchema}
     * serdes shims; tracked as a follow-up.
     */
    @Test
    void chatRequestRowTypeInfoOutputSchemaIsNotPortableAcrossLanguages_knownGap()
            throws Exception {
        OutputSchema schema =
                new OutputSchema(
                        new RowTypeInfo(
                                new TypeInformation[] {BasicTypeInfo.STRING_TYPE_INFO},
                                new String[] {"name"}));
        ChatRequestEvent event =
                new ChatRequestEvent("test-model", List.of(new ChatMessage(MessageRole.USER, "hi")))
                        .withOutputSchema(schema);
        String json = MAPPER.writeValueAsString(event);

        // Pin Java's local shape so a future regression can't silently change it. The gap with
        // Python's `{"names": ...}` shape is the documented limitation, not the assertion.
        assertTrue(json.contains("\"fieldNames\""), "Java wire format uses `fieldNames`.");
        assertFalse(json.contains("\"names\""), "Java wire format does not use Python's `names`.");
    }

    // ── ChatResponseEvent ──────────────────────────────────────────────────

    private static ChatResponseEvent buildChatResponseEvent() {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("status", ChatResponseEvent.SUCCESS);
        attrs.put("error", null);
        attrs.put("request_id", FIXED_REQUEST_ID);
        attrs.put(
                "response",
                new ChatResult(ChatMessage.assistant(List.of(new TextBlock("hi there")))));
        attrs.put("retry_count", 0);
        attrs.put("total_retry_wait_ms", 0);
        return new ChatResponseEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateChatResponseEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("chat_response_event.json", buildChatResponseEvent());
    }

    @Test
    void chatResponseEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("chat_response_event.json", buildChatResponseEvent());
    }

    private static ChatResponseEvent buildFailedChatResponseEvent() {
        ChatResponseEvent failed =
                ChatResponseEvent.failed(FIXED_REQUEST_ID, "TimeoutError: timed out")
                        .withRetryCount(2)
                        .withTotalRetryWaitMs(3);
        return new ChatResponseEvent(FIXED_EVENT_ID, failed.getAttributes());
    }

    @Test
    void regenerateFailedChatResponseEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("chat_response_failed_event.json", buildFailedChatResponseEvent());
    }

    @Test
    void failedChatResponseEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("chat_response_failed_event.json", buildFailedChatResponseEvent());
    }

    @Test
    void javaCanDeserializeFailedChatResponseFromPythonSnapshot() throws Exception {
        ChatResponseEvent typed =
                ChatResponseEvent.fromEvent(readPythonSnapshot("chat_response_failed_event.json"));
        assertEquals(FIXED_REQUEST_ID, typed.getRequestId());
        assertTrue(typed.isFailed());
        assertEquals("TimeoutError: timed out", typed.getError());
        assertEquals(2, typed.getRetryCount());
        org.junit.jupiter.api.Assertions.assertThrows(
                ChatResponseEvent.ChatResponseException.class, typed::getResponse);
    }

    @Test
    void javaCanDeserializeChatResponseEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("chat_response_event.json");
        ChatResponseEvent typed = ChatResponseEvent.fromEvent(base);

        assertEquals(FIXED_EVENT_ID, typed.getId());
        assertEquals(ChatResponseEvent.EVENT_TYPE, typed.getType());
        assertEquals(FIXED_REQUEST_ID, typed.getRequestId(), "request_id mismatch.");
        ChatResult response = typed.getResponse();
        assertNotNull(response, "response field is null.");
        assertFalse(response.getMessage().getBlocks().isEmpty(), "Response blocks are empty.");
        assertEquals("hi there", response.getText());
    }

    // ── Request context ────────────────────────────────────────────────────

    private static Map<String, Object> snapshotContext() {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("task", "summary");
        context.put("item_id", "42");
        context.put("n", 1);
        context.put("ok", true);
        context.put("tags", List.of("a"));
        return context;
    }

    @SuppressWarnings("unchecked")
    private static void assertSnapshotContext(Object context) {
        assertInstanceOf(Map.class, context);
        Map<String, Object> values = (Map<String, Object>) context;
        assertEquals("summary", values.get("task"));
        assertEquals("42", values.get("item_id"));
        assertEquals(1, ((Number) values.get("n")).intValue());
        assertEquals(Boolean.TRUE, values.get("ok"));
        assertEquals(List.of("a"), values.get("tags"));
    }

    private static ChatRequestEvent buildChatRequestEventWithContext() {
        ChatRequestEvent event =
                new ChatRequestEvent(
                                "test-model",
                                List.of(new ChatMessage(MessageRole.USER, "hello world")))
                        .withUserContext(snapshotContext());
        return new ChatRequestEvent(FIXED_EVENT_ID, event.getAttributes());
    }

    @Test
    void regenerateChatRequestEventWithContextJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot(
                "chat_request_event_with_context.json", buildChatRequestEventWithContext());
    }

    @Test
    void chatRequestEventWithContextJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable(
                "chat_request_event_with_context.json", buildChatRequestEventWithContext());
    }

    @Test
    void javaCanDeserializeChatRequestEventWithContextFromPythonSnapshot() throws Exception {
        ChatRequestEvent typed =
                ChatRequestEvent.fromEvent(
                        readPythonSnapshot("chat_request_event_with_context.json"));
        assertEquals(FIXED_EVENT_ID, typed.getId());
        assertEquals("test-model", typed.getModel());
        assertEquals("hello world", typed.getMessages().get(0).getText());
        assertSnapshotContext(typed.getUserContext());
    }

    private static ContextManagementPolicy snapshotPolicy() {
        return ContextManagementPolicy.builder().toolResultMaxChars(2000).build();
    }

    private static ChatRequestEvent buildChatRequestEventWithContextManagement() {
        ChatRequestEvent event =
                new ChatRequestEvent(
                                "test-model",
                                List.of(new ChatMessage(MessageRole.USER, "hello world")))
                        .withContextManagement(snapshotPolicy());
        return new ChatRequestEvent(FIXED_EVENT_ID, event.getAttributes());
    }

    @Test
    void regenerateChatRequestEventWithContextManagementJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot(
                "chat_request_event_with_context_management.json",
                buildChatRequestEventWithContextManagement());
    }

    @Test
    void chatRequestEventWithContextManagementJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable(
                "chat_request_event_with_context_management.json",
                buildChatRequestEventWithContextManagement());
    }

    private static ChatResponseEvent buildChatResponseEventWithContext() {
        ChatResponseEvent event =
                ChatResponseEvent.success(
                                FIXED_REQUEST_ID,
                                new ChatResult(
                                        ChatMessage.assistant(List.of(new TextBlock("hi there")))))
                        .withUserContext(snapshotContext());
        return new ChatResponseEvent(FIXED_EVENT_ID, event.getAttributes());
    }

    @Test
    void regenerateChatResponseEventWithContextJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot(
                "chat_response_event_with_context.json", buildChatResponseEventWithContext());
    }

    @Test
    void chatResponseEventWithContextJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable(
                "chat_response_event_with_context.json", buildChatResponseEventWithContext());
    }

    @Test
    void javaCanDeserializeChatResponseEventWithContextFromPythonSnapshot() throws Exception {
        ChatResponseEvent typed =
                ChatResponseEvent.fromEvent(
                        readPythonSnapshot("chat_response_event_with_context.json"));
        assertEquals(FIXED_EVENT_ID, typed.getId());
        assertEquals(FIXED_REQUEST_ID, typed.getRequestId());
        assertEquals("hi there", typed.getResponse().getText());
        assertSnapshotContext(typed.getUserContext());
    }

    // ── ToolRequestEvent ───────────────────────────────────────────────────

    private static ToolRequestEvent buildToolRequestEvent() {
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("type", "tool_call");
        toolCall.put("metadata", Map.of());
        toolCall.put("call_id", FIXED_TOOL_CALL_ID);
        toolCall.put("name", "echo");
        toolCall.put("input", Map.of("value", "ping"));

        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("model", "test-model");
        attrs.put("tool_calls", List.of(toolCall));
        return new ToolRequestEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateToolRequestEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("tool_request_event.json", buildToolRequestEvent());
    }

    @Test
    void toolRequestEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("tool_request_event.json", buildToolRequestEvent());
    }

    @Test
    void javaCanDeserializeToolRequestEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("tool_request_event.json");
        ToolRequestEvent typed = ToolRequestEvent.fromEvent(base);

        assertEquals(FIXED_EVENT_ID, typed.getId());
        assertEquals(ToolRequestEvent.EVENT_TYPE, typed.getType());
        assertEquals("test-model", typed.getModel());
        List<org.apache.flink.agents.api.chat.messages.ToolCallBlock> toolCalls =
                typed.getToolCalls();
        assertNotNull(toolCalls);
        assertEquals(1, toolCalls.size());
        assertEquals(FIXED_TOOL_CALL_ID, toolCalls.get(0).getCallId());
    }

    // ── ToolRequestEvent with a chat request ID ────────────────────────────

    @Test
    void regenerateToolRequestEventWithChatRequestIdJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot(
                "tool_request_event_with_chat_request_id.json",
                buildToolRequestEvent().withChatRequestId(FIXED_CHAT_REQUEST_ID));
    }

    @Test
    void toolRequestEventWithChatRequestIdJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable(
                "tool_request_event_with_chat_request_id.json",
                buildToolRequestEvent().withChatRequestId(FIXED_CHAT_REQUEST_ID));
    }

    @Test
    void javaCanDeserializeToolRequestEventWithChatRequestIdFromPythonSnapshot() throws Exception {
        ToolRequestEvent typed =
                ToolRequestEvent.fromEvent(
                        readPythonSnapshot("tool_request_event_with_chat_request_id.json"));

        assertEquals(FIXED_CHAT_REQUEST_ID, typed.getChatRequestId());
        assertEquals("test-model", typed.getModel());
        assertEquals(FIXED_TOOL_CALL_ID, typed.getToolCalls().get(0).getCallId());
    }

    @Test
    void baseToolEventSnapshotsOmitTheChatRequestId() throws Exception {
        for (String file : List.of("tool_request_event.json", "tool_response_event.json")) {
            assertFalse(
                    MAPPER.readTree(Files.readString(snapshotDir.resolve("java/" + file)))
                            .path("attributes")
                            .has("chat_request_id"),
                    file);
        }
        assertNull(
                ToolRequestEvent.fromEvent(readPythonSnapshot("tool_request_event.json"))
                        .getChatRequestId());
        assertNull(
                ToolResponseEvent.fromEvent(readPythonSnapshot("tool_response_event.json"))
                        .getChatRequestId());
    }

    // ── ToolResponseEvent ──────────────────────────────────────────────────

    private static ToolResponseEvent buildToolResponseEvent() {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("request_id", FIXED_REQUEST_ID);
        attrs.put("responses", Map.of(FIXED_TOOL_CALL_ID, ToolResponse.text("pong")));
        attrs.put("success", Map.of(FIXED_TOOL_CALL_ID, true));
        attrs.put("error", new HashMap<String, String>());
        return new ToolResponseEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateToolResponseEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("tool_response_event.json", buildToolResponseEvent());
    }

    @Test
    void toolResponseEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("tool_response_event.json", buildToolResponseEvent());
    }

    // ── ToolResponseEvent with a chat request ID ───────────────────────────

    @Test
    void regenerateToolResponseEventWithChatRequestIdJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot(
                "tool_response_event_with_chat_request_id.json",
                buildToolResponseEvent().withChatRequestId(FIXED_CHAT_REQUEST_ID));
    }

    @Test
    void toolResponseEventWithChatRequestIdJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable(
                "tool_response_event_with_chat_request_id.json",
                buildToolResponseEvent().withChatRequestId(FIXED_CHAT_REQUEST_ID));
    }

    @Test
    void javaCanDeserializeToolResponseEventWithChatRequestIdFromPythonSnapshot() throws Exception {
        ToolResponseEvent typed =
                ToolResponseEvent.fromEvent(
                        readPythonSnapshot("tool_response_event_with_chat_request_id.json"));

        assertEquals(FIXED_CHAT_REQUEST_ID, typed.getChatRequestId());
        assertEquals(FIXED_REQUEST_ID, typed.getRequestId());
        assertEquals("pong", typed.getResponses().get(FIXED_TOOL_CALL_ID).getText());
    }

    @Test
    void pythonToolResponseEventRoundTripsScalarResponses() throws Exception {
        Event base = readPythonSnapshot("tool_response_event.json");
        ToolResponseEvent typed = ToolResponseEvent.fromEvent(base);

        assertEquals(FIXED_REQUEST_ID, typed.getRequestId());

        ToolResponse stringResp = typed.getResponses().get(FIXED_TOOL_CALL_ID);
        assertNotNull(stringResp, "String response should be represented by text blocks.");
        assertEquals("pong", stringResp.getText());
        assertTrue(stringResp.isSuccess());

        ToolResponse numericResp = typed.getResponses().get(FIXED_TOOL_CALL_ID_NUMERIC);
        assertNotNull(numericResp, "Number response should be represented by text blocks.");
        assertEquals("42", numericResp.getText());
        assertTrue(numericResp.isSuccess());

        ToolResponse boolResp = typed.getResponses().get(FIXED_TOOL_CALL_ID_BOOL);
        assertNotNull(boolResp, "Boolean response should be represented by text blocks.");
        assertEquals("true", boolResp.getText());
        assertTrue(boolResp.isSuccess());

        Map<String, Object> attrs = typed.getAttributes();
        assertEquals(Boolean.TRUE, typed.getSuccess().get(FIXED_TOOL_CALL_ID));
        assertEquals(Map.of(FIXED_TOOL_CALL_ID_FAILED, FIXED_TOOL_ERROR), typed.getError());
        assertFalse(attrs.containsKey("timestamp"));
    }

    @Test
    void pythonToolResponseEventKeepsFailedCallsAsErrors() throws Exception {
        Event base = readPythonSnapshot("tool_response_event.json");
        ToolResponseEvent typed = ToolResponseEvent.fromEvent(base);

        ToolResponse failed = typed.getResponses().get(FIXED_TOOL_CALL_ID_FAILED);
        assertNotNull(failed);
        assertTrue(failed.isError(), "A call Python marked as failed must not read as a success.");
        // The response keeps the text Python shows the model; the diagnostic stays in getError().
        assertEquals(FIXED_TOOL_FAILURE_TEXT, failed.getError());
        assertEquals(FIXED_TOOL_ERROR, typed.getError().get(FIXED_TOOL_CALL_ID_FAILED));
        assertEquals(Boolean.FALSE, typed.getSuccess().get(FIXED_TOOL_CALL_ID_FAILED));

        String printed = assertDoesNotThrow(typed::toString);
        assertTrue(printed.contains(FIXED_TOOL_CALL_ID_FAILED + "=false"), printed);
    }

    @Test
    void javaTransitOfPythonToolResponseEventPreservesTypedResponses() throws Exception {
        // Both languages use the same typed blocks and execution metadata on the wire.
        Event transited = readPythonSnapshot("tool_response_event.json");
        JsonNode responses =
                MAPPER.readTree(MAPPER.writeValueAsString(transited))
                        .path("attributes")
                        .path("responses");
        assertEquals("pong", responses.path(FIXED_TOOL_CALL_ID).at("/blocks/0/text").asText());
        assertEquals(
                "42", responses.path(FIXED_TOOL_CALL_ID_NUMERIC).at("/blocks/0/text").asText());
        assertEquals("true", responses.path(FIXED_TOOL_CALL_ID_BOOL).at("/blocks/0/text").asText());
        assertFalse(responses.path(FIXED_TOOL_CALL_ID_FAILED).get("success").asBoolean());
        assertEquals(
                FIXED_TOOL_FAILURE_TEXT,
                responses.path(FIXED_TOOL_CALL_ID_FAILED).get("error").asText());
        ToolResponseEvent restored =
                (ToolResponseEvent) Event.fromJson(MAPPER.writeValueAsString(transited));
        assertEquals(((ToolResponseEvent) transited).getResponses(), restored.getResponses());
    }

    // ── ContextRetrievalRequestEvent ───────────────────────────────────────

    private static ContextRetrievalRequestEvent buildContextRetrievalRequestEvent() {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("query", "what is flink");
        attrs.put("vector_store", "test-store");
        attrs.put("max_results", 5);
        return new ContextRetrievalRequestEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateContextRetrievalRequestEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot(
                "context_retrieval_request_event.json", buildContextRetrievalRequestEvent());
    }

    @Test
    void contextRetrievalRequestEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable(
                "context_retrieval_request_event.json", buildContextRetrievalRequestEvent());
    }

    @Test
    void javaCanDeserializeContextRetrievalRequestEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("context_retrieval_request_event.json");
        ContextRetrievalRequestEvent typed = ContextRetrievalRequestEvent.fromEvent(base);

        assertEquals(FIXED_EVENT_ID, typed.getId());
        assertEquals(ContextRetrievalRequestEvent.EVENT_TYPE, typed.getType());
        assertEquals("what is flink", typed.getQuery());
        assertEquals("test-store", typed.getVectorStore());
        assertEquals(5, typed.getMaxResults());
    }

    // ── ContextRetrievalResponseEvent ──────────────────────────────────────

    private static ContextRetrievalResponseEvent buildContextRetrievalResponseEvent() {
        Document doc = new Document("doc content", new LinkedHashMap<>(Map.of("k", "v")), "doc-1");
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("request_id", FIXED_REQUEST_ID);
        attrs.put("query", "what is flink");
        attrs.put("documents", new ArrayList<>(List.of(doc)));
        return new ContextRetrievalResponseEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateContextRetrievalResponseEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot(
                "context_retrieval_response_event.json", buildContextRetrievalResponseEvent());
    }

    @Test
    void contextRetrievalResponseEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable(
                "context_retrieval_response_event.json", buildContextRetrievalResponseEvent());
    }

    @Test
    void javaCanDeserializeContextRetrievalResponseEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("context_retrieval_response_event.json");
        ContextRetrievalResponseEvent typed = ContextRetrievalResponseEvent.fromEvent(base);

        assertEquals(FIXED_EVENT_ID, typed.getId());
        assertEquals(ContextRetrievalResponseEvent.EVENT_TYPE, typed.getType());
        assertEquals(FIXED_REQUEST_ID, typed.getRequestId());
        assertEquals("what is flink", typed.getQuery());
        List<Document> docs = typed.getDocuments();
        assertNotNull(docs);
        assertEquals(1, docs.size());
        assertEquals("doc content", docs.get(0).getContent());
        assertEquals("doc-1", docs.get(0).getId());
    }

    // ── Memory observation events ──────────────────────────────────────────

    private static ShortTermWriteEvent buildShortTermWriteEvent() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("user.tier", "gold");
        value.put("profile.m_a01", null);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("key", "user-42");
        attrs.put("value", value);
        return new ShortTermWriteEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateShortTermWriteEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("short_term_write_event.json", buildShortTermWriteEvent());
    }

    @Test
    void shortTermWriteEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("short_term_write_event.json", buildShortTermWriteEvent());
    }

    @Test
    void javaCanDeserializeShortTermWriteEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("short_term_write_event.json");
        ShortTermWriteEvent typed = (ShortTermWriteEvent) MemoryEvent.fromEvent(base);

        assertEquals(FIXED_EVENT_ID, typed.getId());
        assertEquals("user-42", typed.getKey());
        assertEquals("gold", typed.getValue().get("user.tier"));
        assertTrue(typed.getValue().containsKey("profile.m_a01"));
        assertEquals(null, typed.getValue().get("profile.m_a01"));
    }

    // ── Agent-run lifecycle events ─────────────────────────────────────────

    private static AgentRunBeginEvent buildAgentRunBeginEvent() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("user.tier", "gold");
        value.put("user.address.city", "SF");
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("key", "user-42");
        attrs.put("value", value);
        return new AgentRunBeginEvent(FIXED_EVENT_ID, attrs);
    }

    @Test
    void regenerateAgentRunBeginEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("agent_run_begin_event.json", buildAgentRunBeginEvent());
    }

    @Test
    void agentRunBeginEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("agent_run_begin_event.json", buildAgentRunBeginEvent());
    }

    @Test
    void javaCanDeserializeAgentRunBeginEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("agent_run_begin_event.json");
        AgentRunBeginEvent typed = AgentRunBeginEvent.fromEvent(base);

        assertEquals(FIXED_EVENT_ID, typed.getId());
        assertEquals("user-42", typed.getKey());
        assertEquals("gold", typed.getValue().get("user.tier"));
        assertEquals("SF", typed.getValue().get("user.address.city"));
    }

    // ── Generic Event with primitive attributes (user-authored axis) ───────

    private static Event buildGenericEvent() {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("k_int", 42);
        attrs.put("k_float", 1.5);
        attrs.put("k_bool", true);
        attrs.put("k_str", "hello");
        attrs.put("k_null", null);
        attrs.put("k_list", List.of(1, 2, 3));
        attrs.put("k_dict", Map.of("nested", "value"));
        return new Event(FIXED_EVENT_ID, GENERIC_EVENT_TYPE, attrs);
    }

    @Test
    void regenerateGenericEventJavaSnapshot() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        writeJavaSnapshot("generic_event_with_attrs.json", buildGenericEvent());
    }

    @Test
    void genericEventJavaSnapshotIsStable() throws Exception {
        assertJavaSnapshotStable("generic_event_with_attrs.json", buildGenericEvent());
    }

    @Test
    void javaCanDeserializeGenericEventFromPythonSnapshot() throws Exception {
        Event base = readPythonSnapshot("generic_event_with_attrs.json");

        assertEquals(GENERIC_EVENT_TYPE, base.getType());
        Map<String, Object> attrs = base.getAttributes();
        assertEquals(42, attrs.get("k_int"));
        assertTrue(attrs.get("k_int") instanceof Integer);
        assertEquals(1.5, attrs.get("k_float"));
        assertTrue(attrs.get("k_float") instanceof Double);
        assertEquals(true, attrs.get("k_bool"));
        assertEquals("hello", attrs.get("k_str"));
        assertTrue(attrs.containsKey("k_null"));
        assertEquals(null, attrs.get("k_null"));
        assertEquals(List.of(1, 2, 3), attrs.get("k_list"));
        assertEquals(Map.of("nested", "value"), attrs.get("k_dict"));
    }

    // ── Python-only subclass with no Java counterpart (graceful fallback) ──

    @Test
    void javaCanDeserializePythonOnlySubclassEventAsBaseEvent() throws Exception {
        Event base = readPythonSnapshot("python_only_subclass_event.json");

        assertEquals(Event.class, base.getClass());
        assertEquals("_my_python_only_event", base.getType());
        assertEquals(FIXED_EVENT_ID, base.getId());

        Map<String, Object> attrs = base.getAttributes();
        assertEquals("ping", attrs.get("value"));
        assertEquals(7, attrs.get("count"));
    }

    @Test
    void memoryRefAttachmentCrossLanguageSnapshotIsStable() throws Exception {
        Event javaEvent =
                new Event(
                        FIXED_EVENT_ID, MEMORY_REF_ATTACHMENT_EVENT_TYPE, Map.of("value", "ping"));
        javaEvent.setAttachment(
                "payload", MemoryRef.create(MemoryObject.MemoryType.SENSORY, "memory.path"));
        if (regenerateRequested()) {
            writeJavaSnapshot("memory_ref_attachment_event.json", javaEvent);
        }
        assertJavaSnapshotStable("memory_ref_attachment_event.json", javaEvent);

        Event pythonEvent = readPythonSnapshot("memory_ref_attachment_event.json");
        assertEquals(FIXED_EVENT_ID, pythonEvent.getId());
        assertEquals(MEMORY_REF_ATTACHMENT_EVENT_TYPE, pythonEvent.getType());
        assertEquals("ping", pythonEvent.getAttr("value"));
        MemoryRef reference =
                assertInstanceOf(MemoryRef.class, pythonEvent.getAttachment("payload"));
        assertEquals(MemoryObject.MemoryType.SENSORY, reference.getType());
        assertEquals("memory.path", reference.getPath());
    }

    // ── Smoke ──────────────────────────────────────────────────────────────

    @Test
    void snapshotDirectoryExists() {
        assertNotNull(snapshotDir);
        assertTrue(Files.isDirectory(snapshotDir), "Expected snapshot directory at " + snapshotDir);
    }

    private static Map<String, Event> buildDecisionEvents() {
        Map<String, DecisionRequest.Question> questions = new LinkedHashMap<>();
        questions.put("eligible", DecisionRequest.Question.predicate("Has a receipt?"));
        Map<String, Object> routes = new LinkedHashMap<>();
        routes.put("Approve", null);
        routes.put("approve", null);
        questions.put("route", DecisionRequest.Question.choice(routes, "Choose a route."));
        List<?> levels = List.of("low", Map.of("label", "medium"), List.of("high"));
        questions.put("severity", DecisionRequest.Question.score(levels, "Rate severity."));
        questions.put("restricted", DecisionRequest.Question.predicate("May this be disclosed?"));
        DecisionRequest request =
                new DecisionRequest(
                        Map.of("receipt", true, "notes", List.of("first", "second")), questions);

        Map<String, DecisionResult.Answer> answers = new LinkedHashMap<>();
        answers.put("eligible", new DecisionResult.PredicateAnswer(0.9));
        Map<String, Double> routeProbabilities = new LinkedHashMap<>();
        routeProbabilities.put("Approve", 0.8);
        routeProbabilities.put("approve", 0.2);
        answers.put("route", new DecisionResult.ChoiceAnswer("Approve", routeProbabilities, 0.7));
        Map<Integer, Object> legend = new LinkedHashMap<>();
        for (int index = 0; index < levels.size(); index++) {
            legend.put(index, levels.get(index));
        }
        Map<Integer, Double> probabilities = new LinkedHashMap<>();
        probabilities.put(0, 0.0);
        probabilities.put(1, 0.75);
        probabilities.put(2, 0.25);
        answers.put("severity", new DecisionResult.ScoreAnswer(1.25, probabilities, legend, null));
        answers.put("restricted", new DecisionResult.RefusalAnswer("Cannot answer"));
        DecisionResult result =
                new DecisionResult(
                        answers,
                        "reported-model",
                        new DecisionResult.TokenUsage(42L, null, null),
                        Map.of(
                                "request_id",
                                "provider-request",
                                "usage",
                                Map.of("cached_tokens", 4)));
        Map<String, Event> events = new LinkedHashMap<>();
        events.put(
                "decision_request_event.json",
                new DecisionRequestEvent("registered-model", request)
                        .withRequestParams(
                                Map.of(
                                        "timeout",
                                        4.0,
                                        "extra_headers",
                                        Map.of("X-Trace-ID", "review-1"),
                                        "safety_identifier",
                                        "review-user")));
        events.put(
                "decision_response_event.json",
                DecisionResponseEvent.success(FIXED_REQUEST_ID, result)
                        .withRetryCount(1)
                        .withTotalRetryWaitMs(2));
        events.put(
                "decision_response_failed_event.json",
                DecisionResponseEvent.failed(FIXED_REQUEST_ID, "TimeoutError: timed out")
                        .withRetryCount(2)
                        .withTotalRetryWaitMs(3));
        events.replaceAll(
                (name, event) ->
                        BuiltInEvents.restore(
                                new Event(
                                        FIXED_EVENT_ID,
                                        event.getType(),
                                        event.getAttributes(),
                                        Map.of("reference", Map.of("key", "review")))));
        return events;
    }

    @Test
    void regenerateDecisionEventJavaSnapshots() throws Exception {
        assumeTrue(regenerateRequested(), "Set -Dregenerate.snapshots=true to refresh.");
        for (Map.Entry<String, Event> entry : buildDecisionEvents().entrySet()) {
            writeJavaSnapshot(entry.getKey(), entry.getValue());
        }
    }

    @Test
    void decisionEventJavaSnapshotsAreStable() throws Exception {
        for (Map.Entry<String, Event> entry : buildDecisionEvents().entrySet()) {
            assertJavaSnapshotStable(entry.getKey(), entry.getValue());
        }
    }

    @Test
    void javaCanDeserializeDecisionEventsFromPythonSnapshots() throws Exception {
        for (Map.Entry<String, Event> entry : buildDecisionEvents().entrySet()) {
            Event restored = readPythonSnapshot(entry.getKey());
            assertEquals(entry.getValue().getClass(), restored.getClass());
            assertEquals(MAPPER.valueToTree(entry.getValue()), MAPPER.valueToTree(restored));
            if (restored instanceof DecisionRequestEvent) {
                assertInstanceOf(
                        DecisionRequest.class, ((DecisionRequestEvent) restored).getRequest());
            } else {
                DecisionResponseEvent response = (DecisionResponseEvent) restored;
                if (response.isSuccess()) {
                    DecisionResult result = response.getResponse();
                    DecisionResult.ChoiceAnswer choice =
                            (DecisionResult.ChoiceAnswer) result.getAnswers().get("route");
                    assertEquals("Approve", choice.getChoice());
                    assertEquals(
                            List.of("Approve", "approve"),
                            List.copyOf(choice.getProbabilities().keySet()));
                    assertEquals(0.2, choice.getProbabilities().get("approve"));
                    assertInstanceOf(
                            DecisionResult.RefusalAnswer.class,
                            result.getAnswers().get("restricted"));
                } else {
                    org.junit.jupiter.api.Assertions.assertThrows(
                            DecisionResponseEvent.DecisionResponseException.class,
                            response::getResponse);
                }
            }
        }
    }
}
