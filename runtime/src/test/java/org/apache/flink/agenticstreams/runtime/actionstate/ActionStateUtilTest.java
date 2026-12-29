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
package org.apache.flink.agenticstreams.runtime.actionstate;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonValue;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.agents.ReActLoopBudget;
import org.apache.flink.agenticstreams.api.chat.messages.ChatMessage;
import org.apache.flink.agenticstreams.api.event.ChatRequestEvent;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.flink.agenticstreams.runtime.subgraph.SubgraphEvent;
import org.apache.flink.agenticstreams.runtime.utils.RuntimeIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.KEY_SERIALIZER;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.createKeyEncoder;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.createKeySerializer;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.generateKey;
import static org.apache.flink.agenticstreams.runtime.utils.TestEvents.occurrence;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Test class for {@link ActionStateUtil}. */
public class ActionStateUtilTest {

    private static final int MAX_PARALLELISM = 128;

    @Test
    void timeBudgetSurvivesSerialization() throws Exception {
        var budget = ReActLoopBudget.builder().maxTime(Duration.ofMillis(60001)).build();
        var request =
                new ChatRequestEvent("model", List.of(ChatMessage.user("hi"))).withBudget(budget);
        occurrence(request);
        var action = new NoOpAction("chat");
        var restored =
                ChatRequestEvent.fromEvent(
                        ActionStateSerde.deserialize(
                                        ActionStateSerde.serialize(new ActionState(request)))
                                .getTaskEvent());
        assertEquals(
                generateKey("key", 1L, action, request, MAX_PARALLELISM),
                generateKey("key", 1L, action, restored, MAX_PARALLELISM));
    }

    @Test
    public void testGenerateKeyConsistency() throws Exception {
        // Create test data
        Object key = "consistency-test";
        Action action = new NoOpAction("consistency-action");
        InputEvent inputEvent = occurrence(new InputEvent("same-input"));
        InputEvent inputEvent2 = occurrence(new InputEvent("same-input"));

        // Generate keys multiple times
        String key1 = generateKey(key, 1, action, inputEvent, MAX_PARALLELISM);
        String key2 = generateKey(key, 1, action, inputEvent2, MAX_PARALLELISM);

        // Keys should be the same for the same input
        assertEquals(key1, key2);
    }

    @Test
    public void testMissingOccurrenceIdIsRejected() {
        Event event = new Event("work");
        assertThrows(
                NullPointerException.class,
                () -> generateKey("key", 1L, new NoOpAction("work"), event, MAX_PARALLELISM));
    }

    @Test
    public void testDistinctEventOccurrencesWithOccurrenceIdDoNotCollide() throws Exception {
        Object businessKey = "key";
        Action action = new NoOpAction("work-action");
        Event first = occurrence(new Event("WorkItem", Map.of("value", "same")));
        Event second = occurrence(new Event("WorkItem", Map.of("value", "same")));

        String producerExecutionId = "parent-execution";
        first.setOccurrenceId(
                RuntimeIdentity.deriveEmittedEventOccurrenceId(producerExecutionId, 0));
        second.setOccurrenceId(
                RuntimeIdentity.deriveEmittedEventOccurrenceId(producerExecutionId, 1));

        String firstKey = generateKey(businessKey, 1L, action, first, MAX_PARALLELISM);
        String secondKey = generateKey(businessKey, 1L, action, second, MAX_PARALLELISM);

        assertNotEquals(firstKey, secondKey);
    }

    /**
     * Content-based replay-divergence protection must survive the occurrence-identity fix: a
     * changed attribute still changes the key even when both occurrences share the same lineage
     * position (same producer execution and ordinal), as it would on a genuine replay divergence.
     */
    @Test
    public void testOccurrenceIdDoesNotSuppressContentDivergence() throws Exception {
        Object businessKey = "key";
        Action action = new NoOpAction("work-action");
        Event original = occurrence(new Event("WorkItem", Map.of("value", "A")));
        Event diverged = occurrence(new Event("WorkItem", Map.of("value", "B")));
        String sameLineage = "producer-exec-id#0";
        original.setOccurrenceId(sameLineage);
        diverged.setOccurrenceId(sameLineage);

        String originalKey = generateKey(businessKey, 1L, action, original, MAX_PARALLELISM);
        String divergedKey = generateKey(businessKey, 1L, action, diverged, MAX_PARALLELISM);

        assertNotEquals(originalKey, divergedKey);
    }

