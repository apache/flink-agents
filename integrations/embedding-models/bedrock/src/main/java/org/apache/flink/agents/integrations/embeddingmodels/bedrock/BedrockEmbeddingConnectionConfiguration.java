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

package org.apache.flink.agents.integrations.embeddingmodels.bedrock;

import org.apache.flink.agents.api.annotation.ApiVersions;
import org.apache.flink.agents.api.annotation.Stable;
import org.apache.flink.agents.api.configuration.AllowedValues;
import org.apache.flink.agents.api.configuration.NumericRange;
import org.apache.flink.agents.api.configuration.ResourceConfiguration;
import org.apache.flink.agents.api.configuration.ResourceOption;
import org.apache.flink.agents.api.resource.ResourceName;

import java.util.Map;
import java.util.Set;

/** Initialization parameters for {@link BedrockEmbeddingModelConnection}. */
@Stable(since = ApiVersions.V1_0_0)
public final class BedrockEmbeddingConnectionConfiguration extends ResourceConfiguration {
    public static final String RESOURCE_NAME = ResourceName.EmbeddingModel.BEDROCK_CONNECTION;

    public static final ResourceOption<String> REGION =
            ResourceOption.builder("region", String.class)
                    .description(
                            "AWS region of the Bedrock runtime endpoint; omitted lets the AWS SDK"
                                    + " resolve it, for example from AWS_REGION.")
                    .build();

    public static final ResourceOption<Integer> EMBED_CONCURRENCY =
            ResourceOption.builder("embed_concurrency", Integer.class)
                    .defaultValue(4)
                    .constraint(NumericRange.greaterThan(0))
                    .description("Number of threads that embed the texts of a batch in parallel.")
                    .build();

    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .constraint(NumericRange.atLeast(0))
                    .description(
                            "Retries the AWS SDK makes after the first attempt; omitted keeps the"
                                    + " attempt count of the retry mode.")
                    .build();

    public static final ResourceOption<String> RETRY_MODE =
            ResourceOption.builder("retry_mode", String.class)
                    .constraint(new AllowedValues<>(Set.of("standard", "adaptive", "legacy")))
                    .description(
                            "AWS SDK retry mode; omitted keeps the mode the SDK resolves, for"
                                    + " example from AWS_RETRY_MODE.")
                    .build();

    private BedrockEmbeddingConnectionConfiguration(Map<String, Object> arguments) {
        super(validateArguments(arguments));
        String region = get(REGION);
        if (region != null && region.isBlank()) {
            throw new IllegalArgumentException(REGION.getKey() + ": expected a non-blank region");
        }
    }

    static BedrockEmbeddingConnectionConfiguration fromArguments(Map<String, Object> arguments) {
        return new BedrockEmbeddingConnectionConfiguration(
                arguments == null ? Map.of() : arguments);
    }

    private static Map<String, Object> validateArguments(Map<String, Object> arguments) {
        // A model belongs to the setup; say so rather than report a generic unknown parameter.
        if (arguments.containsKey("model")) {
            throw new IllegalArgumentException(
                    "model: not a connection parameter; set it on BedrockEmbeddingModelSetup");
        }
        // ResourceConfiguration converts values to strings; a region is a name, not a number.
        Object region = arguments.get(REGION.getKey());
        if (region != null && !(region instanceof String)) {
            throw new IllegalArgumentException(REGION.getKey() + ": expected a string");
        }
        return arguments;
    }
}
