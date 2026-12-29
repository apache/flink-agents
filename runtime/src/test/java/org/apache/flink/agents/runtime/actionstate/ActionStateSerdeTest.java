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
package org.apache.flink.agents.runtime.actionstate;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.flink.agents.api.Event;
import org.apache.flink.agents.api.EventType;
import org.apache.flink.agents.api.InputEvent;
import org.apache.flink.agents.api.OutputEvent;
import org.apache.flink.agents.api.agents.OutputSchema;
import org.apache.flink.agents.api.agents.ReActLoopBudget;
import org.apache.flink.agents.api.chat.contextmanagement.ContextManagementPolicy;
import org.apache.flink.agents.api.chat.messages.ChatMessage;
import org.apache.flink.agents.api.chat.messages.ChatResult;
import org.apache.flink.agents.api.chat.messages.ImageBlock;
import org.apache.flink.agents.api.chat.messages.MessageRole;
import org.apache.flink.agents.api.chat.messages.ReasoningBlock;
import org.apache.flink.agents.api.chat.messages.TextBlock;
import org.apache.flink.agents.api.chat.messages.TokenUsage;
import org.apache.flink.agents.api.chat.messages.ToolCallBlock;
import org.apache.flink.agents.api.chat.messages.ToolResultBlock;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.api.context.MemoryRef;
import org.apache.flink.agents.api.context.MemoryUpdate;
import org.apache.flink.agents.api.decision.DecisionRequest;
import org.apache.flink.agents.api.decision.DecisionResult;
import org.apache.flink.agents.api.event.AgentRunBeginEvent;
import org.apache.flink.agents.api.event.ChatRequestEvent;
import org.apache.flink.agents.api.event.ChatResponseEvent;
import org.apache.flink.agents.api.event.ContextRetrievalRequestEvent;
import org.apache.flink.agents.api.event.ContextRetrievalResponseEvent;
import org.apache.flink.agents.api.event.DecisionRequestEvent;
import org.apache.flink.agents.api.event.DecisionResponseEvent;
import org.apache.flink.agents.api.event.LongTermGetEvent;
import org.apache.flink.agents.api.event.LongTermSearchEvent;
import org.apache.flink.agents.api.event.LongTermUpdateEvent;
import org.apache.flink.agents.api.event.MemoryEvent;
import org.apache.flink.agents.api.event.ModelRoutingEvent;
import org.apache.flink.agents.api.event.SensoryReadEvent;
import org.apache.flink.agents.api.event.SensoryWriteEvent;
import org.apache.flink.agents.api.event.ShortTermReadEvent;
import org.apache.flink.agents.api.event.ShortTermWriteEvent;
import org.apache.flink.agents.api.event.ToolRequestEvent;
import org.apache.flink.agents.api.event.ToolResponseEvent;
import org.apache.flink.agents.api.tools.ToolResponse;
import org.apache.flink.agents.api.vectorstores.Document;
import org.apache.flink.api.common.typeinfo.BasicTypeInfo;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.typeutils.RowTypeInfo;
import org.apache.flink.types.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Vector;
import java.util.stream.Collectors;

import static org.apache.flink.agents.runtime.utils.TestEvents.occurrence;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Test class for ActionState serialization and deserialization. */
public class ActionStateSerdeTest {