    /** Payload whose set is written through Jackson's typed path. */
    static class TypedPayload {
        @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
        public Object values;

        TypedPayload(Object values) {
            this.values = values;
        }
    }

    @Test
    void equalSetsHaveTheSameKeyInAnyIterationOrder() throws Exception {
        Action action = new NoOpAction("work-action");
        Set<Integer> forward = new LinkedHashSet<>(List.of(1, 2));
        Set<Integer> backward = new LinkedHashSet<>(List.of(2, 1));
        Set<Integer> other = new LinkedHashSet<>(List.of(1, 3));

        for (Function<Object, Object> wrap :
                List.<Function<Object, Object>>of(value -> value, TypedPayload::new)) {
            Event event = occurrence(new Event("step", Map.of("value", wrap.apply(forward))));
            String key = generateKey("key", 1L, action, event, MAX_PARALLELISM);

            event.setAttr("value", wrap.apply(backward));
            assertEquals(key, generateKey("key", 1L, action, event, MAX_PARALLELISM));
            event.setAttr("value", wrap.apply(other));
            assertNotEquals(key, generateKey("key", 1L, action, event, MAX_PARALLELISM));
        }
    }

    /** Payload whose set elements carry their class. */
    static class Orders {
        @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
        public Set<Object> orders;

        Orders(Object... orders) {
            this.orders = new LinkedHashSet<>(List.of(orders));
        }
    }

    static class Buy {
        public int amount = 1;
    }

    static class Sell {
        public int amount = 1;
    }

    @Test
    void setElementTypesArePartOfTheKey() throws Exception {
        Action action = new NoOpAction("work-action");
        Event event = occurrence(new Event("step", Map.of("value", new Orders(new Buy()))));
        String buy = generateKey("key", 1L, action, event, MAX_PARALLELISM);
        event.setAttr("value", new Orders(new Sell()));
        assertNotEquals(buy, generateKey("key", 1L, action, event, MAX_PARALLELISM));

        event.setAttr("value", new Orders(new Buy(), new Sell()));
        String both = generateKey("key", 1L, action, event, MAX_PARALLELISM);
        event.setAttr("value", new Orders(new Sell(), new Buy()));
        assertEquals(both, generateKey("key", 1L, action, event, MAX_PARALLELISM));
    }

    /** A set that Jackson writes as an object. */
    @JsonFormat(shape = JsonFormat.Shape.OBJECT)
    static class NamedSet extends HashSet<Integer> {
        public final String name;

        NamedSet(String name) {
            this.name = name;
        }
    }

    /** A set that Jackson writes as a single value. */
    static class ValueSet extends HashSet<Integer> {
        private final String name;

        ValueSet(String name) {
            this.name = name;
        }

        @JsonValue
        String name() {
            return name;
        }
    }

    @Test
    void setsWithTheirOwnJsonFormKeepItInTheKey() throws Exception {
        Action action = new NoOpAction("work-action");
        for (Function<String, Object> set :
                List.<Function<String, Object>>of(NamedSet::new, ValueSet::new)) {
            Event event = occurrence(new Event("step", Map.of("value", set.apply("a"))));
            String key = generateKey("key", 1L, action, event, MAX_PARALLELISM);
            event.setAttr("value", set.apply("b"));
            assertNotEquals(key, generateKey("key", 1L, action, event, MAX_PARALLELISM));
        }
    }

