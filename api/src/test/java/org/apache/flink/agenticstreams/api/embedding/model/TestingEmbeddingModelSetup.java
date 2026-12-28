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

package org.apache.flink.agenticstreams.api.embedding.model;

import org.apache.flink.agenticstreams.api.chat.messages.DataContentBlock;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Returns fixed vectors for text inputs in vector store tests. */
public final class TestingEmbeddingModelSetup extends BaseEmbeddingModelSetup {
    private final Map<String, float[]> vectors;

    public TestingEmbeddingModelSetup(Map<String, float[]> vectors) {
        super(new ResourceDescriptor("test", Map.of("connection", "test")), null);
        this.vectors = vectors;
    }

    @Override
    public Map<String, Object> getParameters() {
        return Map.of();
    }

    @Override
    public EmbeddingResult<List<float[]>> embed(
            List<? extends DataContentBlock> blocks, Map<String, Object> parameters) {
        List<float[]> result = new ArrayList<>();
        for (String text : EmbeddingModelUtils.requireTextInputs(blocks, "test")) {
            float[] vector = Objects.requireNonNull(vectors.get(text), "Unexpected text " + text);
            result.add(vector.clone());
        }
        return new EmbeddingResult<>(result, null);
    }
}
