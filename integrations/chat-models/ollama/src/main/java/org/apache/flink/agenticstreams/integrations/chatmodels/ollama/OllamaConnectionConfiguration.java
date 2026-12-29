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

package org.apache.flink.agenticstreams.integrations.chatmodels.ollama;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceConfiguration;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;

import java.util.Map;

/** Initialization parameters for {@link OllamaChatModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class OllamaConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.ChatModel.OLLAMA_CONNECTION;

    public static final ResourceOption<String> HOST =
            ResourceOption.builder("host", String.class)
                    .required()
                    .description("Base URL of the Ollama server.")
                    .build();

    public static final ResourceOption<Long> TIMEOUT =
            ResourceOption.builder("timeout", Long.class)
                    .defaultValue(60L)
                    .constraint(NumericRange.greaterThan(0L))
                    .description("Request timeout in seconds.")
                    .build();

    private OllamaConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments);
        if (get(HOST).isEmpty()) {
            throw new IllegalArgumentException(HOST.getKey() + ": expected a non-empty URL");
        }
    }

    static OllamaConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        return new OllamaConnectionConfiguration(arguments == null ? Map.of() : arguments);
    }
}