    @Test
    public void testDeriveRootEventOccurrenceIdIsReplayStableAndKeySensitive() {
        String a = RuntimeIdentity.deriveRootEventOccurrenceId("business-key-identity", 1L);
        String b = RuntimeIdentity.deriveRootEventOccurrenceId("business-key-identity", 1L);
        String differentSeqNum =
                RuntimeIdentity.deriveRootEventOccurrenceId("business-key-identity", 2L);
        String differentKey = RuntimeIdentity.deriveRootEventOccurrenceId("other-identity", 1L);

        // Replay of the same logical input (same business key, same sequence number) is stable,
        // independent of the fresh random Event#getId() each replay constructs.
        assertEquals(a, b);
        assertNotEquals(a, differentSeqNum);
        assertNotEquals(a, differentKey);
    }

    @Test
    public void testDeriveOutputEventOccurrenceIdIsOrdinalAndProducerSensitive() {
        String producer = "producer-execution-id";
        String ordinal0 = RuntimeIdentity.deriveEmittedEventOccurrenceId(producer, 0);
        String ordinal0Again = RuntimeIdentity.deriveEmittedEventOccurrenceId(producer, 0);
        String ordinal1 = RuntimeIdentity.deriveEmittedEventOccurrenceId(producer, 1);
        String otherProducer = RuntimeIdentity.deriveEmittedEventOccurrenceId("other-producer", 0);

        assertEquals(ordinal0, ordinal0Again);
        assertNotEquals(ordinal0, ordinal1);
        assertNotEquals(ordinal0, otherProducer);
    }

