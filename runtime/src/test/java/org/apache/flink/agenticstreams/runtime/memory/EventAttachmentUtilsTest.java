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
package org.apache.flink.agenticstreams.runtime.memory;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.chat.messages.ChatResult;
import org.apache.flink.agenticstreams.api.configuration.ReadableConfiguration;
import org.apache.flink.agenticstreams.api.context.AsyncFuture;
import org.apache.flink.agenticstreams.api.context.DurableCallable;
import org.apache.flink.agenticstreams.api.context.DurableFuture;
import org.apache.flink.agenticstreams.api.context.MemoryObject;
import org.apache.flink.agenticstreams.api.context.MemoryRef;
import org.apache.flink.agenticstreams.api.context.Outcome;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.context.TimerMode;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.api.memory.BaseLongTermMemory;
import org.apache.flink.agenticstreams.api.metrics.FlinkAgentsMetricGroup;
import org.apache.flink.agenticstreams.api.resource.Resource;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.agenticstreams.api.subagent.SubagentFuture;
import org.apache.flink.agenticstreams.api.subagent.SubagentSetup;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.common.typeutils.TypeSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventAttachmentUtilsTest {

    private MemoryObject sensoryMemory;
    private RunnerContext context;
    private TypeSerializer<Event> eventSerializer;

    @BeforeEach
    void setUp() throws Exception {
        sensoryMemory =
                new MemoryObjectImpl(
                        MemoryObject.MemoryType.SENSORY,
                        new CachedMemoryStore(new ForTestMemoryMapState<>()),
                        MemoryObjectImpl.ROOT_KEY,
                        new LinkedList<>());
        context = new MockRunnerContext(sensoryMemory);
        eventSerializer =
                TypeInformation.of(Event.class)
                        .createSerializer(new ExecutionConfig().getSerializerConfig());
    }

    @Test
    void storesEventAttachments() throws Exception {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = Map.of("value", "original");
        Event event =
                new Event(
                        eventId,
                        "AttachmentStep",
                        Map.of(),
                        new HashMap<>(Map.of("payload", payload)));

        EventAttachmentUtils.storeEventAttachments(event, context);

        Object attachment = event.getAttachment("payload");
        assertTrue(attachment instanceof MemoryRef);
        MemoryRef reference = (MemoryRef) attachment;
        assertEquals(
                EventAttachmentUtils.buildAttachmentPath(eventId, "payload"), reference.getPath());
        assertEquals(payload, sensoryMemory.get(reference).getValue());
    }

    @Test
    void storesAttachmentsFromImmutableMap() throws Exception {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = Map.of("value", "original");
        Map<String, Object> attachments = Map.of("payload", payload);
        Event event = new Event(eventId, "AttachmentStep", Map.of(), attachments);

        EventAttachmentUtils.storeEventAttachments(event, context);

        assertTrue(event.getAttachment("payload") instanceof MemoryRef);
        assertEquals(payload, attachments.get("payload"));
    }

    @Test
    void rejectsNonSensoryMemoryReferencesWhenStoringAttachments() {
        Event event =
                new Event(
                        UUID.randomUUID(),
                        "AttachmentStep",
                        Map.of(),
                        new HashMap<>(
                                Map.of(
                                        "payload",
                                        MemoryRef.create(
                                                MemoryObject.MemoryType.SHORT_TERM,
                                                "attachment.path"))));

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> EventAttachmentUtils.storeEventAttachments(event, context));

        assertTrue(
                error.getMessage()
                        .startsWith("Event attachments must use sensory memory references:"));
    }

    @Test
    void rejectsOutputEventAttachmentsBeforeStoringThem() throws Exception {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> attachments =
                Map.of("zeta", Map.of("value", 2), "alpha", Map.of("value", 1));
        Event event =
                new Event(
                        eventId,
                        OutputEvent.EVENT_TYPE,
                        Map.of("output", "result"),
                        new HashMap<>(attachments));

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> EventAttachmentUtils.storeEventAttachments(event, context));

        assertTrue(error.getMessage().startsWith("Output events cannot carry attachments:"));
    }

    @Test
    void loadsEventAttachments() throws Exception {
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = Map.of("value", "original");
        MemoryRef reference =
                sensoryMemory.set(
                        EventAttachmentUtils.buildAttachmentPath(eventId, "payload"), payload);
        Event event =
                new Event(
                        eventId,
                        "AttachmentStep",
                        Map.of(),
                        new HashMap<>(Map.of("payload", reference)));

        Event actionEvent =
                EventAttachmentUtils.loadEventAttachments(event, context, eventSerializer);

        assertNotSame(event, actionEvent);
        assertNotSame(event.getAttachments(), actionEvent.getAttachments());
        assertEquals(payload, actionEvent.getAttachment("payload"));
        assertSame(reference, event.getAttachment("payload"));
    }

    @Test
    void rejectsMissingEventAttachment() {
        Event event = new Event("AttachmentStep");
        event.setAttachment(
                "payload", MemoryRef.create(MemoryObject.MemoryType.SENSORY, "missing.attachment"));

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                EventAttachmentUtils.loadEventAttachments(
                                        event, context, eventSerializer));

        assertTrue(
                error.getMessage()
                        .startsWith("Event attachment does not exist in sensory memory:"));
    }

    @Test
    void loadsNullEventAttachment() throws Exception {
        UUID eventId = UUID.randomUUID();
        MemoryRef reference =
                sensoryMemory.set(
                        EventAttachmentUtils.buildAttachmentPath(eventId, "payload"), null);
        Map<String, Object> attachments = new HashMap<>();
        attachments.put("payload", reference);
        Event event = new Event(eventId, "AttachmentStep", Map.of(), attachments);

        Event actionEvent =
                EventAttachmentUtils.loadEventAttachments(event, context, eventSerializer);

        assertNull(actionEvent.getAttachment("payload"));
    }

    @Test
    void returnsOriginalEventWhenNoReferencesNeedResolution() throws Exception {
        Event event = new Event("AttachmentStep", Map.of("value", "original"));
        event.setAttachment("payload", Map.of("value", "inline"));

        Event actionEvent =
                EventAttachmentUtils.loadEventAttachments(event, context, eventSerializer);

        assertSame(event, actionEvent);
    }

    @Test
    void buildsAttachmentPath() {
        UUID eventId = UUID.fromString("00000000-0000-0000-0000-000000000001");

        String path = EventAttachmentUtils.buildAttachmentPath(eventId, "payload");

        assertEquals(
                "__event_attachments__."
                        + eventId
                        + ".239f59ed55e737c77147cf55ad0c1b030b6d7ee748a7426952f9b852d5a935e5",
                path);
    }

    /** Mock RunnerContext for testing resolve(). */
    static class MockRunnerContext implements RunnerContext {
        private final MemoryObject memoryObject;

        MockRunnerContext(MemoryObject memoryObject) {
            this.memoryObject = memoryObject;
        }

        @Override
        public DurableFuture<ChatResult> chat(ChatRequestEvent request) {
            throw new UnsupportedOperationException("Chat is not supported by this test context.");
        }

        @Override
        public SubagentFuture submitSubagent(
                SubagentSetup setup, Object prompt, String sessionId, String callId) {
            throw new UnsupportedOperationException(
                    "Sub-agents are not supported by this test context.");
        }

        @Override
        public boolean hasResource(String name, ResourceType type) {
            return false;
        }

        @Override
        public MemoryObject getShortTermMemory() {
            return null;
        }

        @Override
        public BaseLongTermMemory getLongTermMemory() throws Exception {
            return null;
        }

        @Override
        public MemoryObject getSensoryMemory() {
            return memoryObject;
        }

        @Override
        public void registerTimer(String timerId, Duration delay, Event event, TimerMode mode) {
            throw new UnsupportedOperationException(
                    "Timers are not supported by this test context.");
        }

        @Override
        public void registerTimerAt(String timerId, Instant deadline, Event event, TimerMode mode) {
            throw new UnsupportedOperationException(
                    "Timers are not supported by this test context.");
        }

        @Override
        public void registerEventTimeTimer(String timerId, Instant timestamp, Event event) {
            throw new UnsupportedOperationException(
                    "Timers are not supported in this test context");
        }

        @Override
        public void cancelTimer(String timerId) {
            throw new UnsupportedOperationException(
                    "Timers are not supported by this test context.");
        }

        @Override
        public void sendEvent(org.apache.flink.agenticstreams.api.Event event) {}

        @Override
        public FlinkAgentsMetricGroup getAgentMetricGroup() {
            return null;
        }

        @Override
        public FlinkAgentsMetricGroup getActionMetricGroup() {
            return null;
        }

        @Override
        public Resource getResource(String name, ResourceType type) throws Exception {
            return null;
        }

        @Override
        public ReadableConfiguration getConfig() {
            return null;
        }

        @Override
        public Map<String, Object> getActionConfig() {
            return Map.of();
        }

        @Override
        public Object getActionConfigValue(String key) {
            return null;
        }

        @Override
        public <T> T durableExecute(DurableCallable<T> callable) throws Exception {
            return callable.call();
        }

        @Override
        public <T> AsyncFuture<T> executeAsync(java.util.concurrent.Callable<T> callable) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> DurableFuture<T> durableExecuteAsync(DurableCallable<T> callable) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> AsyncFuture<List<Outcome<T>>> gather(List<? extends AsyncFuture<T>> futures) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() throws Exception {}
    }
}
