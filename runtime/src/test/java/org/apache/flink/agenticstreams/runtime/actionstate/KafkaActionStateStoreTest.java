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

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.configuration.ActionStateStoreOptions;
import org.apache.flink.agenticstreams.plan.AgentConfiguration;
import org.apache.flink.agenticstreams.plan.actions.Action;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.CreateTopicsResult;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.kafka.common.internals.KafkaFutureImpl;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.KEY_SERIALIZER;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.createKeyEncoder;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.generateKey;
import static org.apache.flink.agenticstreams.runtime.actionstate.ActionStateTestUtils.valueBytes;
import static org.apache.flink.agenticstreams.runtime.utils.TestEvents.occurrence;
import static org.apache.kafka.clients.consumer.internals.AutoOffsetResetStrategy.EARLIEST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.entry;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for {@link KafkaActionStateStore}. */
public class KafkaActionStateStoreTest {

    private static final String TEST_TOPIC = "test-action-state";
    private static final String TEST_KEY = "test-key";
    private static final int MAX_PARALLELISM = 128;

    private MockProducer<String, ActionState> mockProducer;
    private MockConsumer<String, byte[]> mockConsumer;
    private KafkaActionStateStore actionStateStore;
    private Action testAction;
    private Event testEvent;
    private ActionState testActionState;
    private Map<String, ActionState> actionStates;

    @Test
    void dataTopicReplicationFactorDoesNotWrapWhenConvertedToShort() {
        assertThat(KafkaActionStateStore.dataTopicReplicationFactor(-1)).isEqualTo((short) -1);
        assertThat(KafkaActionStateStore.dataTopicReplicationFactor(Short.MAX_VALUE))
                .isEqualTo(Short.MAX_VALUE);
        for (int value : new int[] {-2, 0, 32768, 65537}) {
            assertThatThrownBy(() -> KafkaActionStateStore.dataTopicReplicationFactor(value))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("action-state-store.kafka.replication-factor")
                    .hasMessageContaining(Integer.toString(value));
        }
    }

    @Test
    void createTopicAcceptsTopicCreatedByAnotherSubtask() {
        AdminClient adminClient =
                adminClientFailingTopicCreation(new TopicExistsException("already exists"));

        assertThatCode(
                        () ->
                                KafkaActionStateStore.createTopic(
                                        adminClient, new NewTopic(TEST_TOPIC, 1, (short) 1)))
                .doesNotThrowAnyException();
    }

    @Test
    void createTopicPropagatesOtherFailures() {
        TopicAuthorizationException failure = new TopicAuthorizationException("not authorized");
        AdminClient adminClient = adminClientFailingTopicCreation(failure);

        assertThatThrownBy(
                        () ->
                                KafkaActionStateStore.createTopic(
                                        adminClient, new NewTopic(TEST_TOPIC, 1, (short) 1)))
                .isInstanceOf(ExecutionException.class)
                .hasCause(failure);
    }

    @Test
    void initialTopicMetadataLookupRetriesUntilNewTopicIsVisible() throws Exception {
        KafkaActionStateStore.KafkaTopicMetadata expected =
                new KafkaActionStateStore.KafkaTopicMetadata("topic-id", Set.of(0));
        AtomicInteger attempts = new AtomicInteger();

        KafkaActionStateStore.KafkaTopicMetadata actual =
                KafkaActionStateStore.loadInitialTopicMetadata(
                        () -> {
                            if (attempts.incrementAndGet() < 3) {
                                throw new ExecutionException(
                                        new UnknownTopicOrPartitionException("not visible yet"));
                            }
                            return expected;
                        },
                        Duration.ofSeconds(10));

        assertThat(actual).isSameAs(expected);
        assertThat(attempts).hasValue(3);
    }