    @Test
    public void testDeriveOutputEventOccurrenceIdRejectsNegativeOrdinal() {
        assertThrows(
                IllegalArgumentException.class,
                () -> RuntimeIdentity.deriveEmittedEventOccurrenceId("producer", -1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void subgraphStateKeyIgnoresDelegateIdButSeparatesInvocations(boolean bootstrap)
            throws Exception {
        Action action = new NoOpAction("child-action");
        SubgraphEvent original =
                occurrence(new SubgraphEvent("call", occurrence(new InputEvent("p")), bootstrap));
        SubgraphEvent replay =
                occurrence(new SubgraphEvent("call", occurrence(new InputEvent("p")), bootstrap));
        SubgraphEvent otherCall =
                occurrence(
                        new SubgraphEvent(
                                "other-call", occurrence(new InputEvent("p")), bootstrap));

        assertNotEquals(original.getDelegate().getId(), replay.getDelegate().getId());
        assertFalse(original.getAttributes().containsKey("delegate_id"));
        String stateKey = generateKey("key", 1, action, original, MAX_PARALLELISM);
        assertEquals(stateKey, generateKey("key", 1, action, replay, MAX_PARALLELISM));
        assertNotEquals(stateKey, generateKey("key", 1, action, otherCall, MAX_PARALLELISM));
    }

    @Test
    public void testBusinessKeyIdentityIsStableAcrossSerializerInstances() {
        String first =
                ActionStateUtil.generateBusinessKeyIdentity(
                        new SameStringKey(7), createKeySerializer());
        String afterRecovery =
                ActionStateUtil.generateBusinessKeyIdentity(
                        new SameStringKey(7), createKeySerializer());

        assertEquals(first, afterRecovery);
        assertEquals(44, first.length());
    }

    @Test
    public void testBusinessKeyIdentityDoesNotDependOnPriorSerializedKeyTypes() {
        var firstSerializer = createKeySerializer();
        var secondSerializer = createKeySerializer();
        ActionStateUtil.generateBusinessKeyIdentity("priming-string", firstSerializer);
        ActionStateUtil.generateBusinessKeyIdentity(42L, secondSerializer);

        String first =
                ActionStateUtil.generateBusinessKeyIdentity(new SameStringKey(7), firstSerializer);
        String second =
                ActionStateUtil.generateBusinessKeyIdentity(new SameStringKey(7), secondSerializer);

        assertEquals(first, second);
    }

    @Test
    public void testGenerateKeyDifferentInputs() throws Exception {
        // Create test data
        Object key = "diff-test";
        Action action = new NoOpAction("diff-action");
        InputEvent inputEvent1 = occurrence(new InputEvent("input1"));
        InputEvent inputEvent2 = occurrence(new InputEvent("input2"));

        // Generate keys
        String key1 = generateKey(key, 1, action, inputEvent1, MAX_PARALLELISM);
        String key2 = generateKey(key, 1, action, inputEvent2, MAX_PARALLELISM);

        // Keys should be different for different inputs
        assertNotEquals(key1, key2);
    }

    @Test
    public void testGenerateKeyWithNullKey() throws Exception {
        Action action = new NoOpAction("test-action");
        InputEvent inputEvent = occurrence(new InputEvent("test-input"));

        assertThrows(
                NullPointerException.class,
                () -> {
                    generateKey(null, 1, action, inputEvent, MAX_PARALLELISM);
                });
    }

    @Test
    public void testGenerateKeyWithNullAction() {
        Object key = "test-key";
        InputEvent inputEvent = occurrence(new InputEvent("test-input"));

        assertThrows(
                NullPointerException.class,
                () -> {
                    generateKey(key, 1, null, inputEvent, MAX_PARALLELISM);
                });
    }

    @Test
    public void testGenerateKeyWithNullEvent() throws Exception {
        Object key = "test-key";
        Action action = new NoOpAction("test-action");

        assertThrows(
                NullPointerException.class,
                () -> {
                    generateKey(key, 1, action, null, MAX_PARALLELISM);
                });
    }

    @Test
    public void testGenerateKeyRejectsNonPositiveMaxParallelism() throws Exception {
        Object key = "test-key";
        Action action = new NoOpAction("test-action");
        InputEvent inputEvent = occurrence(new InputEvent("test-input"));

        assertThrows(
                IllegalArgumentException.class, () -> generateKey(key, 1, action, inputEvent, 0));
        assertThrows(
                IllegalArgumentException.class, () -> generateKey(key, 1, action, inputEvent, -1));
    }

    @Test
    public void testGenerateKeyRejectsNegativeSequenceNumber() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        generateKey(
                                "key",
                                -1,
                                new NoOpAction("action"),
                                occurrence(new InputEvent("input")),
                                MAX_PARALLELISM));
    }

    /**
     * The action-UUID key segment must be derived from the plan-unique action NAME, never from
     * {@code Action.hashCode()}: the hash folds in {@code Class.hashCode()} (a per-JVM identity
     * hash), so a hash-derived segment silently changes across process restarts and recovery
     * lookups can never hit. This pins the derivation so any future change to the key format is a
     * conscious, reviewed break of cross-restart state compatibility.
     */
    @Test
    public void testActionUUIDSegmentDerivesFromActionName() throws Exception {
        Action action = new NoOpAction("test-action");
        String generatedKey =
                generateKey(
                        "test-key",
                        1,
                        action,
                        occurrence(new InputEvent("test-input")),
                        MAX_PARALLELISM);

        String actionUUIDSegment = ActionStateUtil.parseKey(generatedKey).get(3);
        assertEquals(
                UUID.nameUUIDFromBytes("test-action".getBytes(StandardCharsets.UTF_8)).toString(),
                actionUUIDSegment);
    }

    @Test
    public void testParseKeyValidKey() throws Exception {
        // Create test data and generate a key
        Object key = "test-key";
        Action action = new NoOpAction("test-action");
        InputEvent inputEvent = occurrence(new InputEvent("test-input"));
        long seqNum = 123;

        String generatedKey = generateKey(key, seqNum, action, inputEvent, MAX_PARALLELISM);

        // Parse the generated key
        List<String> parsedParts = ActionStateUtil.parseKey(generatedKey);

        // Verify: [keyGroup, seqNum, eventUUID, actionUUID, businessKeyIdentity].
        assertEquals(5, parsedParts.size());
        assertTrue(Integer.parseInt(parsedParts.get(0)) >= 0); // keyGroup
        assertEquals(String.valueOf(seqNum), parsedParts.get(1));
        // The event and action UUID segments are non-empty.
        assertTrue(parsedParts.get(2).length() > 0);
        assertTrue(parsedParts.get(3).length() > 0);
        assertEquals(
                ActionStateUtil.generateBusinessKeyIdentity(key, KEY_SERIALIZER),
                parsedParts.get(4));
    }

    @Test
    public void testParseKeyRoundTrip() throws Exception {
        // Test that generate -> parse -> values match original inputs
        Object originalKey = "round-trip-test";
        Action action = new NoOpAction("round-trip-action");
        InputEvent inputEvent = occurrence(new InputEvent("round-trip-input"));
        long seqNum = 456;

        String generatedKey = generateKey(originalKey, seqNum, action, inputEvent, MAX_PARALLELISM);
        List<String> parsedParts = ActionStateUtil.parseKey(generatedKey);

        assertEquals(
                ActionStateUtil.generateBusinessKeyIdentity(originalKey, KEY_SERIALIZER),
                parsedParts.get(4));
        assertEquals(String.valueOf(seqNum), parsedParts.get(1));
    }

    @Test
    public void testParseKeyWithNullInput() {
        assertThrows(
                NullPointerException.class,
                () -> {
                    ActionStateUtil.parseKey(null);
                });
    }

    @Test
    public void testParseKeyWithInvalidFormat() {
        // Too few segments.
        assertThrows(
                IllegalArgumentException.class,
                () -> {
                    ActionStateUtil.parseKey("only_three_parts");
                });

        // Still one segment short of the required count.
        assertThrows(
                IllegalArgumentException.class,
                () -> {
                    ActionStateUtil.parseKey("one_two_three_four");
                });

        // Empty string.
        assertThrows(
                IllegalArgumentException.class,
                () -> {
                    ActionStateUtil.parseKey("");
                });
    }

    @Test
    public void testParseKeyWithSpecialCharacters() throws Exception {
        // Test with keys containing special characters (but not the separator)
        Object key = "key-with-special@chars#123";
        Action action = new NoOpAction("action-with-special@chars");
        InputEvent inputEvent = occurrence(new InputEvent("input-with-special@chars"));
        long seqNum = 789;

        String generatedKey = generateKey(key, seqNum, action, inputEvent, MAX_PARALLELISM);
        List<String> parsedParts = ActionStateUtil.parseKey(generatedKey);

        assertEquals(
                ActionStateUtil.generateBusinessKeyIdentity(key, KEY_SERIALIZER),
                parsedParts.get(4));
        assertEquals(String.valueOf(seqNum), parsedParts.get(1));
    }

    @Test
    public void testParseKeyConsistencyWithDifferentKeys() throws Exception {
        // Generate keys with different inputs and verify parsing consistency
        Action action = new NoOpAction("consistency-action");
        InputEvent inputEvent = occurrence(new InputEvent("consistency-input"));

        String key1 = generateKey("key1", 100, action, inputEvent, MAX_PARALLELISM);
        String key2 = generateKey("key2", 200, action, inputEvent, MAX_PARALLELISM);

        List<String> parsed1 = ActionStateUtil.parseKey(key1);
        List<String> parsed2 = ActionStateUtil.parseKey(key2);

        // Business keys and sequence numbers differ.
        assertNotEquals(parsed1.get(4), parsed2.get(4)); // businessKey
        assertNotEquals(parsed1.get(1), parsed2.get(1)); // seqNum

        // But event and action UUIDs should be the same (same event and action)
        assertEquals(parsed1.get(2), parsed2.get(2)); // Event UUID
        assertEquals(parsed1.get(3), parsed2.get(3)); // Action UUID
    }

    @Test
    public void testIsKeyRetainedFiltersForeignKeys() throws Exception {
        Action action = new NoOpAction("owner-action");
        InputEvent event = occurrence(new InputEvent("owner-input"));
        String ownedKey = generateKey("A", 1, action, event, MAX_PARALLELISM);
        String foreignKey = generateKey("B", 1, action, event, MAX_PARALLELISM);

        int ownedKeyGroup = ActionStateUtil.parseKeyGroup(ownedKey);
        assertTrue(
                createKeyEncoder(MAX_PARALLELISM)
                        .isKeyRetained(kg -> kg == ownedKeyGroup, ownedKey));
        assertFalse(
                createKeyEncoder(MAX_PARALLELISM)
                        .isKeyRetained(kg -> kg == ownedKeyGroup, foreignKey));
    }

    @Test
    public void testIsKeyRetainedKeepsAllKeysWhenNoFilter() throws Exception {
        Action action = new NoOpAction("no-filter-action");
        InputEvent event = occurrence(new InputEvent("no-filter-input"));
        String keyA = generateKey("A", 1, action, event, MAX_PARALLELISM);
        String keyB = generateKey("B", 1, action, event, MAX_PARALLELISM);

        assertTrue(createKeyEncoder(MAX_PARALLELISM).isKeyRetained(null, keyA));
        assertTrue(createKeyEncoder(MAX_PARALLELISM).isKeyRetained(null, keyB));
    }

    @Test
    public void testIsKeyRetainedRejectsUnrecognizedFormatKeys() {
        assertThrows(
                IllegalStateException.class,
                () ->
                        createKeyEncoder(MAX_PARALLELISM)
                                .isKeyRetained(
                                        kg -> true, "12_1_event-uuid_action-uuid_business-key"));
        assertThrows(
                IllegalStateException.class,
                () -> createKeyEncoder(MAX_PARALLELISM).isKeyRetained(kg -> true, "malformed-key"));
    }

    @Test
    public void testIsKeyRetainedRejectsKeyWithUnparsableKeyGroup() throws Exception {
        String valid =
                generateKey(
                        "A",
                        1,
                        new NoOpAction("valid-action"),
                        occurrence(new InputEvent("valid-input")),
                        MAX_PARALLELISM);
        String invalid = "not-a-number" + valid.substring(valid.indexOf('_'));
        IllegalStateException failure =
                assertThrows(
                        IllegalStateException.class,
                        () -> createKeyEncoder(MAX_PARALLELISM).isKeyRetained(kg -> true, invalid));

        assertTrue(failure.getMessage().contains("Invalid key-group"));
        assertThrows(
                IllegalStateException.class,
                () -> createKeyEncoder(MAX_PARALLELISM).isKeyRetained(null, invalid));
    }

    @Test
    public void testIsKeyRetainedRejectsMalformedCurrentFormatFields() throws Exception {
        String valid =
                generateKey(
                        "A",
                        1,
                        new NoOpAction("valid-action"),
                        occurrence(new InputEvent("valid-input")),
                        MAX_PARALLELISM);
        List<String> parts = ActionStateUtil.parseKey(valid);
        String nonCanonicalKeyGroup = withSegment(parts, 0, "+0");
        IllegalStateException nonCanonicalFailure =
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                createKeyEncoder(MAX_PARALLELISM)
                                        .isKeyRetained(null, nonCanonicalKeyGroup));
        assertTrue(nonCanonicalFailure.getMessage().contains("+0"));
        assertTrue(nonCanonicalFailure.getMessage().contains(nonCanonicalKeyGroup));

        List<String> invalidKeys =
                List.of(
                        withSegment(parts, 0, "-1"),
                        withSegment(parts, 0, String.valueOf(MAX_PARALLELISM)),
                        withSegment(parts, 0, "00"),
                        withSegment(parts, 1, "not-a-number"),
                        withSegment(parts, 1, "+1"),
                        withSegment(parts, 1, "01"),
                        withSegment(parts, 1, "-0"),
                        withSegment(parts, 1, "-1"),
                        withSegment(parts, 2, "not-a-uuid"),
                        withSegment(parts, 2, "1-1-1-1-1"),
                        withSegment(parts, 3, "1-1-1-1-1"),
                        withSegment(parts, 4, "not-a-digest"));

        for (String invalidKey : invalidKeys) {
            assertThrows(
                    IllegalStateException.class,
                    () -> createKeyEncoder(MAX_PARALLELISM).isKeyRetained(null, invalidKey),
                    invalidKey);
        }
    }

