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

package org.apache.flink.agenticstreams.integrations.vectorstores.s3vectors;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.AllowedValues;
import org.apache.flink.agenticstreams.api.configuration.NonBlank;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.configuration.ResourceOption;
import org.apache.flink.agenticstreams.api.resource.ResourceName;
import org.apache.flink.agenticstreams.api.vectorstores.BaseVectorStoreConfiguration;
import software.amazon.awssdk.core.retry.RetryMode;

import javax.annotation.Nullable;

import java.util.Map;

/** Initialization parameters for {@link S3VectorsVectorStore}. */
@Experimental(since = ApiVersions.V1_0_0)
public final class S3VectorsVectorStoreConfiguration extends BaseVectorStoreConfiguration {
    public static final String RESOURCE_NAME = ResourceName.VectorStore.S3_VECTORS_VECTOR_STORE;

    public static final ResourceOption<String> VECTOR_BUCKET =
            ResourceOption.builder("vector_bucket", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description("S3 Vectors vector bucket name.")
                    .build();

    public static final ResourceOption<String> VECTOR_INDEX =
            ResourceOption.builder("vector_index", String.class)
                    .required()
                    .constraint(new NonBlank())
                    .description(
                            "Vector index in the bucket to use when a call names no collection.")
                    .build();

    public static final ResourceOption<String> REGION =
            ResourceOption.builder("region", String.class)
                    .constraint(new NonBlank())
                    .description(
                            "AWS region of the S3 Vectors endpoint; omitted lets the AWS SDK"
                                    + " resolve it, for example from AWS_REGION.")
                    .build();

    public static final ResourceOption<Integer> MAX_RETRIES =
            ResourceOption.builder("max_retries", Integer.class)
                    .constraint(NumericRange.atLeast(0))
                    .description(
                            "Retries the AWS SDK makes after the first attempt; when omitted, the"
                                    + " AWS SDK determines the maximum number of attempts.")
                    .build();

    // As in the SDK's environment and profile settings, "adaptive" selects ADAPTIVE_V2.
    private static final Map<String, RetryMode> RETRY_MODES =
            Map.of(
                    "standard",
                    RetryMode.STANDARD,
                    "adaptive",
                    RetryMode.ADAPTIVE_V2,
                    "legacy",
                    RetryMode.LEGACY);

    public static final ResourceOption<String> RETRY_MODE =
            ResourceOption.builder("retry_mode", String.class)
                    .constraint(new AllowedValues<>(RETRY_MODES.keySet()))
                    .description(
                            "AWS SDK retry mode; omitted keeps the mode the SDK resolves, for"
                                    + " example from AWS_RETRY_MODE.")
                    .build();

    S3VectorsVectorStoreConfiguration(@Nullable Map<String, Object> arguments) {
        super(arguments);
    }

    @Nullable
    RetryMode retryMode() {
        String mode = get(RETRY_MODE);
        return mode == null ? null : RETRY_MODES.get(mode);
    }
}