    @Test
    void initialTopicMetadataLookupFailsWhenTopicStaysUnknown() {
        ExecutionException failure =
                new ExecutionException(new UnknownTopicOrPartitionException("missing"));
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                KafkaActionStateStore.loadInitialTopicMetadata(
                                        () -> {
                                            attempts.incrementAndGet();
                                            throw failure;
                                        },
                                        Duration.ofMillis(300)))
                .isSameAs(failure);
        assertThat(attempts).hasValueGreaterThan(1);
    }

    @Test
    void initialTopicMetadataLookupDoesNotRetryOtherFailures() {
        ExecutionException failure =
                new ExecutionException(new TopicAuthorizationException("not authorized"));
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(
                        () ->
                                KafkaActionStateStore.loadInitialTopicMetadata(
                                        () -> {
                                            attempts.incrementAndGet();
                                            throw failure;
                                        },
                                        Duration.ofSeconds(10)))
                .isSameAs(failure);
        assertThat(attempts).hasValue(1);
    }

    private static AdminClient adminClientFailingTopicCreation(Exception failure) {
        KafkaFutureImpl<Void> future = new KafkaFutureImpl<>();
        future.completeExceptionally(failure);
        CreateTopicsResult result = mock(CreateTopicsResult.class);
        when(result.all()).thenReturn(future);
        AdminClient adminClient = mock(AdminClient.class);
        when(adminClient.createTopics(any())).thenReturn(result);
        return adminClient;
    }

    @Test
    void testRejectsBlankCleanupControlTopicBeforeConnecting() {
        AgentConfiguration configuration = new AgentConfiguration();
        configuration.set(ActionStateStoreOptions.KAFKA_CLEANUP_CONTROL_TOPIC, "  ");

        assertThatThrownBy(
                        () ->
                                new KafkaActionStateStore(
                                        configuration, createKeyEncoder(MAX_PARALLELISM)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Kafka action-state cleanup control topic must not be blank");
    }

    @Test
    void testRejectsTombstonesWithCleanupControlTopicBeforeConnecting() {
        AgentConfiguration configuration = new AgentConfiguration();
        configuration.set(ActionStateStoreOptions.KAFKA_CLEANUP_CONTROL_TOPIC, "control-topic");
        configuration.set(ActionStateStoreOptions.KAFKA_TOMBSTONE_ENABLED, true);

        assertThatThrownBy(
                        () ->
                                new KafkaActionStateStore(
                                        configuration, createKeyEncoder(MAX_PARALLELISM)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tombstones cannot be enabled");
    }

    @BeforeEach
    void setUp() throws Exception {
        mockProducer =
                new MockProducer<>(
                        true,
                        new ActionStateKeyPartitioner(),
                        new StringSerializer(),
                        new ActionStateKafkaSeder());
        mockConsumer = twoPartitionConsumer();
        actionStates = new ActionStateCache();
        actionStateStore = createStore(MAX_PARALLELISM);

        // Create test objects
        testAction = new NoOpAction("test-action");
        testEvent = occurrence(new InputEvent("test data"));
        testActionState = new ActionState(testEvent);
    }

    private static MockConsumer<String, byte[]> twoPartitionConsumer() {
        MockConsumer<String, byte[]> consumer =
                new MockConsumer<String, byte[]>(EARLIEST.name()) {
                    @Override
                    public synchronized void commitSync() {
                        throw new AssertionError(
                                "Action-state replay must not commit consumer-group offsets");
                    }
                };
        consumer.updatePartitions(
                TEST_TOPIC,
                List.of(
                        new PartitionInfo(TEST_TOPIC, 0, null, null, null),
                        new PartitionInfo(TEST_TOPIC, 1, null, null, null)));
        consumer.updateBeginningOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        0L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        consumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        0L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        consumer.assign(
                List.of(new TopicPartition(TEST_TOPIC, 0), new TopicPartition(TEST_TOPIC, 1)));
        return consumer;
    }

    private KafkaActionStateStore createStore(int maxParallelism) {
        return new KafkaActionStateStore(
                actionStates,
                new AgentConfiguration(),
                mockProducer,
                mockConsumer,
                TEST_TOPIC,
                createKeyEncoder(maxParallelism));
    }

    /** Builds a store sharing this test's mock consumer but with tombstone emission enabled. */
    private KafkaActionStateStore tombstoneEnabledStore(
            Map<String, ActionState> states, Producer<String, ActionState> producer) {
        AgentConfiguration config = new AgentConfiguration();
        config.set(ActionStateStoreOptions.KAFKA_TOMBSTONE_ENABLED, true);
        return new KafkaActionStateStore(
                states,
                config,
                producer,
                mockConsumer,
                TEST_TOPIC,
                createKeyEncoder(MAX_PARALLELISM));
    }

    @Test
    void testPutActionState() throws Exception {
        // Act
        actionStateStore.put(TEST_KEY, 1L, testAction, testEvent, testActionState);

        // Assert - Check state
        var history = mockProducer.history();
        assertEquals(1, history.size());
        var record = history.get(0);
        assertEquals(TEST_TOPIC, record.topic());
        assertThat(
                        ActionStateUtil.matchesBusinessKeyIdentityAndSeqNum(
                                record.key(),
                                ActionStateUtil.generateBusinessKeyIdentity(
                                        TEST_KEY, KEY_SERIALIZER),
                                1L))
                .isTrue();
        assertNotNull(record.value());
        assertThat(record.value()).isEqualTo(testActionState);
    }

    @Test
    void testPutFlushesBeforeAwaitingMetadata() throws Exception {
        Producer<String, ActionState> producer = mock(Producer.class);
        Future<RecordMetadata> future = mock(Future.class);
        when(producer.send(any())).thenReturn(future);
        when(future.get())
                .thenReturn(new RecordMetadata(new TopicPartition(TEST_TOPIC, 0), 0L, 0, 0L, 0, 0));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0), 1L,
                        new TopicPartition(TEST_TOPIC, 1), 1L));
        try (KafkaActionStateStore store =
                new KafkaActionStateStore(
                        actionStates,
                        new AgentConfiguration(),
                        producer,
                        mockConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM))) {
            store.put(TEST_KEY, 1L, testAction, testEvent, testActionState);

            InOrder order = inOrder(producer, future);
            order.verify(producer).send(any());
            order.verify(producer).flush();
            order.verify(future).get();
            assertThat(store.get(TEST_KEY, 1L, testAction, testEvent)).isEqualTo(testActionState);
            assertThat(((KafkaActionStateRecoveryMarker) store.getRecoveryMarker()).getOffsets())
                    .containsExactlyInAnyOrderEntriesOf(Map.of(0, 0L, 1, 1L));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testPutDoesNotCacheFailedWrite(boolean failOnFlush) throws Exception {
        Producer<String, ActionState> producer = mock(Producer.class);
        Future<RecordMetadata> future = mock(Future.class);
        when(producer.send(any())).thenReturn(future);
        RuntimeException failure = new RuntimeException("simulated broker failure");
        if (failOnFlush) {
            doThrow(failure).when(producer).flush();
            when(future.get())
                    .thenReturn(
                            new RecordMetadata(new TopicPartition(TEST_TOPIC, 0), 0L, 0, 0L, 0, 0));
        } else {
            when(future.get()).thenThrow(new ExecutionException(failure));
        }
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0), 1L,
                        new TopicPartition(TEST_TOPIC, 1), 1L));
        try (KafkaActionStateStore store =
                new KafkaActionStateStore(
                        actionStates,
                        new AgentConfiguration(),
                        producer,
                        mockConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM))) {
            assertThatThrownBy(
                            () -> store.put(TEST_KEY, 1L, testAction, testEvent, testActionState))
                    .isInstanceOf(RuntimeException.class)
                    .hasRootCause(failure);
            assertThat(actionStates).isEmpty();
            assertThat(((KafkaActionStateRecoveryMarker) store.getRecoveryMarker()).getOffsets())
                    .containsExactlyInAnyOrderEntriesOf(Map.of(0, 1L, 1, 1L));
        }
    }

    @Test
    void divergenceRemovesOffsetsFromRecoveryMarkers() throws Exception {
        actionStateStore.put(TEST_KEY, 1L, testAction, testEvent, testActionState);
        actionStateStore.put(TEST_KEY, 2L, testAction, testEvent, testActionState);
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        2L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        Event changed = occurrence(new InputEvent("different input history"));
        assertThat(actionStateStore.get(TEST_KEY, 1L, testAction, changed)).isNull();
        assertThat(actionStates).isEmpty();
        assertThat(
                        ((KafkaActionStateRecoveryMarker) actionStateStore.getRecoveryMarker())
                                .getOffsets())
                .containsExactlyInAnyOrderEntriesOf(Map.of(0, 2L, 1, 0L));
        actionStateStore.put(TEST_KEY, 1L, testAction, changed, new ActionState(changed));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        3L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        assertThat(
                        ((KafkaActionStateRecoveryMarker) actionStateStore.getRecoveryMarker())
                                .getOffsets())
                .containsExactlyInAnyOrderEntriesOf(Map.of(0, 2L, 1, 0L));
    }

    @Test
    void testGetNonExistentActionState() throws Exception {
        actionStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 3L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 4L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        actionStateStore.get(TEST_KEY, 2L, new NoOpAction("test-1"), testEvent);

        assertNotNull(actionStateStore.get(TEST_KEY, 1L, testAction, testEvent));
        assertNotNull(actionStateStore.get(TEST_KEY, 2L, testAction, testEvent));
        assertNull(actionStateStore.get(TEST_KEY, 3L, testAction, testEvent));
        assertNull(actionStateStore.get(TEST_KEY, 4L, testAction, testEvent));
    }

    @Test
    void testGetMultipleActionsForSameInputKeepsLaterStates() throws Exception {
        actionStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        // A second Action for the same InputEvent is normal fanout, not a fork.
        actionStates.put(
                generateKey(TEST_KEY, 2L, new NoOpAction("test-2"), testEvent, MAX_PARALLELISM),
                testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 3L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 4L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        actionStateStore.get(TEST_KEY, 2L, testAction, testEvent);

        assertNotNull(actionStateStore.get(TEST_KEY, 1L, testAction, testEvent));
        assertNotNull(actionStateStore.get(TEST_KEY, 2L, testAction, testEvent));
        assertNotNull(actionStateStore.get(TEST_KEY, 3L, testAction, testEvent));
        assertNotNull(actionStateStore.get(TEST_KEY, 4L, testAction, testEvent));
    }

    @Test
    void testPutRestoresInterruptFlagWhenSendIsInterrupted() throws Exception {
        // Send finishes like a cancelled FutureTask: get() clears the thread's interrupt flag
        // before throwing InterruptedException. put() must restore the flag.
        MockProducer<String, ActionState> interruptingProducer =
                new MockProducer<>(
                        false,
                        new ActionStateKeyPartitioner(),
                        new StringSerializer(),
                        new ActionStateKafkaSeder()) {
                    @Override
                    public Future<RecordMetadata> send(ProducerRecord<String, ActionState> record) {
                        return new Future<>() {
                            @Override
                            public RecordMetadata get() throws InterruptedException {
                                Thread.interrupted(); // clear the flag like FutureTask.get()
                                throw new InterruptedException("simulated interruption");
                            }

                            @Override
                            public RecordMetadata get(long timeout, TimeUnit unit)
                                    throws InterruptedException {
                                return get();
                            }

                            @Override
                            public boolean cancel(boolean mayInterruptIfRunning) {
                                return false;
                            }

                            @Override
                            public boolean isCancelled() {
                                return false;
                            }

                            @Override
                            public boolean isDone() {
                                return false;
                            }
                        };
                    }
                };
        KafkaActionStateStore store =
                new KafkaActionStateStore(
                        new HashMap<>(),
                        new AgentConfiguration(),
                        interruptingProducer,
                        mockConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM));
        try {
            Thread.currentThread().interrupt();
            Throwable thrown =
                    catchThrowable(
                            () -> store.put(TEST_KEY, 1L, testAction, testEvent, testActionState));
            assertThat(thrown).isInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted())
                    .as("The interrupt flag cleared by Future.get() must be restored")
                    .isTrue();
        } finally {
            Thread.interrupted(); // clear the flag so the remaining tests run clean
        }
    }

    @Test
    void testGetCleansFutureStateForKeyContainingUnderscore() throws Exception {
        String flinkKey = "user_123";
        String stateKey = generateKey(flinkKey, 3L, testAction, testEvent, MAX_PARALLELISM);
        actionStates.put(stateKey, testActionState);

        assertThat(actionStateStore.get(flinkKey, 1L, testAction, testEvent)).isNull();
        assertThat(actionStates).doesNotContainKey(stateKey);
    }

    @Test
    void testRecoveryMarker() throws Exception {
        // Test getting initial recovery marker
        Object initialMarker = actionStateStore.getRecoveryMarker();
        assertThat(initialMarker).isInstanceOf(KafkaActionStateRecoveryMarker.class);
        KafkaActionStateRecoveryMarker initialRecoveryMarker =
                (KafkaActionStateRecoveryMarker) initialMarker;
        assertThat(initialRecoveryMarker.getSchemaVersion())
                .isEqualTo(KafkaActionStateRecoveryMarker.CURRENT_SCHEMA_VERSION);
        assertThat(initialRecoveryMarker.getTopic()).isEqualTo(TEST_TOPIC);
        assertThat(initialRecoveryMarker.getTopicId()).isEqualTo("test-topic-id:" + TEST_TOPIC);
        assertThat(initialRecoveryMarker.getOffsets()).containsOnly(entry(0, 0L), entry(1, 0L));

        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        5L,
                        new TopicPartition(TEST_TOPIC, 1),
                        3L));
        // Test getting recovery marker after putting state
        Object secondMarker = actionStateStore.getRecoveryMarker();
        assertThat(secondMarker).isInstanceOf(KafkaActionStateRecoveryMarker.class);
        assertThat(((KafkaActionStateRecoveryMarker) secondMarker).getOffsets())
                .containsOnly(entry(0, 5L), entry(1, 3L));
    }

    @Test
    void testRebuildConsumerDisablesOffsetResetAndAutoCommit() {
        Properties consumerProperties = actionStateStore.createConsumerProp();

        assertThat(consumerProperties)
                .containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "none")
                .containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
    }

    @Test
    void testRebuildStateKeepsPendingResultBeforeRecoveryMarker() throws Exception {
        ActionState pendingState = new ActionState(testEvent);
        actionStateStore.put(TEST_KEY, 1L, testAction, testEvent, pendingState);

        ProducerRecord<String, ActionState> persisted = mockProducer.history().get(0);
        mockConsumer.updatePartitions(
                TEST_TOPIC,
                List.of(
                        new PartitionInfo(TEST_TOPIC, 0, null, null, null),
                        new PartitionInfo(TEST_TOPIC, 1, null, null, null)));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        1L,
                        new TopicPartition(TEST_TOPIC, 1),
                        1L));

        Object recoveryMarkerObj = actionStateStore.getRecoveryMarker();
        KafkaActionStateRecoveryMarker recoveryMarker =
                (KafkaActionStateRecoveryMarker) recoveryMarkerObj;
        int recoveryPartition =
                recoveryMarker.getOffsets().entrySet().stream()
                        .filter(entry -> entry.getValue() == 0L)
                        .map(Map.Entry::getKey)
                        .findFirst()
                        .orElse(0);
        TopicPartition topicPartition = new TopicPartition(TEST_TOPIC, recoveryPartition);

        MockConsumer<String, byte[]> recoveryConsumer = new MockConsumer<>(EARLIEST.name());
        recoveryConsumer.updatePartitions(
                TEST_TOPIC,
                List.of(
                        new PartitionInfo(TEST_TOPIC, 0, null, null, null),
                        new PartitionInfo(TEST_TOPIC, 1, null, null, null)));
        recoveryConsumer.assign(List.of(topicPartition));
        recoveryConsumer.updateBeginningOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0), 0L,
                        new TopicPartition(TEST_TOPIC, 1), 0L));
        recoveryConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0), 1L,
                        new TopicPartition(TEST_TOPIC, 1), 1L));
        recoveryConsumer.addRecord(
                new ConsumerRecord<>(
                        TEST_TOPIC,
                        recoveryPartition,
                        0L,
                        persisted.key(),
                        valueBytes(persisted.value())));

        Map<String, ActionState> recoveredStates = new ActionStateCache();
        try (KafkaActionStateStore recoveredStore =
                new KafkaActionStateStore(
                        recoveredStates,
                        new AgentConfiguration(),
                        null,
                        recoveryConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM))) {
            recoveredStore.rebuildState(List.of(recoveryMarker));
            assertThat(recoveredStore.get(TEST_KEY, 1L, testAction, testEvent))
                    .as("Recovery must reuse the saved pending result instead of skipping it")
                    .isEqualTo(pendingState);
        }
    }

    @Test
    void testRecoveryMarkerUsesSnapshotCompletedSequencesWithoutRetainingThem() throws Exception {
        ActionState completedState = new ActionState(testEvent);
        completedState.markCompleted();
        ActionState pendingState = new ActionState(occurrence(new InputEvent("pending")));

        actionStateStore.put(TEST_KEY, 1L, testAction, testEvent, completedState);
        actionStateStore.put(TEST_KEY, 2L, testAction, testEvent, pendingState);

        mockConsumer.updatePartitions(
                TEST_TOPIC,
                List.of(
                        new PartitionInfo(TEST_TOPIC, 0, null, null, null),
                        new PartitionInfo(TEST_TOPIC, 1, null, null, null)));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        2L,
                        new TopicPartition(TEST_TOPIC, 1),
                        2L));

        Object recoveryMarkerObj =
                actionStateStore.getRecoveryMarker(Collections.singletonMap(TEST_KEY, 1L));
        KafkaActionStateRecoveryMarker recoveryMarker =
                (KafkaActionStateRecoveryMarker) recoveryMarkerObj;

        assertThat(recoveryMarker.getOffsets().values()).contains(1L).doesNotContain(0L);

        KafkaActionStateRecoveryMarker markerWithoutCompletedSequences =
                (KafkaActionStateRecoveryMarker)
                        actionStateStore.getRecoveryMarker(Collections.emptyMap());
        assertThat(markerWithoutCompletedSequences.getOffsets().values()).contains(0L);
    }

    @Test
    void testRecoveryMarkerUsesRestoredCompletedSequencesBeforePruning() throws Exception {
        TopicPartition partition = new TopicPartition(TEST_TOPIC, 0);
        mockConsumer.updatePartitions(
                TEST_TOPIC, List.of(new PartitionInfo(TEST_TOPIC, 0, null, null, null)));
        actionStateStore = createStore(MAX_PARALLELISM);
        actionStateStore.put("pending-key", 0L, testAction, testEvent, testActionState);
        actionStateStore.put("completed-key", 0L, testAction, testEvent, testActionState);
        mockConsumer.updateEndOffsets(Map.of(partition, 2L));
        Object marker = actionStateStore.getRecoveryMarker(Map.of("completed-key", 0L));
        assertThat(((KafkaActionStateRecoveryMarker) marker).getOffsets())
                .containsExactly(entry(0, 0L));

        MockConsumer<String, byte[]> recoveryConsumer = new MockConsumer<>(EARLIEST.name());
        recoveryConsumer.updatePartitions(
                TEST_TOPIC, List.of(new PartitionInfo(TEST_TOPIC, 0, null, null, null)));
        recoveryConsumer.assign(List.of(partition));
        recoveryConsumer.updateBeginningOffsets(Map.of(partition, 0L));
        recoveryConsumer.updateEndOffsets(Map.of(partition, 2L));
        List<ProducerRecord<String, ActionState>> history = mockProducer.history();
        for (int offset = 0; offset < history.size(); offset++) {
            ProducerRecord<String, ActionState> record = history.get(offset);
            recoveryConsumer.addRecord(
                    new ConsumerRecord<>(
                            TEST_TOPIC, 0, offset, record.key(), valueBytes(record.value())));
        }
        Map<String, ActionState> recoveredStates = new ActionStateCache();
        try (KafkaActionStateStore recoveredStore =
                new KafkaActionStateStore(
                        recoveredStates,
                        new AgentConfiguration(),
                        null,
                        recoveryConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM))) {
            recoveredStore.rebuildState(List.of(marker));
            assertThat(recoveredStates).hasSize(2);

            KafkaActionStateRecoveryMarker nextMarker =
                    (KafkaActionStateRecoveryMarker)
                            recoveredStore.getRecoveryMarker(
                                    Map.of("pending-key", 0L, "completed-key", 0L));
            assertThat(nextMarker.getOffsets()).containsExactly(entry(0, 2L));
            assertThat(recoveredStates).hasSize(2);
        }
    }

    @Test
    void testPruneState() throws Exception {
        // Arrange
        actionStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 3L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        // Verify all states exist
        assertNotNull(actionStateStore.get(TEST_KEY, 1L, testAction, testEvent));
        assertNotNull(actionStateStore.get(TEST_KEY, 2L, testAction, testEvent));
        assertNotNull(actionStateStore.get(TEST_KEY, 3L, testAction, testEvent));

        // Act - prune states up to sequence number 2
        actionStateStore.pruneState(TEST_KEY, 2L);

        // Assert - states 1 and 2 should be pruned, state 3 should remain
        assertNull(
                actionStates.get(
                        generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM)));
        assertNull(
                actionStates.get(
                        generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM)));
        assertNotNull(actionStateStore.get(TEST_KEY, 3L, testAction, testEvent));
    }

    @Test
    void testPruneStateSendsTombstonesWithCorrectKeys() throws Exception {
        // Arrange
        actionStateStore = tombstoneEnabledStore(actionStates, mockProducer);
        String key1 = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        String key2 = generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM);
        String key3 = generateKey(TEST_KEY, 3L, testAction, testEvent, MAX_PARALLELISM);
        actionStates.put(key1, testActionState);
        actionStates.put(key2, testActionState);
        actionStates.put(key3, testActionState);

        // Act
        actionStateStore.pruneState(TEST_KEY, 2L);

        // Assert - exactly keys for seqNum 1 and 2 appear as tombstones
        var history = mockProducer.history();
        assertThat(history).extracting(ProducerRecord::topic).containsOnly(TEST_TOPIC);
        assertThat(history).extracting(ProducerRecord::key).containsExactlyInAnyOrder(key1, key2);
        assertThat(history).extracting(ProducerRecord::value).containsOnlyNulls();
    }

    @Test
    void testPruneStateEvictsCacheEvenWhenTombstoneSendFails() throws Exception {
        // Arrange - a producer whose send() completes its callback with an exception, exercising
        // the async failure path (mockProducer's autoComplete=true completes sends successfully
        // before errorNext() can take effect, so a dedicated producer is needed here)
        AtomicBoolean failureCallbackInvoked = new AtomicBoolean();
        MockProducer<String, ActionState> failingProducer =
                new MockProducer<>(
                        false,
                        new ActionStateKeyPartitioner(),
                        new StringSerializer(),
                        new ActionStateKafkaSeder()) {
                    @Override
                    public synchronized Future<RecordMetadata> send(
                            ProducerRecord<String, ActionState> record, Callback callback) {
                        assertThat(callback).isNotNull();
                        Future<RecordMetadata> future =
                                super.send(
                                        record,
                                        (metadata, exception) -> {
                                            failureCallbackInvoked.set(exception != null);
                                            callback.onCompletion(metadata, exception);
                                        });
                        assertThat(errorNext(new RuntimeException("simulated broker failure")))
                                .isTrue();
                        return future;
                    }
                };
        actionStateStore = tombstoneEnabledStore(actionStates, failingProducer);
        String stateKey = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        actionStates.put(stateKey, testActionState);

        TestAppender appender = new TestAppender("KafkaActionStateStoreTestAppender");
        appender.start();
        LoggerContext loggerContext = (LoggerContext) LogManager.getContext(false);
        Configuration loggerConfiguration = loggerContext.getConfiguration();
        String loggerName = KafkaActionStateStore.class.getName();
        LoggerConfig loggerConfig = loggerConfiguration.getLoggerConfig(loggerName);
        boolean addedLoggerConfig = !loggerConfig.getName().equals(loggerName);
        if (addedLoggerConfig) {
            loggerConfig = new LoggerConfig(loggerName, Level.WARN, false);
            loggerConfiguration.addLogger(loggerName, loggerConfig);
        }
        loggerConfig.addAppender(appender, Level.WARN, null);
        loggerContext.updateLoggers();

        try {
            // Act - should not throw despite the async send failure
            actionStateStore.pruneState(TEST_KEY, 1L);

            // Assert - the failure is reported and the in-memory entry is still evicted
            assertThat(failureCallbackInvoked).isTrue();
            assertThat(appender.getMessages())
                    .anyMatch(message -> message.contains("Failed to send tombstone record"));
            assertThat(actionStates).doesNotContainKey(stateKey);
        } finally {
            loggerConfig.removeAppender(appender.getName());
            if (addedLoggerConfig) {
                loggerConfiguration.removeLogger(loggerName);
            }
            appender.stop();
            loggerContext.updateLoggers();
        }
    }

    @Test
    void testPruneStateSupportsKeysContainingUnderscore() throws Exception {
        actionStateStore = tombstoneEnabledStore(actionStates, mockProducer);
        String agentKey = "user_123";
        String stateKey = generateKey(agentKey, 1L, testAction, testEvent, MAX_PARALLELISM);
        actionStates.put(stateKey, testActionState);

        actionStateStore.pruneState(agentKey, 10L);

        assertThat(actionStates).doesNotContainKey(stateKey);
        assertThat(mockProducer.history())
                .extracting(ProducerRecord::key)
                .containsExactly(stateKey);
        assertThat(mockProducer.history()).extracting(ProducerRecord::value).containsOnlyNulls();
    }

    @Test
    void testPruneStateNoTombstonesByDefault() throws Exception {
        // Arrange - setUp store uses a default AgentConfiguration (tombstones disabled)
        actionStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);
        actionStates.put(
                generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        // Act
        actionStateStore.pruneState(TEST_KEY, 2L);

        // Assert - no tombstones sent, but in-memory entries are still evicted
        assertThat(mockProducer.history()).isEmpty();
        assertThat(actionStates).isEmpty();
    }

    @Test
    void testPruneStateNoMatchingKeys() throws Exception {
        // Arrange - add states for a different key
        actionStateStore = tombstoneEnabledStore(actionStates, mockProducer);
        actionStates.put(
                generateKey("other-key", 1L, testAction, testEvent, MAX_PARALLELISM),
                testActionState);

        // Act
        actionStateStore.pruneState(TEST_KEY, 2L);

        // Assert - no tombstones sent, other key's state remains
        assertThat(mockProducer.history()).isEmpty();
        assertThat(actionStates).hasSize(1);
    }

    @Test
    void testPruneStateWithNullProducer() throws Exception {
        // Arrange - tombstones enabled but producer is null
        Map<String, ActionState> localStates = new ActionStateCache();
        KafkaActionStateStore nullProducerStore = tombstoneEnabledStore(localStates, null);
        localStates.put(
                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM), testActionState);

        // Act - should not throw
        nullProducerStore.pruneState(TEST_KEY, 1L);

        // Assert - in-memory removal still works
        assertThat(localStates).isEmpty();
    }

    @Test
    void testActionStateUpdates() throws Exception {
        // Arrange
        actionStateStore.put(TEST_KEY, 1L, testAction, testEvent, testActionState);

        // Modify the action state
        testActionState.addEvent(occurrence(new InputEvent("additional event")));

        // Act - update the same action state
        actionStateStore.put(TEST_KEY, 1L, testAction, testEvent, testActionState);

        // Assert
        var history = mockProducer.history();
        assertEquals(2, history.size());
        var record = history.get(0);
        assertEquals(TEST_TOPIC, record.topic());
        assertThat(
                        ActionStateUtil.matchesBusinessKeyIdentityAndSeqNum(
                                record.key(),
                                ActionStateUtil.generateBusinessKeyIdentity(
                                        TEST_KEY, KEY_SERIALIZER),
                                1L))
                .isTrue();
        assertNotNull(record.value());
        assertThat(record.value()).isEqualTo(testActionState);
    }

    @Test
    void testRebuildState() throws Exception {
        // Arrange
        List<Object> recoveryMarkers = List.of(Map.of(0, 0L, 1, 0L));

        assertThat(actionStates).isEmpty();

        actionStateStore.put(TEST_KEY, 1L, testAction, testEvent, testActionState);
        ActionState secondState = new ActionState(occurrence(new InputEvent("second event")));
        actionStateStore.put(TEST_KEY, 2L, testAction, testEvent, secondState);
        ActionState thirdState = new ActionState(occurrence(new InputEvent("third event")));
        actionStateStore.put(TEST_KEY, 3L, testAction, testEvent, thirdState);

        long i = 0L;
        for (ProducerRecord<String, ActionState> record : mockProducer.history()) {
            mockConsumer.addRecord(
                    new ConsumerRecord<>(
                            record.topic(), 0, i++, record.key(), valueBytes(record.value())));
        }
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        i,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        actionStates.clear();

        actionStateStore.rebuildState(recoveryMarkers);

        // Assert - only the state up to the recovery marker should be restored
        assertThat(
                        actionStates.get(
                                generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM)))
                .isEqualTo(testActionState);
        assertThat(
                        actionStates.get(
                                generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM)))
                .isEqualTo(secondState);
        assertThat(
                        actionStates.get(
                                generateKey(TEST_KEY, 3L, testAction, testEvent, MAX_PARALLELISM)))
                .isEqualTo(thirdState);
    }

    @Test
    void testRebuildStateFromVersionedMarker() throws Exception {
        String stateKey = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        mockConsumer.addRecord(
                new ConsumerRecord<>(TEST_TOPIC, 0, 0L, stateKey, valueBytes(testActionState)));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        1L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        KafkaActionStateRecoveryMarker marker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 0L, 1, 0L));

        actionStateStore.rebuildState(List.of(marker));

        assertThat(actionStates).containsEntry(stateKey, testActionState);
    }

    @Test
    void testRebuildStateContinuesAfterEmptyPollAndStopsAtCapturedEnd() throws Exception {
        String includedKey = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        String laterKey = generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM);
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        1L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        mockConsumer.schedulePollTask(() -> {});
        mockConsumer.schedulePollTask(
                () -> {
                    mockConsumer.addRecord(
                            new ConsumerRecord<>(
                                    TEST_TOPIC, 0, 0L, includedKey, valueBytes(testActionState)));
                    mockConsumer.addRecord(
                            new ConsumerRecord<>(
                                    TEST_TOPIC, 0, 1L, laterKey, valueBytes(testActionState)));
                });

        actionStateStore.rebuildState(List.of(Map.of(0, 0L, 1, 0L)));

        assertThat(actionStates)
                .containsEntry(includedKey, testActionState)
                .doesNotContainKey(laterKey);
    }

    @Test
    void testRebuildStateRejectsUnavailableEarlierOffset() {
        mockConsumer.updateBeginningOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        5L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        10L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(Map.of(0, 4L, 1, 0L))));

        assertThat(error)
                .hasRootCauseMessage(
                        "Cannot rebuild Kafka action state for test-action-state-0: requested offset 4 is outside the available range [5, 10]");
        assertThat(error).isInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRejectsOffsetBeyondEnd() {
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        10L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(Map.of(0, 11L, 1, 0L))));

        assertThat(error)
                .hasRootCauseMessage(
                        "Cannot rebuild Kafka action state for test-action-state-0: requested offset 11 is outside the available range [0, 10]");
        assertThat(error).isInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRejectsRecreatedTopic() {
        KafkaActionStateRecoveryMarker marker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "old-topic-id", Map.of(0, 0L, 1, 0L));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(marker)));

        assertThat(error)
                .hasRootCauseMessage(
                        "Kafka action-state topic test-action-state has ID test-topic-id:test-action-state, but the recovery marker expects old-topic-id; the topic may have been recreated");
        assertThat(error).isInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRejectsUnsupportedMarkerSchema() {
        KafkaActionStateRecoveryMarker marker =
                new KafkaActionStateRecoveryMarker(
                        99, TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 0L, 1, 0L));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(marker)));

        assertThat(error)
                .hasRootCauseMessage(
                        "Unsupported Kafka action-state recovery marker schema 99, expected 1");
        assertThat(error).isInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRejectsUnsupportedMarkerClass() {
        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of("not-a-kafka-marker")));

        assertThat(error)
                .hasRootCauseMessage(
                        "Unsupported Kafka action-state recovery marker: java.lang.String");
        assertThat(error).isInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRejectsMarkerForAnotherTopic() {
        KafkaActionStateRecoveryMarker marker =
                new KafkaActionStateRecoveryMarker(
                        "other-topic", "test-topic-id:" + TEST_TOPIC, Map.of(0, 0L, 1, 0L));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(marker)));

        assertThat(error)
                .hasRootCauseMessage(
                        "Kafka action-state recovery marker references topic other-topic, but the configured topic is test-action-state");
        assertThat(error).isInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRejectsMixedLegacyAndVersionedMarkers() {
        KafkaActionStateRecoveryMarker marker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 0L, 1, 0L));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(marker, Map.of(0, 0L, 1, 0L))));

        assertThat(error)
                .hasRootCauseMessage(
                        "Cannot restore from a mixture of versioned and legacy Kafka recovery markers");
        assertThat(error).isNotInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRejectsChangedPartitionSet() {
        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(Map.of(0, 0L))));

        assertThat(error)
                .hasRootCauseMessage(
                        "Kafka action-state recovery marker contains partitions [0], but topic test-action-state currently has partitions [0, 1]");
        assertThat(error).isInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRecoveryMarkerRejectsTopicPartitionChange() {
        mockConsumer.updatePartitions(
                TEST_TOPIC,
                List.of(
                        new PartitionInfo(TEST_TOPIC, 0, null, null, null),
                        new PartitionInfo(TEST_TOPIC, 1, null, null, null),
                        new PartitionInfo(TEST_TOPIC, 2, null, null, null)));

        RuntimeException error =
                assertThrows(RuntimeException.class, actionStateStore::getRecoveryMarker);

        assertThat(error)
                .hasRootCauseMessage(
                        "Kafka action-state topic test-action-state changed while the job was running; expected ID test-topic-id:test-action-state and partitions [0, 1] but found ID test-topic-id:test-action-state and partitions [0, 1, 2]");
    }

    @Test
    void testRebuildStateRefreshesTopicMetadataBeforeReplay() {
        KafkaActionStateRecoveryMarker marker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 0L, 1, 0L));
        mockConsumer.updatePartitions(
                TEST_TOPIC,
                List.of(
                        new PartitionInfo(TEST_TOPIC, 0, null, null, null),
                        new PartitionInfo(TEST_TOPIC, 1, null, null, null),
                        new PartitionInfo(TEST_TOPIC, 2, null, null, null)));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(marker)));

        assertThat(error)
                .hasRootCauseMessage(
                        "Kafka action-state topic test-action-state changed while the job was running; expected ID test-topic-id:test-action-state and partitions [0, 1] but found ID test-topic-id:test-action-state and partitions [0, 1, 2]");
    }

    @Test
    void testRebuildStateRechecksTopicMetadataImmediatelyBeforeReadingOffsets() {
        AtomicInteger metadataLoads = new AtomicInteger();
        MockConsumer<String, byte[]> changingConsumer =
                new MockConsumer<String, byte[]>(EARLIEST.name()) {
                    @Override
                    public synchronized List<PartitionInfo> partitionsFor(String topic) {
                        if (metadataLoads.incrementAndGet() == 3) {
                            updatePartitions(
                                    topic,
                                    List.of(
                                            new PartitionInfo(topic, 0, null, null, null),
                                            new PartitionInfo(topic, 1, null, null, null),
                                            new PartitionInfo(topic, 2, null, null, null)));
                        }
                        return super.partitionsFor(topic);
                    }
                };
        changingConsumer.updatePartitions(
                TEST_TOPIC,
                List.of(
                        new PartitionInfo(TEST_TOPIC, 0, null, null, null),
                        new PartitionInfo(TEST_TOPIC, 1, null, null, null)));
        KafkaActionStateStore store =
                new KafkaActionStateStore(
                        new HashMap<>(),
                        new AgentConfiguration(),
                        mockProducer,
                        changingConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM));
        KafkaActionStateRecoveryMarker marker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 0L, 1, 0L));

        RuntimeException error =
                assertThrows(RuntimeException.class, () -> store.rebuildState(List.of(marker)));

        assertThat(error)
                .hasRootCauseMessage(
                        "Kafka action-state topic test-action-state changed while the job was running; expected ID test-topic-id:test-action-state and partitions [0, 1] but found ID test-topic-id:test-action-state and partitions [0, 1, 2]");
        assertThat(error).isNotInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRejectsMarkerOlderThanCommittedCleanupBoundary() {
        KafkaActionStateCleanupPlan plan =
                KafkaActionStateCleanupPlan.fromRecoveryMarkers(
                        "checkpoint-42",
                        List.of(
                                new KafkaActionStateRecoveryMarker(
                                        TEST_TOPIC,
                                        "test-topic-id:" + TEST_TOPIC,
                                        Map.of(0, 5L, 1, 0L))));
        KafkaActionStateStore cleanupAwareStore = cleanupAwareStore(committedCoordinator(plan));
        KafkaActionStateRecoveryMarker oldMarker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 4L, 1, 0L));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> cleanupAwareStore.rebuildState(List.of(oldMarker)));

        assertThat(error)
                .hasRootCauseMessage(
                        "Cannot restore Kafka action state for test-action-state-0 from offset 4 because the committed cleanup boundary is 5");
        assertThat(error).isInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRejectsLegacyMarkerWhenCleanupBoundaryIsConfigured() {
        KafkaActionStateCleanupPlan plan =
                KafkaActionStateCleanupPlan.fromRecoveryMarkers(
                        "checkpoint-42",
                        List.of(
                                new KafkaActionStateRecoveryMarker(
                                        TEST_TOPIC,
                                        "test-topic-id:" + TEST_TOPIC,
                                        Map.of(0, 0L, 1, 0L))));
        KafkaActionStateStore cleanupAwareStore = cleanupAwareStore(committedCoordinator(plan));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> cleanupAwareStore.rebuildState(List.of(Map.of(0, 0L, 1, 0L))));

        assertThat(error)
                .hasRootCauseMessage(
                        "Checkpoint-aligned cleanup requires versioned Kafka recovery markers");
        assertThat(error).isNotInstanceOf(ActionStateReuseException.class);
    }

    /**
     * A legacy marker can't be restored with cleanup configured, so that must fail before its
     * partitions are compared, or BEST_EFFORT would treat it as unusable records.
     */
    @Test
    void testLegacyMarkerWithCleanupFailsBeforeItsPartitionsAreCompared() {
        KafkaActionStateCleanupPlan plan =
                KafkaActionStateCleanupPlan.fromRecoveryMarkers(
                        "checkpoint-42",
                        List.of(
                                new KafkaActionStateRecoveryMarker(
                                        TEST_TOPIC,
                                        "test-topic-id:" + TEST_TOPIC,
                                        Map.of(0, 0L, 1, 0L))));
        KafkaActionStateStore cleanupAwareStore = cleanupAwareStore(committedCoordinator(plan));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> cleanupAwareStore.rebuildState(List.of(Map.of(0, 0L))));

        assertThat(error)
                .isNotInstanceOf(ActionStateReuseException.class)
                .hasRootCauseMessage(
                        "Checkpoint-aligned cleanup requires versioned Kafka recovery markers");
    }

    @Test
    void testMixedMarkersFailBeforeTheirPartitionsAreCompared() {
        KafkaActionStateRecoveryMarker fullMarker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 0L, 1, 0L));
        KafkaActionStateRecoveryMarker partialMarker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 0L));

        for (List<Object> markers :
                List.<List<Object>>of(
                        List.of(fullMarker, Map.of(0, 0L)),
                        List.of(Map.of(0, 0L), fullMarker),
                        List.of(partialMarker, Map.of(0, 0L, 1, 0L)))) {
            RuntimeException error =
                    assertThrows(
                            RuntimeException.class,
                            () -> createStore(MAX_PARALLELISM).rebuildState(markers));

            assertThat(error)
                    .as("markers %s", markers)
                    .isNotInstanceOf(ActionStateReuseException.class)
                    .hasRootCauseMessage(
                            "Cannot restore from a mixture of versioned and legacy Kafka recovery markers");
        }
    }

    /**
     * A control topic that still describes a recreated data topic makes every later restore fail,
     * so the restore must fail now in every reuse mode rather than report unusable records.
     */
    @Test
    void testCleanupControlTopicForARecreatedTopicFailsBeforeTheMarkerIsChecked() {
        KafkaActionStateRecoveryMarker oldTopicMarker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "old-topic-id", Map.of(0, 0L, 1, 0L));
        KafkaActionStateStore cleanupAwareStore =
                cleanupAwareStore(
                        committedCoordinator(
                                KafkaActionStateCleanupPlan.fromRecoveryMarkers(
                                        "checkpoint-42", List.of(oldTopicMarker))));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> cleanupAwareStore.rebuildState(List.of(oldTopicMarker)));

        assertThat(error).isNotInstanceOf(ActionStateReuseException.class);
        assertThat(error.getCause())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ID old-topic-id")
                .hasMessageContaining("has ID test-topic-id:" + TEST_TOPIC)
                .hasMessageContaining(ActionStateStoreOptions.KAFKA_CLEANUP_CONTROL_TOPIC.getKey());
    }

    @Test
    void testCleanupControlTopicForAnotherPartitionCountFailsBeforeTheMarkerIsChecked() {
        KafkaActionStateRecoveryMarker onePartitionMarker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 0L));
        KafkaActionStateStore cleanupAwareStore =
                cleanupAwareStore(
                        committedCoordinator(
                                KafkaActionStateCleanupPlan.fromRecoveryMarkers(
                                        "checkpoint-42", List.of(onePartitionMarker))));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> cleanupAwareStore.rebuildState(List.of(onePartitionMarker)));

        assertThat(error).isNotInstanceOf(ActionStateReuseException.class);
        assertThat(error.getCause())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("partitions [0]")
                .hasMessageContaining("now has partitions [0, 1]")
                .hasMessageContaining(ActionStateStoreOptions.KAFKA_CLEANUP_CONTROL_TOPIC.getKey());
    }

    @Test
    void testRebuildStateRejectsMissingMarkerAfterCleanupWasCommitted() {
        KafkaActionStateCleanupPlan plan =
                KafkaActionStateCleanupPlan.fromRecoveryMarkers(
                        "checkpoint-42",
                        List.of(
                                new KafkaActionStateRecoveryMarker(
                                        TEST_TOPIC,
                                        "test-topic-id:" + TEST_TOPIC,
                                        Map.of(0, 5L, 1, 0L))));
        KafkaActionStateStore cleanupAwareStore = cleanupAwareStore(committedCoordinator(plan));

        RuntimeException error =
                assertThrows(
                        RuntimeException.class,
                        () -> cleanupAwareStore.rebuildState(Collections.emptyList()));

        assertThat(error)
                .hasRootCauseMessage(
                        "Cannot initialize Kafka action state without a recovery marker because cleanup boundary {0=5, 1=0} is committed");
        assertThat(error).isNotInstanceOf(ActionStateReuseException.class);
    }

    @Test
    void testRebuildStateRemovesTombstonedKeys() throws Exception {
        // Arrange - two state records followed by a tombstone for the first key
        List<Object> recoveryMarkers = List.of(Map.of(0, 0L, 1, 0L));
        String key1 = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        String key2 = generateKey(TEST_KEY, 2L, testAction, testEvent, MAX_PARALLELISM);
        mockConsumer.addRecord(
                new ConsumerRecord<>(TEST_TOPIC, 0, 0L, key1, valueBytes(testActionState)));
        mockConsumer.addRecord(
                new ConsumerRecord<>(TEST_TOPIC, 0, 1L, key2, valueBytes(testActionState)));
        mockConsumer.addRecord(new ConsumerRecord<>(TEST_TOPIC, 0, 2L, key1, null));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        3L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));

        actionStateStore.rebuildState(recoveryMarkers);
        assertThat(actionStates).doesNotContainKey(key1);
        assertThat(actionStates.get(key2)).isEqualTo(testActionState);
    }

    @Test
    void testCleanupMigrationMarkerAfterExistingTombstonesIsUsable() throws Exception {
        String stateKey = generateKey(TEST_KEY, 1L, testAction, testEvent, MAX_PARALLELISM);
        mockConsumer.addRecord(
                new ConsumerRecord<>(TEST_TOPIC, 0, 0L, stateKey, valueBytes(testActionState)));
        mockConsumer.addRecord(new ConsumerRecord<>(TEST_TOPIC, 0, 1L, stateKey, null));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        2L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        KafkaActionStateRecoveryMarker postTombstoneMarker =
                new KafkaActionStateRecoveryMarker(
                        TEST_TOPIC, "test-topic-id:" + TEST_TOPIC, Map.of(0, 2L, 1, 0L));
        KafkaActionStateCleanupPlan plan =
                KafkaActionStateCleanupPlan.fromRecoveryMarkers(
                        "post-tombstone-checkpoint", List.of(postTombstoneMarker));
        KafkaActionStateStore cleanupAwareStore = cleanupAwareStore(committedCoordinator(plan));

        cleanupAwareStore.rebuildState(List.of(postTombstoneMarker));

        assertThat(actionStates).isEmpty();
    }

    private static class TestAppender extends AbstractAppender {

        private final List<String> messages = Collections.synchronizedList(new ArrayList<>());

        private TestAppender(String name) {
            super(name, null, PatternLayout.newBuilder().withPattern("%msg").build(), true, null);
        }

        @Override
        public void append(LogEvent event) {
            messages.add(event.getMessage().getFormattedMessage());
        }

        private List<String> getMessages() {
            return messages;
        }
    }
    /**
     * After recovery, only the keys accepted by the ownership filter should enter the in-memory
     * cache. Here key "A" is owned and "B" is foreign, so "B" must be skipped while "A" is kept.
     */
    @Test
    void testRebuildStateFiltersForeignKeys() throws Exception {
        String keyA = "A";
        String keyB = "B";
        String stateKeyA = generateKey(keyA, 1L, testAction, testEvent, MAX_PARALLELISM);
        String stateKeyB = generateKey(keyB, 1L, testAction, testEvent, MAX_PARALLELISM);

        long offset = 0L;
        mockConsumer.addRecord(
                new ConsumerRecord<>(
                        TEST_TOPIC, 0, offset++, stateKeyA, valueBytes(testActionState)));
        mockConsumer.addRecord(
                new ConsumerRecord<>(
                        TEST_TOPIC, 0, offset++, stateKeyB, valueBytes(testActionState)));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        offset,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));

        List<Object> recoveryMarkers = List.of(Map.of(0, 0L, 1, 0L));

        int ownedKeyGroup = ActionStateUtil.parseKeyGroup(stateKeyA);
        actionStateStore.setOwnershipFilter(kg -> kg == ownedKeyGroup);
        actionStateStore.rebuildState(recoveryMarkers);

        assertThat(actionStates).containsKey(stateKeyA);
        assertThat(actionStates).doesNotContainKey(stateKeyB);
        assertThat(actionStateStore.get(keyA, 1L, testAction, testEvent))
                .isEqualTo(testActionState);
        assertThat(actionStateStore.get(keyB, 1L, testAction, testEvent)).isNull();
    }

    /**
     * When no ownership filter is set, rebuildState retains every key — the original behavior is
     * preserved (important for the in-memory and test backends).
     */
    @Test
    void testRebuildStateKeepsAllKeysWhenNoFilter() throws Exception {
        String stateKeyA = generateKey("A", 1L, testAction, testEvent, MAX_PARALLELISM);
        String stateKeyB = generateKey("B", 1L, testAction, testEvent, MAX_PARALLELISM);

        long offset = 0L;
        mockConsumer.addRecord(
                new ConsumerRecord<>(
                        TEST_TOPIC, 0, offset++, stateKeyA, valueBytes(testActionState)));
        mockConsumer.addRecord(
                new ConsumerRecord<>(
                        TEST_TOPIC, 0, offset++, stateKeyB, valueBytes(testActionState)));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        offset,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));

        List<Object> recoveryMarkers = List.of(Map.of(0, 0L, 1, 0L));

        actionStateStore.rebuildState(recoveryMarkers);

        assertThat(actionStates).containsKey(stateKeyA);
        assertThat(actionStates).containsKey(stateKeyB);
    }

    /**
     * Regression test for cross-key pruning: a numeric business key must not match another record's
     * sequence-number segment. Here business key 1 at seqNum 5 collides, on substring matching,
     * with pruning business key 5 — segment-exact matching must keep it.
     */
    @Test
    void testPruneStateDoesNotCrossNumericKeyAndSeqNum() throws Exception {
        String keyOneAtSeqFive = generateKey(1L, 5L, testAction, testEvent, MAX_PARALLELISM);
        String keyFiveAtSeqThree = generateKey(5L, 3L, testAction, testEvent, MAX_PARALLELISM);
        actionStates.put(keyOneAtSeqFive, testActionState);
        actionStates.put(keyFiveAtSeqThree, testActionState);

        actionStateStore.pruneState(5L, 10L);

        // Key 5's record (seqNum 3 <= 10) is pruned; key 1's record must survive even though its
        // seqNum segment ("_5_") textually contains the pruned business key.
        assertThat(actionStates).containsKey(keyOneAtSeqFive);
        assertThat(actionStates).doesNotContainKey(keyFiveAtSeqThree);
    }

    /**
     * The divergence cleanup inside {@code get()} must also be scoped to the requested business
     * key: a cache miss for one key must not evict another key's newer states.
     */
    @Test
    void testGetCleanupIsScopedToRequestedKey() throws Exception {
        String otherKeyNewerState =
                generateKey("other-key", 9L, testAction, testEvent, MAX_PARALLELISM);
        actionStates.put(otherKeyNewerState, testActionState);

        // Cache miss for TEST_KEY at seqNum 1 triggers cleanup of states with seqNum > 1.
        assertNull(actionStateStore.get(TEST_KEY, 1L, testAction, testEvent));

        assertThat(actionStates).containsKey(otherKeyNewerState);
    }

    @Test
    void testGetCleanupSeparatesTypedKeysWithSameStringForm() throws Exception {
        KafkaActionStateStore collisionStore = createStore(1);
        String stringKeyNewerState = generateKey("1", 9L, testAction, testEvent, 1);
        actionStates.put(stringKeyNewerState, testActionState);

        assertThat(collisionStore.get(1L, 1L, testAction, testEvent)).isNull();

        assertThat(actionStates).containsKey(stringKeyNewerState);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testPruneSeparatesTypedKeysWithSameStringForm(boolean tombstoneEnabled) throws Exception {
        AgentConfiguration config = new AgentConfiguration();
        config.set(ActionStateStoreOptions.KAFKA_TOMBSTONE_ENABLED, tombstoneEnabled);
        KafkaActionStateStore collisionStore =
                new KafkaActionStateStore(
                        actionStates,
                        config,
                        mockProducer,
                        mockConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(1));
        String numericState = generateKey(1L, 1L, testAction, testEvent, 1);
        String stringState = generateKey("1", 1L, testAction, testEvent, 1);
        actionStates.put(numericState, testActionState);
        actionStates.put(stringState, testActionState);

        collisionStore.pruneState(1L, 1L);

        assertThat(actionStates).doesNotContainKey(numericState).containsKey(stringState);
        if (tombstoneEnabled) {
            assertThat(mockProducer.history())
                    .extracting(ProducerRecord::key)
                    .containsExactly(numericState);
            assertThat(mockProducer.history())
                    .extracting(ProducerRecord::value)
                    .containsOnlyNulls();
        } else {
            assertThat(mockProducer.history()).isEmpty();
        }
    }

    /** Malformed fields fail recovery before a record enters the cache. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testRebuildStateRejectsUnrecognizedFormatKeys(boolean tombstone) {
        String legacyKey = "12_1_event-uuid_action-uuid_business-key";
        mockConsumer.addRecord(
                new ConsumerRecord<>(
                        TEST_TOPIC,
                        0,
                        0L,
                        legacyKey,
                        tombstone ? null : valueBytes(testActionState)));

        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        1L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));

        List<Object> recoveryMarkers = List.of(Map.of(0, 0L, 1, 0L));
        actionStateStore.setOwnershipFilter(kg -> true);

        RuntimeException failure =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(recoveryMarkers));

        assertThat(failure)
                .isInstanceOf(ActionStateReuseException.class)
                .cause()
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid event UUID");
    }

    /** A current-format key with a nonnumeric key-group fails recovery instead of being dropped. */
    @Test
    void testRebuildStateRejectsKeyWithUnparsableKeyGroup() throws Exception {
        String valid = generateKey("A", 1L, testAction, testEvent, MAX_PARALLELISM);
        String unparseableGroupKey = "not-a-number" + valid.substring(valid.indexOf('_'));
        mockConsumer.addRecord(
                new ConsumerRecord<>(
                        TEST_TOPIC, 0, 0L, unparseableGroupKey, valueBytes(testActionState)));

        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        1L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));

        List<Object> recoveryMarkers = List.of(Map.of(0, 0L, 1, 0L));
        actionStateStore.setOwnershipFilter(kg -> true);

        RuntimeException failure =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(recoveryMarkers));

        assertThat(failure)
                .isInstanceOf(ActionStateReuseException.class)
                .cause()
                .cause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid key-group");
    }

    /**
     * A record that can't be read discards what was already rebuilt, so a restore that continues
     * starts from an empty cache and a marker at the current end offsets.
     */
    @Test
    void testRebuildStateDiscardsRebuiltStateWhenARecordCannotBeRead() throws Exception {
        String valid = generateKey("A", 1L, testAction, testEvent, MAX_PARALLELISM);
        String unparseableGroupKey = "not-a-number" + valid.substring(valid.indexOf('_'));
        mockConsumer.addRecord(
                new ConsumerRecord<>(TEST_TOPIC, 0, 0L, valid, valueBytes(testActionState)));
        mockConsumer.addRecord(
                new ConsumerRecord<>(
                        TEST_TOPIC, 0, 1L, unparseableGroupKey, valueBytes(testActionState)));
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        2L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));

        RuntimeException failure =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(Map.of(0, 0L, 1, 0L))));

        assertThat(failure)
                .isInstanceOf(ActionStateReuseException.class)
                .hasMessage("Failed to rebuild state from Kafka");
        assertThat(failure.getCause())
                .hasMessage(
                        "Cannot read the key of the Kafka action-state record at test-action-state-0 offset 1");
        assertThat(actionStates).isEmpty();
        assertThat(
                        ((KafkaActionStateRecoveryMarker) actionStateStore.getRecoveryMarker())
                                .getOffsets())
                .isEqualTo(Map.of(0, 2L, 1, 0L));
    }

    /**
     * Every subtask replays every partition, so a record that can't be read must fail only the
     * subtask that owns it; the others keep their stored records.
     */
    @Test
    void testUnreadableRecordFailsOnlyTheSubtaskThatOwnsIt() throws Exception {
        String readableKey = generateKey("A", 1L, testAction, testEvent, MAX_PARALLELISM);
        String unreadableKey = generateKey("B", 1L, testAction, testEvent, MAX_PARALLELISM);
        int readableKeyGroup = ActionStateUtil.parseKeyGroup(readableKey);
        Map<String, ActionState> ownerStates = new ActionStateCache();
        MockConsumer<String, byte[]> ownerConsumer = twoPartitionConsumer();
        for (MockConsumer<String, byte[]> consumer : List.of(mockConsumer, ownerConsumer)) {
            consumer.addRecord(
                    new ConsumerRecord<>(
                            TEST_TOPIC, 0, 0L, readableKey, valueBytes(testActionState)));
            consumer.addRecord(
                    new ConsumerRecord<>(
                            TEST_TOPIC,
                            0,
                            1L,
                            unreadableKey,
                            "not an action state".getBytes(StandardCharsets.UTF_8)));
            consumer.updateEndOffsets(
                    Map.of(
                            new TopicPartition(TEST_TOPIC, 0),
                            2L,
                            new TopicPartition(TEST_TOPIC, 1),
                            0L));
        }
        actionStateStore.setOwnershipFilter(keyGroup -> keyGroup == readableKeyGroup);
        actionStateStore.rebuildState(List.of(Map.of(0, 0L, 1, 0L)));

        try (KafkaActionStateStore ownerStore =
                new KafkaActionStateStore(
                        ownerStates,
                        new AgentConfiguration(),
                        new MockProducer<>(
                                true,
                                new ActionStateKeyPartitioner(),
                                new StringSerializer(),
                                new ActionStateKafkaSeder()),
                        ownerConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM))) {
            ownerStore.setOwnershipFilter(keyGroup -> keyGroup != readableKeyGroup);
            RuntimeException failure =
                    assertThrows(
                            RuntimeException.class,
                            () -> ownerStore.rebuildState(List.of(Map.of(0, 0L, 1, 0L))));

            assertThat(failure).isInstanceOf(ActionStateReuseException.class);
            assertThat(failure.getCause())
                    .hasMessage(
                            "Cannot read the Kafka action-state record at test-action-state-0 offset 1");
        }
        assertThat(actionStates).containsOnlyKeys(readableKey);
        assertThat(ownerStates).isEmpty();
    }

    @Test
    void testRebuildConsumerLeavesValuesForReplayToRead() {
        assertThat(actionStateStore.createConsumerProp())
                .containsEntry(
                        ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG,
                        ByteArrayDeserializer.class.getName());
    }

    /** A fetch failure doesn't show whether the records are usable, so it isn't a reuse failure. */
    @Test
    void testRebuildStateDoesNotReportFetchFailureAsReuseFailure() {
        mockConsumer.updateEndOffsets(
                Map.of(
                        new TopicPartition(TEST_TOPIC, 0),
                        1L,
                        new TopicPartition(TEST_TOPIC, 1),
                        0L));
        mockConsumer.setPollException(new KafkaException("fetch failed"));

        RuntimeException failure =
                assertThrows(
                        RuntimeException.class,
                        () -> actionStateStore.rebuildState(List.of(Map.of(0, 0L, 1, 0L))));

        assertThat(failure)
                .isNotInstanceOf(ActionStateReuseException.class)
                .hasRootCauseMessage("fetch failed");
    }

    private KafkaActionStateStore cleanupAwareStore(
            KafkaActionStateCleanupCoordinator coordinator) {
        return new KafkaActionStateStore(
                actionStates,
                new AgentConfiguration(),
                mockProducer,
                mockConsumer,
                TEST_TOPIC,
                createKeyEncoder(MAX_PARALLELISM),
                coordinator);
    }

    private static KafkaActionStateCleanupCoordinator committedCoordinator(
            KafkaActionStateCleanupPlan plan) {
        KafkaActionStateCleanupCoordinator.Operation operation =
                KafkaActionStateCleanupCoordinator.Operation.committed(plan);
        return new KafkaActionStateCleanupCoordinator(
                new KafkaActionStateCleanupCoordinator.Transport() {
                    @Override
                    public KafkaActionStateCleanupCoordinator.TopicMetadata describeTopic(
                            String topic) {
                        return new KafkaActionStateCleanupCoordinator.TopicMetadata(
                                plan.getTopicId(), Set.copyOf(plan.getOffsets().keySet()));
                    }

                    @Override
                    public Map<String, KafkaActionStateCleanupCoordinator.Operation>
                            readOperations() {
                        return Map.of(plan.getPlanId(), operation);
                    }

                    @Override
                    public void append(KafkaActionStateCleanupCoordinator.Operation value) {}

                    @Override
                    public void validateDataTopicConfiguration(String topic) {}

                    @Override
                    public void validateOffsetsAvailable(
                            String topic, String topicId, Map<Integer, Long> offsets) {}

                    @Override
                    public void deleteBefore(
                            String topic, String topicId, Map<Integer, Long> offsets) {}

                    @Override
                    public void close() {}
                });
    }

    /** Contract: the consumer is closed even when closing the producer throws. */
    @Test
    @SuppressWarnings("unchecked")
    void testCloseClosesConsumerWhenProducerCloseFails() {
        Producer<String, ActionState> failingProducer = mock(Producer.class);
        Consumer<String, byte[]> consumer = mock(Consumer.class);
        doThrow(new RuntimeException("producer close failed")).when(failingProducer).close();

        KafkaActionStateStore store =
                new KafkaActionStateStore(
                        actionStates,
                        new AgentConfiguration(),
                        failingProducer,
                        consumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM));

        assertThrows(RuntimeException.class, store::close);

        verify(consumer).close();
    }

    /**
     * Contract: when both closes fail, the producer's exception is the one thrown and the
     * consumer's is attached to it as a suppressed exception, so neither failure is lost.
     */
    @Test
    @SuppressWarnings("unchecked")
    void testCloseKeepsProducerFailureWhenBothCloseFail() {
        Producer<String, ActionState> failingProducer = mock(Producer.class);
        Consumer<String, byte[]> failingConsumer = mock(Consumer.class);
        RuntimeException producerFailure = new RuntimeException("producer close failed");
        RuntimeException consumerFailure = new RuntimeException("consumer close failed");
        doThrow(producerFailure).when(failingProducer).close();
        doThrow(consumerFailure).when(failingConsumer).close();

        KafkaActionStateStore store =
                new KafkaActionStateStore(
                        actionStates,
                        new AgentConfiguration(),
                        failingProducer,
                        failingConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM));

        RuntimeException thrown = assertThrows(RuntimeException.class, store::close);

        assertThat(thrown).isSameAs(producerFailure);
        assertThat(thrown.getSuppressed()).containsExactly(consumerFailure);
    }

    /**
     * Contract: when only the consumer close fails, its exception reaches the caller unchanged,
     * with nothing attached as suppressed.
     */
    @Test
    @SuppressWarnings("unchecked")
    void testCloseThrowsConsumerFailureWhenOnlyConsumerCloseFails() {
        Producer<String, ActionState> producer = mock(Producer.class);
        Consumer<String, byte[]> failingConsumer = mock(Consumer.class);
        RuntimeException consumerFailure = new RuntimeException("consumer close failed");
        doThrow(consumerFailure).when(failingConsumer).close();

        KafkaActionStateStore store =
                new KafkaActionStateStore(
                        actionStates,
                        new AgentConfiguration(),
                        producer,
                        failingConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM));

        RuntimeException thrown = assertThrows(RuntimeException.class, store::close);

        assertThat(thrown).isSameAs(consumerFailure);
        assertThat(thrown.getSuppressed()).isEmpty();
    }

    /**
     * Contract: when closing the producer throws a non-{@code Exception} {@code Throwable}, the
     * consumer is still closed and the throwable reaches the caller unchanged.
     */
    @Test
    @SuppressWarnings("unchecked")
    void testCloseClosesConsumerWhenProducerCloseThrowsError() {
        Producer<String, ActionState> failingProducer = mock(Producer.class);
        Consumer<String, byte[]> consumer = mock(Consumer.class);
        NoClassDefFoundError producerFailure =
                new NoClassDefFoundError("simulated teardown failure");
        doThrow(producerFailure).when(failingProducer).close();

        KafkaActionStateStore store =
                new KafkaActionStateStore(
                        actionStates,
                        new AgentConfiguration(),
                        failingProducer,
                        consumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM));

        assertThat(catchThrowable(store::close)).isSameAs(producerFailure);

        verify(consumer).close();
    }

    /**
     * Contract: when the producer close fails and the consumer close then throws a non-{@code
     * Exception} {@code Throwable}, the producer's exception stays the failure the caller sees and
     * the consumer's throwable is attached as suppressed.
     */
    @Test
    @SuppressWarnings("unchecked")
    void testCloseKeepsProducerFailureWhenConsumerCloseThrowsError() {
        Producer<String, ActionState> failingProducer = mock(Producer.class);
        Consumer<String, byte[]> failingConsumer = mock(Consumer.class);
        RuntimeException producerFailure = new RuntimeException("producer close failed");
        NoClassDefFoundError consumerFailure =
                new NoClassDefFoundError("simulated teardown failure");
        doThrow(producerFailure).when(failingProducer).close();
        doThrow(consumerFailure).when(failingConsumer).close();

        KafkaActionStateStore store =
                new KafkaActionStateStore(
                        actionStates,
                        new AgentConfiguration(),
                        failingProducer,
                        failingConsumer,
                        TEST_TOPIC,
                        createKeyEncoder(MAX_PARALLELISM));

        Throwable thrown = catchThrowable(store::close);

        assertThat(thrown).isSameAs(producerFailure);
        assertThat(thrown.getSuppressed()).containsExactly(consumerFailure);
    }

    /** Contract: both the producer and the consumer are closed when neither close fails. */
    @Test
    void testCloseClosesProducerAndConsumer() throws Exception {
        actionStateStore.close();

        assertThat(mockProducer.closed()).isTrue();
        assertThat(mockConsumer.closed()).isTrue();
    }
}