    @Test
    public void testBusinessKeyContainingSeparatorIsHandled() throws Exception {
        Object businessKey = "tenant_user";
        Action action = new NoOpAction("underscore-action");
        InputEvent event = occurrence(new InputEvent("underscore-input"));
        String stateKey = generateKey(businessKey, 3, action, event, MAX_PARALLELISM);
        String businessKeyIdentity =
                ActionStateUtil.generateBusinessKeyIdentity(businessKey, KEY_SERIALIZER);

        assertEquals(businessKeyIdentity, ActionStateUtil.businessKeyIdentityOf(stateKey));
        assertEquals(businessKeyIdentity, ActionStateUtil.parseKey(stateKey).get(4));
        assertTrue(ActionStateUtil.matchesBusinessKeyIdentity(stateKey, businessKeyIdentity));
        assertTrue(
                ActionStateUtil.matchesBusinessKeyIdentityAndSeqNum(
                        stateKey, businessKeyIdentity, 3));

        int ownedKeyGroup = ActionStateUtil.parseKeyGroup(stateKey);
        assertTrue(
                createKeyEncoder(MAX_PARALLELISM)
                        .isKeyRetained(kg -> kg == ownedKeyGroup, stateKey));
        assertFalse(
                createKeyEncoder(MAX_PARALLELISM)
                        .isKeyRetained(kg -> kg != ownedKeyGroup, stateKey));
    }

