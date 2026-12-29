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
package org.apache.flink.agenticstreams.integration.test;

import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.EventType;
import org.apache.flink.agenticstreams.api.InputEvent;
import org.apache.flink.agenticstreams.api.OutputEvent;
import org.apache.flink.agenticstreams.api.agents.Agent;
import org.apache.flink.agenticstreams.api.annotation.Action;
import org.apache.flink.agenticstreams.api.annotation.EmbeddingModelConnection;
import org.apache.flink.agenticstreams.api.annotation.EmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.context.RunnerContext;
import org.apache.flink.agenticstreams.api.embedding.model.BaseEmbeddingModelSetup;
import org.apache.flink.agenticstreams.api.resource.ResourceDescriptor;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.resource.ResourceType;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Embeds each input through the provider selected by the test. */
public class EmbeddingIntegrationAgent extends Agent {
    public static final String OLLAMA_MODEL = "nomic-embed-text";
    public static final String OPENAI_MODEL = "text-embedding-3-small";

    @EmbeddingModelConnection
    public static ResourceDescriptor embeddingConnection() {
        String provider = System.getProperty("MODEL_PROVIDER", "OLLAMA");
        if (provider.equals("OLLAMA")) {
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.EmbeddingModel.OLLAMA_CONNECTION)
                    .addInitialArgument("host", "http://localhost:11434")
                    .build();
        } else if (provider.equals("OPENAI")) {
            return ResourceDescriptor.Builder.newBuilder(
                            ResourceName.EmbeddingModel.OPENAI_CONNECTION)
                    .addInitialArgument("api_key", System.getenv().get("OPENAI_API_KEY"))
                    .addInitialArgument("timeout", Duration.ofSeconds(60))
                    .build();
        } else {
            throw new RuntimeException(String.format("Unknown model provider %s", provider));
        }
    }

    @EmbeddingModelSetup
    public static ResourceDescriptor embeddingModel() {
        String provider = System.getProperty("MODEL_PROVIDER", "OLLAMA");
        if (provider.equals("OLLAMA")) {
            return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.OLLAMA_SETUP)
                    .addInitialArgument("connection", "embeddingConnection")
                    .addInitialArgument("model", OLLAMA_MODEL)
                    .build();
        } else if (provider.equals("OPENAI")) {
            return ResourceDescriptor.Builder.newBuilder(ResourceName.EmbeddingModel.OPENAI_SETUP)
                    .addInitialArgument("connection", "embeddingConnection")
                    .addInitialArgument("model", OPENAI_MODEL)
                    .addInitialArgument("dimensions", 256)
                    .build();
        } else {
            throw new RuntimeException(String.format("Unknown model provider %s", provider));
        }
    }

    @Action(EventType.InputEvent)
    public static void embed(Event event, RunnerContext ctx) throws Exception {
        String text = (String) InputEvent.fromEvent(event).getInput();
        BaseEmbeddingModelSetup model =
                (BaseEmbeddingModelSetup)
                        ctx.getResource("embeddingModel", ResourceType.EMBEDDING_MODEL);
        float[] embedding = model.embed(text).getEmbeddings();
        Map<String, Object> output = new HashMap<>();
        output.put("text", text);
        output.put("embedding", embedding);
        ctx.sendEvent(new OutputEvent(output));
    }
}
