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

package org.apache.flink.agenticstreams.api.vectorstores;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;

import javax.annotation.Nullable;

import java.util.Map;

/**
 * Shared vector store options. Provider configurations inherit these declarations and add their own
 * options and {@code RESOURCE_NAME}.
 */
@Experimental(since = ApiVersions.V1_0_0)
public class BaseVectorStoreConfiguration extends ResourceConfiguration {

    public static final ResourceOption<String> EMBEDDING_MODEL =
            ResourceOption.builder("embedding_model", String.class)
                    .constraint(new NonBlank())
                    .description(
                            "Embedding model resource name for text queries and documents without vectors.")
                    .build();

    /** Parse shared and provider-specific options together. */
    protected BaseVectorStoreConfiguration(@Nullable Map<String, Object> arguments) {
        super(arguments == null ? Map.of() : arguments);
    }

    /** Stores that parse their own options pass only the shared arguments to the base class. */
    static BaseVectorStoreConfiguration extractCommonConfiguration(
            @Nullable Map<String, Object> arguments) {
        String key = EMBEDDING_MODEL.getKey();
        Object model = arguments == null ? null : arguments.get(key);
        return new BaseVectorStoreConfiguration(model == null ? Map.of() : Map.of(key, model));
    }
}