    @Test
    public void testRecoveryErrorsBoundEveryFieldAndCause() throws Exception {
        String valid =
                generateKey(
                        "A", 1, new NoOpAction("action"), occurrence(new InputEvent("input")), 128);
        List<String> parts = ActionStateUtil.parseKey(valid);
        for (int index = 0; index < parts.size(); index++) {
            String malformed = withSegment(parts, index, "x".repeat(10000));
            IllegalStateException failure =
                    assertThrows(
                            IllegalStateException.class,
                            () -> createKeyEncoder(128).isKeyRetained(null, malformed));
            assertTrue(failure.getMessage().contains("truncated"));
            assertBoundedMessages(failure);
        }

        for (String malformed : List.of("legacy_" + "x".repeat(10000), "" + "x".repeat(10000))) {
            assertBoundedMessages(
                    assertThrows(
                            IllegalStateException.class,
                            () -> createKeyEncoder(128).isKeyRetained(null, malformed)));
        }

        // Short fields can still raise parser exceptions, such as an overflowing long.
        String overflowingSequence = withSegment(parts, 1, "99999999999999999999");
        IllegalStateException failure =
                assertThrows(
                        IllegalStateException.class,
                        () -> createKeyEncoder(128).isKeyRetained(null, overflowingSequence));
        assertTrue(failure.getCause() instanceof NumberFormatException);
        assertBoundedMessages(failure);
    }

