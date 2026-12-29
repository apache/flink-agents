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
package org.apache.flink.agenticstreams.integrations.chatmodels.openai;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Stable;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;

import java.util.Map;

/** Credentials shared by OpenAI Chat Completions and Responses. */
@Stable(since = ApiVersions.V1_0_0)
public abstract class OpenAIConnectionConfiguration
        extends OpenAICompatibleConnectionConfiguration {
    public static final ResourceOption<String> API_KEY =
            ResourceOption.builder("api_key", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("OpenAI API key.")
                    .build();

    public static final ResourceOption<String> API_BASE_URL =
            ResourceOption.builder("api_base_url", String.class)
                    .constraint(new NonBlank())
                    .description("Base URL for requests. Omit to use the OpenAI SDK endpoint.")
                    .build();

    OpenAIConnectionConfiguration(Map<String, Object> arguments) {
        super(arguments, API_KEY, API_BASE_URL);
    }
}
