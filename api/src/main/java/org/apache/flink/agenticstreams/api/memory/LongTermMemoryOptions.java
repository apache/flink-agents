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
package org.apache.flink.agenticstreams.api.memory;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.ConfigOption;

/** Config options for long-term memory. */
@Stable(since = ApiVersions.V1_0_0)
public class LongTermMemoryOptions {

    /** Configure the three model and store references to enable Mem0-based long-term memory. */
    public static class Mem0 {
        public static final ConfigOption<String> CHAT_MODEL_SETUP =
                ConfigOption.builder("long-term-memory.mem0.chat-model-setup", String.class)
                        .description("Name of the chat model setup used by Mem0 long-term memory.")
                        .build();

        public static final ConfigOption<String> EMBEDDING_MODEL_SETUP =
                ConfigOption.builder("long-term-memory.mem0.embedding-model-setup", String.class)
                        .description(
                                "Name of the embedding model setup used by Mem0 long-term memory.")
                        .build();

        public static final ConfigOption<String> VECTOR_STORE =
                ConfigOption.builder("long-term-memory.mem0.vector-store", String.class)
                        .description("Name of the vector store used by Mem0 long-term memory.")
                        .build();

        @Experimental(since = ApiVersions.V1_0_0)
        public static final ConfigOption<String> COLLECTION =
                ConfigOption.builder("long-term-memory.mem0.collection", String.class)
                        .defaultValue("flink_agents_mem0_ltm")
                        .description("Name of the collection managed by Mem0 long-term memory.")
                        .build();
    }
}
