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
package org.apache.flink.agenticstreams.integrations.observability.otel;

import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.AllowedValues;
import org.apache.flink.agenticstreams.api.configuration.ConfigOption;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;

import java.util.LinkedHashSet;
import java.util.List;

/**
 * Options of {@link TraceLogOTelExporter}. Each key is also the exporter's command-line flag
 * without the leading {@code --}.
 */
@Experimental(since = ApiVersions.V1_0_0)
public final class TraceLogOTelExporterOptions {
    private TraceLogOTelExporterOptions() {}

    static final String PROTOCOL_GRPC = "grpc";
    static final String PROTOCOL_HTTP_PROTOBUF = "http/protobuf";

    public static final ConfigOption<String> PROTOCOL =
            ConfigOption.builder("protocol", String.class)
                    .defaultValue(PROTOCOL_GRPC)
                    .constraint(
                            new AllowedValues<>(
                                    new LinkedHashSet<>(
                                            List.of(PROTOCOL_GRPC, PROTOCOL_HTTP_PROTOBUF))))
                    .description("OTLP transport protocol: grpc or http/protobuf.")
                    .build();

    /**
     * When unset, the OpenTelemetry SDK default for the protocol applies: {@code
     * http://localhost:4317} for {@code grpc} and {@code http://localhost:4318/v1/traces} for
     * {@code http/protobuf}.
     */
    public static final ConfigOption<String> ENDPOINT =
            ConfigOption.builder("endpoint", String.class)
                    .description(
                            "OTLP endpoint URL. For http/protobuf, include the /v1/traces path."
                                    + " Defaults to the OpenTelemetry SDK default for the"
                                    + " protocol.")
                    .build();

    public static final ConfigOption<String> SERVICE_NAME =
            ConfigOption.builder("service-name", String.class)
                    .defaultValue("flink-agents")
                    .description("Value of the service.name resource attribute.")
                    .build();

    /**
     * Maximum spans per OTLP request. Each request must fit the receiver's size limit, 4 MiB by
     * default for gRPC.
     */
    public static final ConfigOption<Integer> BATCH_SIZE =
            ConfigOption.builder("batch-size", Integer.class)
                    .defaultValue(512)
                    .constraint(NumericRange.atLeast(1))
                    .description("Maximum number of spans per OTLP request.")
                    .build();

    /**
     * Whether to also report {@code businessKey} as {@code gen_ai.conversation.id}, for pipelines
     * keyed by conversation. The key is always exported as {@code flink_agents.business_key}.
     */
    public static final ConfigOption<Boolean> BUSINESS_KEY_AS_CONVERSATION_ID =
            ConfigOption.builder("business-key-as-conversation-id", Boolean.class)
                    .defaultValue(false)
                    .description("Whether to also report the business key as the conversation id.")
                    .build();
}
