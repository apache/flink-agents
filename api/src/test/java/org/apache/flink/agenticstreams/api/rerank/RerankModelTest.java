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

package org.apache.flink.agenticstreams.api.rerank;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.chat.messages.TextBlock;
import org.apache.flink.agenticstreams.api.resource.ResourceContext;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceType;
import org.apache.flink.api.common.ExecutionConfig;
import org.apache.flink.api.java.typeutils.runtime.kryo.KryoSerializer;
import org.apache.flink.core.memory.DataInputDeserializer;
import org.apache.flink.core.memory.DataOutputSerializer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Unit tests for {@link RerankHit}, {@link RerankResult}, and {@link BaseRerankModelSetup}. */
class RerankModelTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void rerankResultAndHitRoundTripAndPreserveImmutability() throws Exception {
        RerankHit withDoc = new RerankHit(0, 0.92, TextBlock.of("candidate"));
        RerankHit withoutDoc = new RerankHit(1, 0.45, null);
        Map<String, Object> usageWithNull = Collections.singletonMap("cached_tokens", null);
        RerankResult result =
                new RerankResult(List.of(withDoc, withoutDoc), usageWithNull, "req-1");

        String json = MAPPER.writeValueAsString(result);
        RerankResult restored = MAPPER.readValue(json, RerankResult.class);

        assertThat(restored).isEqualTo(result).hasSameHashCodeAs(result);
        assertThat(restored.toString()).isEqualTo(result.toString());
        assertThat(restored.getResults()).containsExactly(withDoc, withoutDoc);
        assertThat(restored.getResults().get(0).getDocument()).isEqualTo(TextBlock.of("candidate"));
        assertThat(restored.getResults().get(1).getDocument()).isNull();
        assertThat(restored.getUsage()).containsEntry("cached_tokens", null);
        assertThat(restored.getRequestId()).isEqualTo("req-1");

        assertThatThrownBy(() -> restored.getResults().add(withDoc))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> restored.getUsage().put("extra", 1))
                .isInstanceOf(UnsupportedOperationException.class);

        RerankResult nullUsage = new RerankResult(List.of(), null, null);
        assertThat(nullUsage.getUsage()).isEmpty();
        assertThat(nullUsage.getResults()).isEmpty();

        assertThatThrownBy(() -> new RerankResult(null, Map.of(), null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("results");
    }

    @Test
    void emptyResultsAndUsageSurviveKryoRoundTrip() throws Exception {
        for (RerankResult original :
                List.of(
                        new RerankResult(List.of(), null, null),
                        new RerankResult(List.of(), Map.of(), "empty"))) {
            RerankResult restored = kryoRoundTrip(original);
            assertThat(restored.getResults()).isEmpty();
            assertThat(restored.getUsage()).isEmpty();
            assertThat(restored).isEqualTo(original).hasSameHashCodeAs(original);
            assertThatThrownBy(() -> restored.getResults().add(new RerankHit(0, 1.0, null)))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> restored.getUsage().put("extra", 1))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    void populatedResultSurvivesKryoRoundTrip() throws Exception {
        RerankHit withDoc = new RerankHit(0, 0.92, TextBlock.of("candidate"));
        RerankHit withoutDoc = new RerankHit(1, 0.45, null);
        List<RerankHit> hits = new ArrayList<>(List.of(withDoc, withoutDoc));
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("tokens", 42);
        usage.put("cached_tokens", null);
        RerankResult original = new RerankResult(hits, usage, "req-1");
        hits.clear();
        usage.clear();

        RerankResult restored = kryoRoundTrip(original);
        assertThat(restored).isEqualTo(original).hasSameHashCodeAs(original);
        assertThat(restored.getResults()).containsExactly(withDoc, withoutDoc);
        assertThat(restored.getUsage())
                .containsEntry("tokens", 42)
                .containsEntry("cached_tokens", null);
        assertThat(restored.getUsage().keySet()).containsExactly("tokens", "cached_tokens");
        assertThat(restored.getRequestId()).isEqualTo("req-1");
        assertThatThrownBy(() -> restored.getResults().add(withDoc))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> restored.getUsage().put("extra", 1))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsNullHit() {
        assertThatThrownBy(() -> new RerankResult(Collections.singletonList(null), Map.of(), null))
                .isInstanceOf(NullPointerException.class);
    }

    private static RerankResult kryoRoundTrip(RerankResult result) throws Exception {
        KryoSerializer<RerankResult> serializer =
                new KryoSerializer<>(
                        RerankResult.class, new ExecutionConfig().getSerializerConfig());
        DataOutputSerializer output = new DataOutputSerializer(128);
        serializer.serialize(result, output);
        return serializer.deserialize(new DataInputDeserializer(output.getCopyOfBuffer()));
    }

    @Test
    void setupBorrowsTheNamedConnectionUntilClose() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        BaseRerankModelConnection connection = mock(BaseRerankModelConnection.class);
        when(context.getResource("server", ResourceType.RERANK_MODEL_CONNECTION))
                .thenReturn(connection);
        BaseRerankModelSetup setup =
                new BaseRerankModelSetup(
                        new ResourceDescriptor(
                                "dummy", Map.of("connection", "server", "model", "ranker")),
                        context) {
                    @Override
                    protected Map<String, Object> getModelParameters() {
                        return Map.of("top_n", 3, "instruct", "rank");
                    }
                };
        assertThatThrownBy(setup::getConnection).isInstanceOf(IllegalStateException.class);
        setup.open();
        setup.open();
        assertThat(setup.getConnection()).isSameAs(connection);
        assertThat(setup.getModel()).isEqualTo("ranker");
        verify(context).getResource("server", ResourceType.RERANK_MODEL_CONNECTION);
        TextBlock query = TextBlock.of("query");
        List<TextBlock> documents = List.of(TextBlock.of("candidate"));
        Duration timeout = Duration.ofSeconds(3);
        assertThatThrownBy(() -> setup.rerank(query, documents, Map.of("model", "other")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model");
        setup.rerank(query, documents, Map.of("top_n", 1), timeout);
        verify(connection)
                .rerank(
                        "ranker",
                        query,
                        documents,
                        Map.of("top_n", 1, "instruct", "rank"),
                        timeout);
        setup.close();
        assertThatThrownBy(setup::getConnection).isInstanceOf(IllegalStateException.class);
        verifyNoMoreInteractions(connection);
    }

    @Test
    void baseRerankModelOverloadsDelegateWithDefaults() throws Exception {
        ResourceContext context = mock(ResourceContext.class);
        BaseRerankModelConnection connection = mock(BaseRerankModelConnection.class);
        when(context.getResource("server", ResourceType.RERANK_MODEL_CONNECTION))
                .thenReturn(connection);
        BaseRerankModelSetup setup =
                new BaseRerankModelSetup(
                        new ResourceDescriptor(
                                "dummy", Map.of("connection", "server", "model", "ranker")),
                        context) {};
        setup.open();
        assertThat(setup.getResourceType()).isEqualTo(ResourceType.RERANK_MODEL);
        TextBlock query = TextBlock.of("q");
        List<TextBlock> docs = List.of(TextBlock.of("d1"));
        RerankResult expected = new RerankResult(List.of(), Map.of(), "req-delegated");
        when(connection.rerank("ranker", query, docs, Map.of(), null)).thenReturn(expected);
        assertThat(setup.rerank(query, docs)).isSameAs(expected);
        assertThat(setup.rerank(query, docs, null)).isSameAs(expected);
    }
}