    private static void assertBoundedMessages(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            assertTrue(cause.getMessage().length() < 1024);
            assertFalse(cause.getMessage().contains("x".repeat(257)));
        }
    }

    @Test
    public void testMatchesBusinessKeyIsSegmentExact() throws Exception {
        Action action = new NoOpAction("match-action");
        InputEvent event = occurrence(new InputEvent("match-input"));
        // Numeric business key 1 at seqNum 5: a substring match on "_5_" would wrongly
        // attribute this record to business key 5 via its seqNum segment.
        String keyOneAtSeqFive = generateKey(1L, 5, action, event, MAX_PARALLELISM);
        String keyOneIdentity = ActionStateUtil.generateBusinessKeyIdentity(1L, KEY_SERIALIZER);
        String keyFiveIdentity = ActionStateUtil.generateBusinessKeyIdentity(5L, KEY_SERIALIZER);

        assertTrue(ActionStateUtil.matchesBusinessKeyIdentity(keyOneAtSeqFive, keyOneIdentity));
        assertFalse(ActionStateUtil.matchesBusinessKeyIdentity(keyOneAtSeqFive, keyFiveIdentity));
        assertFalse(
                ActionStateUtil.matchesBusinessKeyIdentity(
                        "legacy_1_event-uuid_action-uuid", keyOneIdentity));
    }

    @Test
    public void testMatchesBusinessKeyAndSeqNum() throws Exception {
        Action action = new NoOpAction("match-action");
        InputEvent event = occurrence(new InputEvent("match-input"));
        String stateKey = generateKey("A", 7, action, event, MAX_PARALLELISM);
        String identityA = ActionStateUtil.generateBusinessKeyIdentity("A", KEY_SERIALIZER);
        String identityB = ActionStateUtil.generateBusinessKeyIdentity("B", KEY_SERIALIZER);

        assertTrue(ActionStateUtil.matchesBusinessKeyIdentityAndSeqNum(stateKey, identityA, 7));
        assertFalse(ActionStateUtil.matchesBusinessKeyIdentityAndSeqNum(stateKey, identityA, 8));
        assertFalse(ActionStateUtil.matchesBusinessKeyIdentityAndSeqNum(stateKey, identityB, 7));
    }

    @Test
    public void testMatchesBusinessKeyWithSeqNumFilter() throws Exception {
        Action action = new NoOpAction("match-action");
        InputEvent event = occurrence(new InputEvent("match-input"));
        String keyOneAtSeqFive = generateKey(1L, 5, action, event, MAX_PARALLELISM);
        String keyOneIdentity = ActionStateUtil.generateBusinessKeyIdentity(1L, KEY_SERIALIZER);
        String keyFiveIdentity = ActionStateUtil.generateBusinessKeyIdentity(5L, KEY_SERIALIZER);

        assertTrue(
                ActionStateUtil.matchesBusinessKeyIdentityWithSeqNum(
                        keyOneAtSeqFive, keyOneIdentity, seq -> seq <= 5));
        assertFalse(
                ActionStateUtil.matchesBusinessKeyIdentityWithSeqNum(
                        keyOneAtSeqFive, keyOneIdentity, seq -> seq > 5));
        // Wrong business key never matches, regardless of the seqNum filter.
        assertFalse(
                ActionStateUtil.matchesBusinessKeyIdentityWithSeqNum(
                        keyOneAtSeqFive, keyFiveIdentity, seq -> true));
    }

    @Test
    public void testTypedKeysWithSameStringFormHaveDistinctIdentities() throws Exception {
        Action action = new NoOpAction("typed-key-action");
        InputEvent event = occurrence(new InputEvent("typed-key-input"));

        String numericKey = generateKey(1L, 1, action, event, 1);
        String stringKey = generateKey("1", 1, action, event, 1);

        assertNotEquals(numericKey, stringKey);
        assertFalse(
                ActionStateUtil.matchesBusinessKeyIdentity(
                        stringKey,
                        ActionStateUtil.generateBusinessKeyIdentity(1L, KEY_SERIALIZER)));
    }

    @Test
    public void testDistinctCustomKeysWithSameStringFormHaveDistinctIdentities() throws Exception {
        Action action = new NoOpAction("custom-key-action");
        InputEvent event = occurrence(new InputEvent("custom-key-input"));

        String first = generateKey(new SameStringKey(1), 1, action, event, 1);
        String second = generateKey(new SameStringKey(2), 1, action, event, 1);
        String equalToFirst = generateKey(new SameStringKey(1), 1, action, event, 1);

        assertNotEquals(first, second);
        assertEquals(first, equalToFirst);
    }

    private static final class SameStringKey {
        private final int id;

        private SameStringKey(int id) {
            this.id = id;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof SameStringKey && id == ((SameStringKey) other).id;
        }

        @Override
        public int hashCode() {
            return Objects.hash(id);
        }

        @Override
        public String toString() {
            return "same";
        }
    }

    private static String withSegment(List<String> parsedParts, int index, String replacement) {
        List<String> parts = new ArrayList<>(parsedParts);
        parts.set(index, replacement);
        return String.join("_", parts);
    }
}