    @Test
    void timeBudgetSurvivesSerialization() throws Exception {
        var budget = ReActLoopBudget.builder().maxTime(Duration.ofMillis(60001)).build();
        var request =
                new ChatRequestEvent("model", List.of(ChatMessage.user("hi"))).withBudget(budget);
        var state = new ActionState(occurrence(request));
        state.addEvent(request);
        var restored = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));
        assertEquals(
                budget.getMaxTime(),
                ChatRequestEvent.fromEvent(restored.getTaskEvent()).getBudget().getMaxTime());
        assertEquals(
                budget.getMaxTime(),
                ChatRequestEvent.fromEvent(restored.getOutputEvents().get(0))
                        .getBudget()
                        .getMaxTime());
    }

    @Test
    void chatSchemaDoesNotAffectUserData() throws Exception {
        Map<String, Object> context = Map.of("output_schema", Map.of("class", "example.User"));
        ChatRequestEvent request =
                occurrence(
                        new ChatRequestEvent("model", List.of(ChatMessage.user("hi")))
                                .withOutputSchema(String.class)
                                .withUserContext(context));
        ActionState state = new ActionState(request);
        ActionState restored = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));
        ChatRequestEvent replayed = ChatRequestEvent.fromEvent(restored.getTaskEvent());

        assertEquals(String.class, request.getOutputSchema());
        assertEquals(String.class, replayed.getOutputSchema());
        assertEquals(context, replayed.getUserContext());
        assertEquals(request.getOccurrenceId(), replayed.getOccurrenceId());

        String json = new ObjectMapper().writeValueAsString(request);
        assertEquals(
                String.class.getName(),
                ChatRequestEvent.fromEvent(Event.fromJson(json)).getOutputSchema());
    }

    @Test
    void chatSchemasKeepTheirForm() throws Exception {
        Object rowSchema =
                new OutputSchema(
                        new RowTypeInfo(
                                new TypeInformation<?>[] {BasicTypeInfo.INT_TYPE_INFO},
                                new String[] {"qty"}));
        // Python schemas reach Java as plain maps and strings and must not become Java types.
        Object pythonClass = new HashMap<>(Map.of("module", "example", "class", "Answer"));
        for (Object schema : List.of(String.class, rowSchema, "java.lang.String", pythonClass)) {
            ChatRequestEvent request =
                    new ChatRequestEvent("model", List.of(ChatMessage.user("hi")))
                            .withOutputSchema(schema);

            Object restored = ((ChatRequestEvent) roundTrip(request)).getOutputSchema();

            assertEquals(schema.getClass(), restored.getClass());
            assertEquals(
                    new ObjectMapper().valueToTree(schema),
                    new ObjectMapper().<JsonNode>valueToTree(restored));
        }
    }

    @Test
    public void testActionStateSerializationDeserialization() throws Exception {
        // Create test data
        InputEvent inputEvent = occurrence(new InputEvent("test input"));
        inputEvent.setAttr("testAttr", "testValue");
        MemoryRef reference = MemoryRef.create(MemoryObject.MemoryType.SENSORY, "attachment.path");
        inputEvent.setAttachment("payload", reference);

        OutputEvent outputEvent = occurrence(new OutputEvent("test output"));
        outputEvent.setAttr("outputAttr", 123);

        MemoryUpdate sensoryMemoryUpdate = new MemoryUpdate("sm.test.path", "sm test value");
        MemoryUpdate shortTermMemoryUpdate = new MemoryUpdate("stm.test.path", "stm test value");
        MemoryUpdate objectCreationUpdate = new MemoryUpdate("stm.test.obj", null, true);

        // Create ActionState
        ActionState originalState = new ActionState(inputEvent);
        originalState.addSensoryMemoryUpdate(sensoryMemoryUpdate);
        originalState.addShortTermMemoryUpdate(shortTermMemoryUpdate);
        originalState.addShortTermMemoryUpdate(objectCreationUpdate);
        originalState.addEvent(outputEvent);

        // Serialize
        byte[] serialized = ActionStateSerde.serialize(originalState);
        assertNotNull(serialized);
        assertTrue(serialized.length > 0);

        // Deserialize
        ActionState deserializedState = ActionStateSerde.deserialize(serialized);
        assertNotNull(deserializedState);

        // Verify taskEvent
        assertNotNull(deserializedState.getTaskEvent());
        assertEquals(InputEvent.class, deserializedState.getTaskEvent().getClass());
        InputEvent deserializedInputEvent = (InputEvent) deserializedState.getTaskEvent();
        assertEquals("test input", deserializedInputEvent.getInput());
        assertEquals(inputEvent.getOccurrenceId(), deserializedInputEvent.getOccurrenceId());
        assertEquals(
                outputEvent.getOccurrenceId(),
                deserializedState.getOutputEvents().get(0).getOccurrenceId());
        assertEquals("testValue", deserializedInputEvent.getAttr("testAttr"));
        Object restoredAttachment = deserializedInputEvent.getAttachment("payload");
        assertInstanceOf(MemoryRef.class, restoredAttachment);
        assertEquals(reference, restoredAttachment);
        assertEquals(MemoryObject.MemoryType.SENSORY, ((MemoryRef) restoredAttachment).getType());

        // Verify memoryUpdates
        assertEquals(1, deserializedState.getSensoryMemoryUpdates().size());
        MemoryUpdate deserializedSensoryMemoryUpdate =
                deserializedState.getSensoryMemoryUpdates().get(0);
        assertEquals("sm.test.path", deserializedSensoryMemoryUpdate.getPath());
        assertEquals("sm test value", deserializedSensoryMemoryUpdate.getValue());
        assertFalse(deserializedSensoryMemoryUpdate.isObjectCreation());
        assertEquals(2, deserializedState.getShortTermMemoryUpdates().size());
        MemoryUpdate deserializedShortTermMemoryUpdate =
                deserializedState.getShortTermMemoryUpdates().get(0);
        assertEquals("stm.test.path", deserializedShortTermMemoryUpdate.getPath());
        assertEquals("stm test value", deserializedShortTermMemoryUpdate.getValue());
        assertFalse(deserializedShortTermMemoryUpdate.isObjectCreation());
        MemoryUpdate deserializedObjectCreationUpdate =
                deserializedState.getShortTermMemoryUpdates().get(1);
        assertEquals("stm.test.obj", deserializedObjectCreationUpdate.getPath());
        assertNull(deserializedObjectCreationUpdate.getValue());
        assertTrue(deserializedObjectCreationUpdate.isObjectCreation());

        // Verify outputEvents
        assertEquals(1, deserializedState.getOutputEvents().size());
        Event deserializedOutputEvent = deserializedState.getOutputEvents().get(0);
        assertEquals(OutputEvent.class, deserializedOutputEvent.getClass());
        OutputEvent deserializedOutputEventTyped = (OutputEvent) deserializedOutputEvent;
        assertEquals("test output", deserializedOutputEventTyped.getOutput());
        assertEquals(123, deserializedOutputEventTyped.getAttr("outputAttr"));
    }

    @Test
    public void testLegacyRecordWithoutObjectCreationFieldDefaultsToFalse() throws Exception {
        // Records written before the objectCreation field existed must keep their original
        // replay semantics (value writes). Simulate a legacy record by stripping the field from
        // the serialized JSON before deserializing.
        ActionState originalState = new ActionState(occurrence(new InputEvent("legacy input")));
        originalState.addShortTermMemoryUpdate(new MemoryUpdate("legacy.path", "legacy value"));

        ObjectMapper plainMapper = new ObjectMapper();
        JsonNode root = plainMapper.readTree(ActionStateSerde.serialize(originalState));
        for (JsonNode update : root.get("shortTermMemoryUpdates")) {
            assertTrue(update.has("objectCreation"));
            ((ObjectNode) update).remove("objectCreation");
        }
        byte[] legacyBytes = plainMapper.writeValueAsBytes(root);

        ActionState deserializedState = ActionStateSerde.deserialize(legacyBytes);
        MemoryUpdate legacyUpdate = deserializedState.getShortTermMemoryUpdates().get(0);
        assertEquals("legacy.path", legacyUpdate.getPath());
        assertEquals("legacy value", legacyUpdate.getValue());
        assertFalse(legacyUpdate.isObjectCreation());
    }

    @Test
    public void testActionStateWithNullTaskEvent() throws Exception {
        // Create ActionState with null taskEvent
        ActionState originalState = new ActionState(null, null, null, null, null, false);
        MemoryUpdate memoryUpdate = new MemoryUpdate("test.path", "test value");
        originalState.addShortTermMemoryUpdate(memoryUpdate);
        originalState.addSensoryMemoryUpdate(memoryUpdate);

        // Test serialization/deserialization
        byte[] serialized = ActionStateSerde.serialize(originalState);
        ActionState deserializedState = ActionStateSerde.deserialize(serialized);

        // Verify taskEvent is null
        assertNull(deserializedState.getTaskEvent());

        // Verify other fields
        assertEquals(1, deserializedState.getSensoryMemoryUpdates().size());
        assertEquals(1, deserializedState.getShortTermMemoryUpdates().size());
        assertEquals(0, deserializedState.getOutputEvents().size());
    }

    @Test
    public void testActionStateWithComplexAttributes() throws Exception {
        // Create InputEvent with complex attributes
        InputEvent inputEvent = occurrence(new InputEvent("test input"));
        Map<String, Object> complexMap = new HashMap<>();
        complexMap.put("nested", "value");
        complexMap.put("number", 42);
        inputEvent.setAttr("complexAttr", complexMap);

        ActionState originalState = new ActionState(inputEvent);

        // Test serialization/deserialization
        byte[] serialized = ActionStateSerde.serialize(originalState);
        ActionState deserializedState = ActionStateSerde.deserialize(serialized);

        // Verify complex attributes are preserved
        InputEvent deserializedInputEvent = (InputEvent) deserializedState.getTaskEvent();
        @SuppressWarnings("unchecked")
        Map<String, Object> deserializedComplexAttr =
                (Map<String, Object>) deserializedInputEvent.getAttr("complexAttr");
        assertNotNull(deserializedComplexAttr);
        assertEquals("value", deserializedComplexAttr.get("nested"));
        assertEquals(42, deserializedComplexAttr.get("number"));
    }

    @Test
    public void testActionStateWithCallResults() throws Exception {
        // Create ActionState with call results
        InputEvent inputEvent = occurrence(new InputEvent("test input"));
        ActionState originalState = new ActionState(inputEvent);

        // Add call results
        CallResult result1 = new CallResult("module.func1", "result1".getBytes());
        CallResult result2 = new CallResult("module.func2", null, "exception".getBytes());
        originalState.addCallResult(result1);
        originalState.addCallResult(result2);

        // Test serialization/deserialization
        byte[] serialized = ActionStateSerde.serialize(originalState);
        ActionState deserializedState = ActionStateSerde.deserialize(serialized);

        // Verify call results
        assertEquals(2, deserializedState.getCallResultCount());

        CallResult deserializedResult1 = deserializedState.getCallResult(0);
        assertEquals("module.func1", deserializedResult1.getFunctionId());
        assertArrayEquals("result1".getBytes(), deserializedResult1.getResultPayload());
        assertNull(deserializedResult1.getExceptionPayload());
        assertTrue(deserializedResult1.isSuccess());

        CallResult deserializedResult2 = deserializedState.getCallResult(1);
        assertEquals("module.func2", deserializedResult2.getFunctionId());
        assertNull(deserializedResult2.getResultPayload());
        assertArrayEquals("exception".getBytes(), deserializedResult2.getExceptionPayload());
        assertTrue(deserializedResult2.isFailure());
    }

    @Test
    public void testActionStateWithPendingCallResult() throws Exception {
        InputEvent inputEvent = occurrence(new InputEvent("test input"));
        ActionState originalState = new ActionState(inputEvent);
        originalState.addCallResult(CallResult.pending("module.func"));

        byte[] serialized = ActionStateSerde.serialize(originalState);
        ActionState deserializedState = ActionStateSerde.deserialize(serialized);

        assertEquals(1, deserializedState.getCallResultCount());
        CallResult result = deserializedState.getCallResult(0);
        assertTrue(result.isPending());
        assertNull(result.getResultPayload());
        assertNull(result.getExceptionPayload());
    }

    @Test
    public void testActionStateWithCompletedFlag() throws Exception {
        // Create completed ActionState
        InputEvent inputEvent = occurrence(new InputEvent("test input"));
        List<MemoryUpdate> sensoryUpdates = new ArrayList<>();
        sensoryUpdates.add(new MemoryUpdate("sm.path", "value"));
        List<MemoryUpdate> shortTermUpdates = new ArrayList<>();
        shortTermUpdates.add(new MemoryUpdate("stm.path", "value"));
        List<Event> outputEvents = new ArrayList<>();
        outputEvents.add(occurrence(new OutputEvent("output")));

        // Create with completed = true and empty callResults (simulating markCompleted)
        ActionState originalState =
                new ActionState(
                        inputEvent, sensoryUpdates, shortTermUpdates, outputEvents, null, true);

        // Test serialization/deserialization
        byte[] serialized = ActionStateSerde.serialize(originalState);
        ActionState deserializedState = ActionStateSerde.deserialize(serialized);

        // Verify completed flag
        assertTrue(deserializedState.isCompleted());
        assertEquals(0, deserializedState.getCallResultCount());

        // Verify other fields preserved
        assertEquals(1, deserializedState.getSensoryMemoryUpdates().size());
        assertEquals(1, deserializedState.getShortTermMemoryUpdates().size());
        assertEquals(1, deserializedState.getOutputEvents().size());
    }

    @Test
    public void testActionStateInProgressWithCallResults() throws Exception {
        // Create in-progress ActionState with call results (simulating partial execution)
        InputEvent inputEvent = occurrence(new InputEvent("test input"));
        List<CallResult> callResults = new ArrayList<>();
        callResults.add(new CallResult("func1", "result1".getBytes()));
        callResults.add(new CallResult("func2", "result2".getBytes()));

        ActionState originalState =
                new ActionState(inputEvent, null, null, null, callResults, false);

        // Test serialization/deserialization
        byte[] serialized = ActionStateSerde.serialize(originalState);
        ActionState deserializedState = ActionStateSerde.deserialize(serialized);

        // Verify state
        assertFalse(deserializedState.isCompleted());
        assertEquals(2, deserializedState.getCallResultCount());
        assertTrue(deserializedState.getCallResult(0).matches("func1"));
        assertTrue(deserializedState.getCallResult(1).matches("func2"));
    }

    @Test
    public void testCallResultWithNullPayloads() throws Exception {
        // Test CallResult with null payloads
        InputEvent inputEvent = occurrence(new InputEvent("test"));
        ActionState originalState = new ActionState(inputEvent);
        originalState.addCallResult(new CallResult("func", null, null));

        byte[] serialized = ActionStateSerde.serialize(originalState);
        ActionState deserializedState = ActionStateSerde.deserialize(serialized);

        assertEquals(1, deserializedState.getCallResultCount());
        CallResult result = deserializedState.getCallResult(0);
        assertEquals("func", result.getFunctionId());
        assertNull(result.getResultPayload());
        assertNull(result.getExceptionPayload());
        assertTrue(result.isSuccess());
    }

    @Test
    public void testDeserializeLegacyCallResultWithoutStatus() throws Exception {
        // Legacy JSON sample: unlike current serializer output, CallResult entries do not include
        // `status`.
        String legacySuccessPayload =
                Base64.getEncoder().encodeToString("result".getBytes(StandardCharsets.UTF_8));
        String legacyFailurePayload =
                Base64.getEncoder().encodeToString("exception".getBytes(StandardCharsets.UTF_8));
        String json =
                "{"
                        + "\"taskEvent\":null,"
                        + "\"sensoryMemoryUpdates\":[],"
                        + "\"shortTermMemoryUpdates\":[],"
                        + "\"outputEvents\":[],"
                        + "\"callResults\":["
                        + "{"
                        + "\"functionId\":\"legacy.success\","
                        + "\"resultPayload\":\""
                        + legacySuccessPayload
                        + "\","
                        + "\"exceptionPayload\":null"
                        + "},"
                        + "{"
                        + "\"functionId\":\"legacy.failure\","
                        + "\"resultPayload\":null,"
                        + "\"exceptionPayload\":\""
                        + legacyFailurePayload
                        + "\""
                        + "}"
                        + "],"
                        + "\"completed\":false"
                        + "}";

        ActionState deserializedState =
                ActionStateSerde.deserialize(json.getBytes(StandardCharsets.UTF_8));

        assertEquals(2, deserializedState.getCallResultCount());

        CallResult legacySuccess = deserializedState.getCallResult(0);
        assertTrue(legacySuccess.isSuccess());
        assertArrayEquals(
                "result".getBytes(StandardCharsets.UTF_8), legacySuccess.getResultPayload());

        CallResult legacyFailure = deserializedState.getCallResult(1);
        assertTrue(legacyFailure.isFailure());
        assertArrayEquals(
                "exception".getBytes(StandardCharsets.UTF_8), legacyFailure.getExceptionPayload());
    }

    @Test
    public void testByteArrayMemoryValuePreserved() throws Exception {
        byte[] value = new byte[] {1, 2, 3, 4, 5};
        ActionState originalState = new ActionState(occurrence(new InputEvent("in")));
        originalState.addShortTermMemoryUpdate(new MemoryUpdate("stm.bytes", value));

        ActionState deserializedState =
                ActionStateSerde.deserialize(ActionStateSerde.serialize(originalState));

        Object recovered = deserializedState.getShortTermMemoryUpdates().get(0).getValue();
        assertInstanceOf(byte[].class, recovered);
        assertArrayEquals(value, (byte[]) recovered);
    }

    @Test
    public void testLongMemoryValuePreserved() throws Exception {
        Long value = 42L;
        ActionState originalState = new ActionState(occurrence(new InputEvent("in")));
        originalState.addShortTermMemoryUpdate(new MemoryUpdate("stm.long", value));

        ActionState deserializedState =
                ActionStateSerde.deserialize(ActionStateSerde.serialize(originalState));

        Object recovered = deserializedState.getShortTermMemoryUpdates().get(0).getValue();
        assertInstanceOf(Long.class, recovered);
        assertEquals(42L, recovered);
    }

    @Test
    public void testNestedCollectionMemoryValuePreserved() throws Exception {
        byte[] nestedBytes = new byte[] {9, 8, 7};
        List<Object> innerList = new ArrayList<>();
        innerList.add(nestedBytes);
        innerList.add(7L);
        Map<String, Object> value = new HashMap<>();
        value.put("items", innerList);

        ActionState originalState = new ActionState(occurrence(new InputEvent("in")));
        originalState.addShortTermMemoryUpdate(new MemoryUpdate("stm.nested", value));

        ActionState deserializedState =
                ActionStateSerde.deserialize(ActionStateSerde.serialize(originalState));

        Object recovered = deserializedState.getShortTermMemoryUpdates().get(0).getValue();
        assertInstanceOf(Map.class, recovered);
        @SuppressWarnings("unchecked")
        List<Object> recoveredList = (List<Object>) ((Map<String, Object>) recovered).get("items");
        assertInstanceOf(byte[].class, recoveredList.get(0));
        assertArrayEquals(nestedBytes, (byte[]) recoveredList.get(0));
        assertInstanceOf(Long.class, recoveredList.get(1));
        assertEquals(7L, recoveredList.get(1));
    }

    @Test
    public void testPojoMemoryValuePreserved() throws Exception {
        MemoryValuePojo value = new MemoryValuePojo("hello", 99);
        ActionState originalState = new ActionState(occurrence(new InputEvent("in")));
        originalState.addShortTermMemoryUpdate(new MemoryUpdate("stm.pojo", value));

        ActionState deserializedState =
                ActionStateSerde.deserialize(ActionStateSerde.serialize(originalState));

        Object recovered = deserializedState.getShortTermMemoryUpdates().get(0).getValue();
        assertInstanceOf(MemoryValuePojo.class, recovered);
        assertEquals(value, recovered);
    }

    @Test
    public void testNullMemoryValuePreserved() throws Exception {
        ActionState originalState = new ActionState(occurrence(new InputEvent("in")));
        originalState.addShortTermMemoryUpdate(new MemoryUpdate("stm.null", null));

        ActionState deserializedState =
                ActionStateSerde.deserialize(ActionStateSerde.serialize(originalState));

        assertEquals(1, deserializedState.getShortTermMemoryUpdates().size());
        assertNull(deserializedState.getShortTermMemoryUpdates().get(0).getValue());
    }

    @Test
    public void testNonEnvelopeMemoryValueRejected() throws Exception {
        ActionState originalState = new ActionState(occurrence(new InputEvent("in")));
        originalState.addShortTermMemoryUpdate(new MemoryUpdate("stm.raw", "some value"));

        byte[] serialized = ActionStateSerde.serialize(originalState);
        String json = new String(serialized, StandardCharsets.UTF_8);
        // Replace the whole envelope object with a bare JSON value, as a legacy pre-envelope
        // journal would have stored it.
        int start = json.indexOf("{\"serde\":");
        int end = json.indexOf('}', start) + 1;
        byte[] patched =
                (json.substring(0, start) + "\"some value\"" + json.substring(end))
                        .getBytes(StandardCharsets.UTF_8);

        assertThrows(RuntimeException.class, () -> ActionStateSerde.deserialize(patched));
    }

    @Test
    public void testUnknownEnvelopeVersionRejected() throws Exception {
        ActionState originalState = new ActionState(occurrence(new InputEvent("in")));
        originalState.addShortTermMemoryUpdate(new MemoryUpdate("stm.version", "some value"));

        byte[] serialized = ActionStateSerde.serialize(originalState);
        String json = new String(serialized, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"version\":1"));
        byte[] patched =
                json.replace("\"version\":1", "\"version\":2").getBytes(StandardCharsets.UTF_8);

        assertThrows(RuntimeException.class, () -> ActionStateSerde.deserialize(patched));
    }

    @Test
    public void testMemoryEventsSurviveActionStateRoundTrip() throws Exception {
        ActionState state = new ActionState(occurrence(new InputEvent("test input")));
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("bytes", new byte[] {1, 2, 3});
        value.put("pojo", new ObservationValuePojo("hello", 7));
        state.addEvent(new ShortTermWriteEvent("user-42", value));
        state.addEvent(new AgentRunBeginEvent("user-42", value));

        MemoryEvent liveMemory = (MemoryEvent) state.getOutputEvents().get(0);
        AgentRunBeginEvent liveRunBegin = (AgentRunBeginEvent) state.getOutputEvents().get(1);

        ActionState restored = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));

        assertEquals(2, restored.getOutputEvents().size());
        MemoryEvent memory = (MemoryEvent) restored.getOutputEvents().get(0);
        AgentRunBeginEvent runBegin = (AgentRunBeginEvent) restored.getOutputEvents().get(1);

        assertEquals(liveMemory.getValue(), memory.getValue());
        assertEquals(liveRunBegin.getValue(), runBegin.getValue());
        assertEquals("AQID", memory.getValue().get("bytes"));
        assertEquals(Map.of("name", "hello", "count", 7), memory.getValue().get("pojo"));
        assertEquals("AQID", runBegin.getValue().get("bytes"));
        assertEquals(Map.of("name", "hello", "count", 7), runBegin.getValue().get("pojo"));
    }

    public static class ObservationValuePojo {
        private final String name;
        private final int count;

        public ObservationValuePojo(String name, int count) {
            this.name = name;
            this.count = count;
        }

        public String getName() {
            return name;
        }

        public int getCount() {
            return count;
        }
    }

    /** Serializable POJO used to verify Kryo preserves user types across durable recovery. */
    public static class MemoryValuePojo implements java.io.Serializable {
        private String name;
        private int count;

        public MemoryValuePojo() {}

        public MemoryValuePojo(String name, int count) {
            this.name = name;
            this.count = count;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof MemoryValuePojo)) {
                return false;
            }
            MemoryValuePojo that = (MemoryValuePojo) o;
            return count == that.count && java.util.Objects.equals(name, that.name);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(name, count);
        }
    }

    @Test
    void nullOutputSurvivesRoundTrip() {
        assertNull(roundTripOutput(null));
    }

    @Test
    void outputWithUnknownEnvelopeVersionIsRejected() {
        ActionState state = new ActionState(new InputEvent(1L));
        state.addEvent(new OutputEvent("a"));
        String json = new String(ActionStateSerde.serialize(state), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"version\":1"));
        byte[] unknown =
                json.replace("\"version\":1", "\"version\":2").getBytes(StandardCharsets.UTF_8);

        assertThrows(RuntimeException.class, () -> ActionStateSerde.deserialize(unknown));
    }

    @Test
    void structuredOutputKeepsItsType() {
        ChatResponseEvent response =
                ChatResponseEvent.success(
                                UUID.randomUUID(), new ChatResult(ChatMessage.assistant("hi")))
                        .withUserContext(Map.of("structured_output", "user data"))
                        .withStructuredOutput(Row.of(7L, "x"));
        ActionState state = new ActionState(new InputEvent(1L));
        state.addEvent(response);
        byte[] saved = ActionStateSerde.serialize(state);

        ChatResponseEvent restored =
                (ChatResponseEvent) ActionStateSerde.deserialize(saved).getOutputEvents().get(0);
        assertEquals(Row.of(7L, "x"), restored.getStructuredOutput());
        assertEquals("hi", restored.getResponse().getText());
        assertEquals(response.getRequestId(), restored.getRequestId());
        assertEquals(response.getUserContext(), restored.getUserContext());
        assertEquals(Row.of(7L, "x"), response.getStructuredOutput());
    }

    @Test
    void chatResponseWithoutStructuredOutputSurvivesRoundTrip() {
        ActionState state = new ActionState(new InputEvent(1L));
        state.addEvent(ChatResponseEvent.failed(UUID.randomUUID(), "boom"));

        ChatResponseEvent restored =
                (ChatResponseEvent)
                        ActionStateSerde.deserialize(ActionStateSerde.serialize(state))
                                .getOutputEvents()
                                .get(0);
        assertNull(restored.getStructuredOutput());
        assertEquals("boom", restored.getError());
    }

    /** Every registered built-in event, with the values its optional attributes can hold. */
    static List<Event> builtInEvents() {
        UUID id = UUID.randomUUID();
        Map<String, Object> data = new HashMap<>();
        data.put("price", new BigDecimal("1.10"));
        data.put("items", new ArrayList<>(List.of(1L, "two")));
        // Flink 1.20 cannot restore an immutable map, so events must not store these as they are.
        // Message blocks do keep the given map, whose creator has to pass a mutable one.
        Map<String, Object> immutable = Map.copyOf(data);
        ToolCallBlock call = new ToolCallBlock("call-1", "tool", data);
        ChatMessage assistant =
                ChatMessage.assistant(
                                List.of(new ReasoningBlock("why", data), new TextBlock("hi"), call))
                        .withMetadata(data);
        ChatMessage toolResult =
                new ChatMessage(
                        MessageRole.TOOL,
                        List.of(
                                new ToolResultBlock(
                                        "call-1", List.of(new TextBlock("r")), false, data)));
        TokenUsage usage = new TokenUsage(1L, 2L, Map.of("cached", 1L), Map.of("reasoning", 1L));
        ChatResult chatResult = new ChatResult(assistant, "model", "r-1", usage, "stop", data);
        DecisionRequest decision =
                new DecisionRequest(
                        Map.of("notes", List.of("first")),
                        Map.of(
                                "ok", DecisionRequest.Question.predicate("OK?"),
                                "route",
                                        DecisionRequest.Question.choice(
                                                Map.of("a", "first", "b", List.of("second")),
                                                "Route?"),
                                "level",
                                        DecisionRequest.Question.score(
                                                List.of("low", Map.of("label", "high")),
                                                "Level?")));
        DecisionResult decided =
                new DecisionResult(
                        Map.of(
                                "ok", new DecisionResult.PredicateAnswer(0.9),
                                "route",
                                        new DecisionResult.ChoiceAnswer(
                                                "a", Map.of("a", 0.8, "b", 0.2), 0.7),
                                "level",
                                        new DecisionResult.ScoreAnswer(
                                                0.75,
                                                Map.of(0, 0.25, 1, 0.75),
                                                Map.of(0, "low", 1, "high"),
                                                null),
                                "hidden", new DecisionResult.RefusalAnswer("no")),
                        "model",
                        new DecisionResult.TokenUsage(42L, null, null),
                        immutable);
        return List.of(
                new InputEvent(data),
                new OutputEvent(data),
                new ChatRequestEvent(
                        "model", List.of(ChatMessage.user("hi"), assistant, toolResult)),
                new ChatRequestEvent("model", List.of(ChatMessage.user("hi")))
                        .withPromptArgs(immutable)
                        .withOutputSchema(String.class)
                        .withUserContext(immutable)
                        .withBudget(
                                ReActLoopBudget.builder().maxTime(Duration.ofSeconds(1)).build())
                        .withContextManagement(ContextManagementPolicy.disabled()),
                ChatResponseEvent.success(id, chatResult)
                        .withUserContext(immutable)
                        .withStructuredOutput(Row.of(7L, "x")),
                ChatResponseEvent.failed(id, "boom"),
                new DecisionRequestEvent("model", decision)
                        .withRequestParams(Map.of("timeout", 4.0))
                        .withUserContext(immutable),
                DecisionResponseEvent.success(id, decided).withUserContext(immutable),
                DecisionResponseEvent.failed(id, "boom"),
                new ToolRequestEvent("model", List.of(call))
                        .withChatRequestId(id)
                        .withUserContext(immutable),
                new ToolResponseEvent(
                                id,
                                Map.of(
                                        "call-1", ToolResponse.text("result"),
                                        "call-2", ToolResponse.error("boom")),
                                Map.of("call-1", true, "call-2", false),
                                Map.of("call-2", "boom"))
                        .withChatRequestId(id)
                        .withUserContext(immutable),
                new ContextRetrievalRequestEvent("query", "store").withUserContext(immutable),
                new ContextRetrievalResponseEvent(
                                id,
                                "query",
                                List.of(
                                        new Document(
                                                "content",
                                                immutable,
                                                "doc-1",
                                                new float[] {0.5f},
                                                0.9f)))
                        .withUserContext(immutable),
                new ModelRoutingEvent(id, "router", List.of("a", "b"), "a", "rule", true)
                        .withReason("cheap")
                        .withMetadata(immutable),
                new AgentRunBeginEvent("key", immutable),
                new ShortTermWriteEvent("key", immutable),
                new ShortTermReadEvent("key", immutable),
                new SensoryWriteEvent("key", immutable),
                new SensoryReadEvent("key", immutable),
                new LongTermUpdateEvent("key", immutable).withClearedSets(List.of("set")),
                new LongTermGetEvent("key", immutable),
                new LongTermSearchEvent("key", immutable));
    }

    @Test
    void builtInEventSamplesCoverEveryType() {
        assertEquals(
                new HashSet<>(EventType.allConstants().values()),
                builtInEvents().stream().map(Event::getType).collect(Collectors.toSet()));
    }

    @ParameterizedTest
    @MethodSource("builtInEvents")
    void builtInEventKeepsItsAttributeTypesAndKey(Event event) throws Exception {
        event.setOccurrenceId("occurrence");
        Event restored = roundTrip(event);

        assertEquals(event.getClass(), restored.getClass());
        assertEquals(event.getId(), restored.getId());
        assertEquals(attributeTypes(event), attributeTypes(restored));
        assertEquals(keyOf(event), keyOf(restored));
    }

    /** Jackson refuses to read strings above 20 million characters by default. */
    @Test
    void largeAttributeSurvivesRoundTrip() {
        String media = "x".repeat(16_000_000);

        assertEquals(media, roundTrip(new Event("media", Map.of("data", media))).getAttr("data"));
    }

    /** A user-defined event that lets Jackson restore it, as the event docs describe. */
    public static class OrderEvent extends Event {
        public OrderEvent(BigDecimal total) {
            super("order");
            setAttr("total", total);
        }

        @JsonCreator
        public OrderEvent(
                @JsonProperty("id") UUID id,
                @JsonProperty("attributes") Map<String, Object> attributes) {
            super(id, "order", attributes);
        }
    }

    @Test
    void customEventKeepsItsAttributeTypes() {
        Event restored = roundTrip(new OrderEvent(new BigDecimal("1.10")));

        assertInstanceOf(OrderEvent.class, restored);
        assertEquals(new BigDecimal("1.10"), restored.getAttr("total"));
    }

    @Test
    void toolResponsesKeepTheirOrderAndOptionalAttributes() {
        Map<String, ToolResponse> responses = new LinkedHashMap<>();
        for (String id : List.of("c", "a", "b")) {
            responses.put(id, ToolResponse.text(id));
        }
        ToolResponseEvent event = new ToolResponseEvent(UUID.randomUUID(), responses, null, null);

        ToolResponseEvent restored = (ToolResponseEvent) roundTrip(event);

        List<String> order = new ArrayList<>(responses.keySet());
        assertEquals(order, new ArrayList<>(event.getResponses().keySet()));
        assertEquals(order, new ArrayList<>(restored.getResponses().keySet()));
        assertNull(restored.getSuccess());
        assertNull(restored.getError());
    }

    @Test
    void mutableCollectionsKeepTheirTypeAndOrder() {
        List<Integer> values = List.of(3, 1, 2);
        for (Collection<Integer> collection :
                List.of(
                        new LinkedHashSet<>(values),
                        new ArrayDeque<>(values),
                        new Vector<>(values))) {
            Object restored =
                    roundTrip(new Event("step", Map.of("value", collection))).getAttr("value");

            assertEquals(collection.getClass(), restored.getClass());
            assertEquals(values, new ArrayList<>((Collection<?>) restored));
        }
    }

    private static Map<String, Object> attributeTypes(Event event) {
        Map<String, Object> types = new HashMap<>();
        event.getAttributes()
                .forEach((name, value) -> types.put(name, value == null ? null : value.getClass()));
        return types;
    }

    private static String keyOf(Event event) throws Exception {
        return ActionStateTestUtils.generateKey("key", 1L, new NoOpAction("action"), event, 128);
    }

    /**
     * Restores the event as an action output, after checking that it also restores as a trigger.
     */
    private static Event roundTrip(Event event) {
        ActionState state = new ActionState(event);
        state.addEvent(event);
        ActionState restored = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));
        assertEquals(event.getClass(), restored.getTaskEvent().getClass());
        return restored.getOutputEvents().get(0);
    }

    private static Object roundTripOutput(Object output) {
        ActionState state = new ActionState(new InputEvent(1L));
        state.addEvent(new OutputEvent(output));
        ActionState restored = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));
        return ((OutputEvent) restored.getOutputEvents().get(0)).getOutput();
    }

    @Test
    public void testKafkaSederDelegatesToActionStateSerde() throws Exception {
        InputEvent inputEvent = occurrence(new InputEvent("test delegation"));
        ActionState originalState = new ActionState(inputEvent);

        // Serialize via ActionStateSerde, deserialize via Kafka seder (and vice versa)
        ActionStateKafkaSeder kafkaSeder = new ActionStateKafkaSeder();

        byte[] serializedBySerde = ActionStateSerde.serialize(originalState);
        byte[] serializedByKafka = kafkaSeder.serialize("test-topic", originalState);

        ActionState fromSerde = ActionStateSerde.deserialize(serializedByKafka);
        ActionState fromKafka = kafkaSeder.deserialize("test-topic", serializedBySerde);

        // Both should produce identical results
        assertArrayEquals(serializedBySerde, serializedByKafka);
        assertEquals(
                ((InputEvent) fromSerde.getTaskEvent()).getInput(),
                ((InputEvent) fromKafka.getTaskEvent()).getInput());

        // Kafka seder should handle nulls
        assertNull(kafkaSeder.serialize("test-topic", null));
        assertNull(kafkaSeder.deserialize("test-topic", null));
    }

    @Test
    public void testBuiltInEventSerDeRoundTrip() throws Exception {
        ChatMessage msg = new ChatMessage(MessageRole.USER, "hello");
        UUID requestId = UUID.randomUUID();
        Document doc = new Document("doc content", Map.of("source", "unit-test"), "doc-1");

        // Built-in events are persisted both as the triggering taskEvent and as
        // outputEvents; cover both paths.
        ActionState originalState = new ActionState(new ChatRequestEvent("myModel", List.of(msg)));
        originalState.addEvent(new ChatRequestEvent("myModel", List.of(msg)));
        originalState.addEvent(
                ChatResponseEvent.success(
                        requestId,
                        new org.apache.flink.agents.api.chat.messages.ChatResult(
                                ChatMessage.assistant(List.of(new TextBlock("hello"))))));
        originalState.addEvent(
                new ToolRequestEvent(
                        "myModel",
                        List.of(
                                new org.apache.flink.agents.api.chat.messages.ToolCallBlock(
                                        "call-1", "myTool", Map.of()))));
        originalState.addEvent(
                new ToolResponseEvent(
                        requestId,
                        Map.of("call-1", ToolResponse.text("result")),
                        Map.of("call-1", true),
                        Map.of()));
        originalState.addEvent(
                new ContextRetrievalRequestEvent("query text", "myVectorStore").withMaxResults(5));
        originalState.addEvent(
                new ContextRetrievalResponseEvent(requestId, "query text", List.of(doc)));

        byte[] serialized = ActionStateSerde.serialize(originalState);
        ActionState deserializedState = ActionStateSerde.deserialize(serialized);

        assertEquals(ChatRequestEvent.class, deserializedState.getTaskEvent().getClass());

        List<Event> outputEvents = deserializedState.getOutputEvents();
        assertEquals(6, outputEvents.size());
        assertEquals(ChatRequestEvent.class, outputEvents.get(0).getClass());
        assertEquals(ChatResponseEvent.class, outputEvents.get(1).getClass());
        assertEquals(ToolRequestEvent.class, outputEvents.get(2).getClass());
        assertEquals(ToolResponseEvent.class, outputEvents.get(3).getClass());
        assertEquals(ContextRetrievalRequestEvent.class, outputEvents.get(4).getClass());
        assertEquals(ContextRetrievalResponseEvent.class, outputEvents.get(5).getClass());

        // Typed getters must return typed values directly on the deserialized events.
        ChatRequestEvent chatRequest = (ChatRequestEvent) outputEvents.get(0);
        assertEquals("hello", chatRequest.getMessages().get(0).getText());
        assertEquals(MessageRole.USER, chatRequest.getMessages().get(0).getRole());

        ChatResponseEvent chatResponse = (ChatResponseEvent) outputEvents.get(1);
        assertEquals(requestId, chatResponse.getRequestId());
        assertEquals("hello", chatResponse.getResponse().getText());

        ToolResponseEvent toolResponse = (ToolResponseEvent) outputEvents.get(3);
        assertEquals(requestId, toolResponse.getRequestId());
        assertEquals("result", toolResponse.getResponses().get("call-1").getText());

        ContextRetrievalResponseEvent retrievalResponse =
                (ContextRetrievalResponseEvent) outputEvents.get(5);
        assertEquals(requestId, retrievalResponse.getRequestId());
        assertEquals("doc content", retrievalResponse.getDocuments().get(0).getContent());
        assertEquals("doc-1", retrievalResponse.getDocuments().get(0).getId());
    }

    @Test
    void testToolEventsKeepTheirChatRequestIdAsUuidAcrossSerde() throws Exception {
        UUID chatRequestId = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        org.apache.flink.agents.api.chat.messages.ToolCallBlock call =
                new org.apache.flink.agents.api.chat.messages.ToolCallBlock(
                        "call-1", "myTool", Map.of());
        ToolRequestEvent withId =
                new ToolRequestEvent("myModel", List.of(call)).withChatRequestId(chatRequestId);

        // The tool Action's trigger is the request; its outputs are the response and a direct one.
        ActionState originalState = new ActionState(withId);
        originalState.addEvent(
                new ToolResponseEvent(
                                requestId,
                                Map.of("call-1", ToolResponse.text("result")),
                                Map.of("call-1", true),
                                Map.of())
                        .withChatRequestId(chatRequestId));
        originalState.addEvent(
                new ToolResponseEvent(
                        requestId,
                        Map.of("call-1", ToolResponse.text("result")),
                        Map.of("call-1", true),
                        Map.of()));
        originalState.addEvent(
                new ToolRequestEvent("myModel", List.of(call))
                        .withChatRequestId(chatRequestId)
                        .withChatRequestId(null));

        ActionState restored =
                ActionStateSerde.deserialize(ActionStateSerde.serialize(originalState));

        ToolRequestEvent restoredTrigger = (ToolRequestEvent) restored.getTaskEvent();
        assertEquals(withId.getId(), restoredTrigger.getId());
        assertEquals(chatRequestId, restoredTrigger.getChatRequestId());
        assertEquals(chatRequestId, restoredTrigger.getAttr("chat_request_id"));
        List<Event> outputs = restored.getOutputEvents();
        assertEquals(chatRequestId, ((ToolResponseEvent) outputs.get(0)).getChatRequestId());
        assertEquals(
                chatRequestId, ((ToolResponseEvent) outputs.get(0)).getAttr("chat_request_id"));
        ToolResponseEvent direct = (ToolResponseEvent) outputs.get(1);
        assertNull(direct.getChatRequestId());
        assertFalse(direct.getAttributes().containsKey("chat_request_id"));
        ToolRequestEvent cleared = (ToolRequestEvent) outputs.get(2);
        assertNull(cleared.getChatRequestId());
        assertFalse(cleared.getAttributes().containsKey("chat_request_id"));
    }

    @Test
    void testChatMessageWithMediaBlocksRoundTrip() throws Exception {
        // Content blocks are polymorphic Jackson types; the durable-execution path must
        // round-trip them without interference from the serde's own type handling.
        ChatMessage mixed =
                new ChatMessage(
                        MessageRole.USER,
                        java.util.List.of(
                                TextBlock.of("look at this"),
                                ImageBlock.fromBase64("image/png", "aGk=")));
        ActionState state = new ActionState(new ChatRequestEvent("m", java.util.List.of(mixed)));

        ActionState restored = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));

        ChatMessage restoredMessage =
                ((ChatRequestEvent) restored.getTaskEvent()).getMessages().get(0);
        assertEquals(mixed, restoredMessage);
        assertEquals("look at this", restoredMessage.getText());
        assertEquals(ImageBlock.class, restoredMessage.getBlocks().get(1).getClass());
    }

    @Test
    void failedChatResponseSurvivesActionStateRecovery() throws Exception {
        UUID requestId = UUID.randomUUID();
        ChatResponseEvent response =
                ChatResponseEvent.failed(requestId, "TimeoutException: timed out")
                        .withRetryCount(2)
                        .withTotalRetryWaitMs(3);
        ActionState state = new ActionState(response);
        state.addEvent(response);
        ActionState recovered = ActionStateSerde.deserialize(ActionStateSerde.serialize(state));
        for (Event event : List.of(recovered.getTaskEvent(), recovered.getOutputEvents().get(0))) {
            ChatResponseEvent restored = ChatResponseEvent.fromEvent(event);
            assertEquals(requestId, restored.getRequestId());
            assertEquals("TimeoutException: timed out", restored.getError());
            assertThrows(ChatResponseEvent.ChatResponseException.class, restored::getResponse);
        }
    }
}
