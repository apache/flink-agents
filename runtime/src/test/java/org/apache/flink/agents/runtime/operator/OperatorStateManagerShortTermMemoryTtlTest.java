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

package org.apache.flink.agents.runtime.operator;

import org.apache.flink.agents.api.agents.AgentExecutionOptions;
import org.apache.flink.agents.api.agents.ShortTermMemoryTtlUpdate;
import org.apache.flink.agents.api.configuration.DurationUtils;
import org.apache.flink.agents.api.context.MemoryObject;
import org.apache.flink.agents.plan.AgentConfiguration;
import org.apache.flink.agents.plan.AgentPlan;
import org.apache.flink.agents.runtime.memory.CachedMemoryStore;
import org.apache.flink.agents.runtime.memory.MemoryObjectImpl;
import org.apache.flink.api.common.functions.RuntimeContext;
import org.apache.flink.api.common.state.MapStateDescriptor;
import org.apache.flink.api.common.state.StateTtlConfig;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.runtime.state.hashmap.HashMapStateBackend;
import org.apache.flink.state.rocksdb.EmbeddedRocksDBStateBackend;
import org.apache.flink.streaming.util.KeyedOneInputStreamOperatorTestHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Short-term memory state TTL is applied when keyed state is registered. Flink stores that TTL in
 * whole milliseconds, so a positive duration is truncated with {@link java.time.Duration#toMillis}
 * before {@link StateTtlConfig} is built. A positive duration that converts to {@code 0} ms is
 * rejected when the job is submitted, not here.
 */
class OperatorStateManagerShortTermMemoryTtlTest {

    private static final String OPTION_KEY =
            AgentExecutionOptions.SHORT_TERM_MEMORY_STATE_TTL.getKey();

    @ParameterizedTest
    @ValueSource(strings = {"0 ms", "0 s", "-1 ms", "-1 us"})
    void nonPositiveTtlDisablesExpiration(String ttl) throws Exception {
        StateTtlConfig ttlConfig = shortTermMemoryDescriptor(configuration(ttl)).getTtlConfig();

        assertThat(ttlConfig.isEnabled()).isFalse();
    }

    @Test
    void unsetAndNullTtlDisableExpiration() throws Exception {
        assertThat(shortTermMemoryDescriptor(new AgentConfiguration()).getTtlConfig().isEnabled())
                .isFalse();

        AgentConfiguration nullTtl =
                new AgentConfiguration(Collections.singletonMap(OPTION_KEY, null));
        assertThat(shortTermMemoryDescriptor(nullTtl).getTtlConfig().isEnabled()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1 ms", "1000 us", "1 min", "1500 us", "1001 us"})
    void positiveTtlUsesTruncatedMilliseconds(String ttl) throws Exception {
        StateTtlConfig ttlConfig = shortTermMemoryDescriptor(configuration(ttl)).getTtlConfig();
        java.time.Duration parsed = DurationUtils.parse(ttl);

        assertThat(ttlConfig.isEnabled()).isTrue();
        assertThat(ttlConfig.getTimeToLive())
                .isEqualTo(java.time.Duration.ofMillis(parsed.toMillis()));
    }

    @ParameterizedTest(name = "field enumeration with {1} (RocksDB = {0})")
    @CsvSource({
        "false, ON_READ_AND_WRITE",
        "true, ON_READ_AND_WRITE",
        "false, ON_CREATE_AND_WRITE",
        "true, ON_CREATE_AND_WRITE"
    })
    void fieldEnumerationRespectsTtl(boolean rocksDb, ShortTermMemoryTtlUpdate updateType)
            throws Exception {
        AgentConfiguration config = configuration("100 ms");
        config.set(AgentExecutionOptions.SHORT_TERM_MEMORY_STATE_TTL_UPDATE_TYPE, updateType);
        AgentPlan plan = new AgentPlan(Map.of(), Map.of(), config);
        try (KeyedOneInputStreamOperatorTestHarness<String, String, Object> harness =
                new KeyedOneInputStreamOperatorTestHarness<>(
                        new ActionExecutionOperatorFactory<>(plan, true),
                        key -> key,
                        Types.STRING)) {
            harness.setStateBackend(
                    rocksDb ? new EmbeddedRocksDBStateBackend() : new HashMapStateBackend());
            harness.open();
            ActionExecutionOperator<?, ?> operator =
                    (ActionExecutionOperator<?, ?>) harness.getOperator();
            operator.setCurrentKey("key");
            harness.setStateTtlProcessingTime(0);
            CachedMemoryStore store =
                    new CachedMemoryStore(
                            operator.getOperatorStateManager().getShortTermMemState());
            MemoryObject memory =
                    new MemoryObjectImpl(
                            MemoryObject.MemoryType.SHORT_TERM,
                            store,
                            MemoryObjectImpl.ROOT_KEY,
                            new ArrayList<>());
            memory.set("old", 1);
            store.persistCache();

            harness.setStateTtlProcessingTime(60);
            memory.set("fresh", 2);
            memory.set("nullable", null);
            store.persistCache();

            harness.setStateTtlProcessingTime(120);
            assertThat(memory.getFields()).containsOnly(entry("fresh", 2), entry("nullable", null));

            harness.setStateTtlProcessingTime(150);
            assertThat(memory.getFieldNames()).containsExactlyInAnyOrder("fresh", "nullable");

            // Only the read at 150 ms can keep "fresh" visible at 230 ms.
            harness.setStateTtlProcessingTime(230);
            assertThat(memory.isExist("fresh"))
                    .isEqualTo(updateType == ShortTermMemoryTtlUpdate.ON_READ_AND_WRITE);
        }
    }

    private static AgentConfiguration configuration(String ttl) {
        return new AgentConfiguration(Map.of(OPTION_KEY, ttl));
    }

    @SuppressWarnings("unchecked")
    private static MapStateDescriptor<String, MemoryObjectImpl.MemoryItem>
            shortTermMemoryDescriptor(AgentConfiguration configuration) throws Exception {
        RuntimeContext runtimeContext = mock(RuntimeContext.class);
        List<MapStateDescriptor<?, ?>> descriptors = new ArrayList<>();
        doAnswer(
                        invocation -> {
                            descriptors.add(invocation.getArgument(0));
                            return null;
                        })
                .when(runtimeContext)
                .getMapState(any(MapStateDescriptor.class));
        new OperatorStateManager().initializeKeyedStates(runtimeContext, configuration);
        return (MapStateDescriptor<String, MemoryObjectImpl.MemoryItem>)
                descriptors.stream()
                        .filter(descriptor -> "shortTermMemory".equals(descriptor.getName()))
                        .findFirst()
                        .orElseThrow();
    }
}
