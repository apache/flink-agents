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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.apache.flink.agenticstreams.api.annotation.ApiVersions;
import org.apache.flink.agenticstreams.api.annotation.Experimental;
import org.apache.flink.agenticstreams.api.configuration.AllowedValues;
import org.apache.flink.agenticstreams.api.configuration.ConfigOption;
import org.apache.flink.agenticstreams.api.configuration.NumericRange;
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.api.trace.TraceRecords;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.apache.flink.agenticstreams.integrations.observability.otel.TraceLogOTelExporterOptions.BATCH_SIZE;
import static org.apache.flink.agenticstreams.integrations.observability.otel.TraceLogOTelExporterOptions.BUSINESS_KEY_AS_CONVERSATION_ID;
import static org.apache.flink.agenticstreams.integrations.observability.otel.TraceLogOTelExporterOptions.ENDPOINT;
import static org.apache.flink.agenticstreams.integrations.observability.otel.TraceLogOTelExporterOptions.PROTOCOL;
import static org.apache.flink.agenticstreams.integrations.observability.otel.TraceLogOTelExporterOptions.SERVICE_NAME;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** End-to-end test: Trace Log JSONL file in, spans out through an in-memory exporter. */
class TraceLogOTelExporterTest {

    private static final AttributeKey<String> SERVICE_NAME_KEY =
            AttributeKey.stringKey("service.name");
    private static final AttributeKey<String> CONVERSATION_ID_KEY =
            AttributeKey.stringKey("gen_ai.conversation.id");

    /** Collects exported spans in memory; no network involved. */
    private static final class CollectingSpanExporter implements SpanExporter {
        private final List<SpanData> spans = new ArrayList<>();
        private final List<Integer> batchSizes = new ArrayList<>();
        private int failingCall = -1;
        private boolean shutDown;

        @Override
        public CompletableResultCode export(Collection<SpanData> collection) {
            if (batchSizes.size() == failingCall) {
                batchSizes.add(collection.size());
                return CompletableResultCode.ofFailure();
            }
            batchSizes.add(collection.size());
            spans.addAll(collection);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            shutDown = true;
            return CompletableResultCode.ofSuccess();
        }
    }

    @Test
    @DisplayName("Exports a JSONL Trace Log file, reading Event records without making spans")
    void testExportJsonlFile(@TempDir Path tempDir) throws Exception {
        String run = "7f1b5d20-86c6-4a5d-b65a-9c41757f2e11";
        Path log = tempDir.resolve("traces-job-task-0.log");
        Files.write(
                log,
                List.of(
                        // An Event record: read but produces no span.
                        "{\"schemaVersion\":1,\"timestamp\":\"2026-01-15T10:29:59Z\","
                                + "\"inputRunId\":\""
                                + run
                                + "\",\"entityType\":\"event\",\"entityName\":\"_input_event\","
                                + "\"entityMetadata\":{\"eventId\":\"e-1\"},\"attributes\":{}}",
                        "{\"schemaVersion\":1,\"attributes\":{},\"timestamp\":\"2026-01-15T10:30:00Z\",\"inputRunId\":\""
                                + run
                                + "\","
                                + "\"agentName\":\"ReActAgent\",\"executionId\":\"act-1\","
                                + "\"entityType\":\"action\",\"entityName\":\"review\","
                                + "\"status\":\"started\"}",
                        "{\"schemaVersion\":1,\"attributes\":{},\"timestamp\":\"2026-01-15T10:30:02Z\",\"inputRunId\":\""
                                + run
                                + "\","
                                + "\"executionId\":\"act-1\",\"entityType\":\"action\","
                                + "\"entityName\":\"review\","
                                + "\"status\":\"success\"}"));

        CollectingSpanExporter collector = new CollectingSpanExporter();
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder()
                        .setServiceName("test-job")
                        .setSpanExporter(collector)
                        .build();

        TraceLogOTelExporter.ExportSummary summary = exporter.exportFiles(List.of(log));

        assertThat(summary.getRecordsRead()).isEqualTo(3);
        // Root run span + the action span.
        assertThat(summary.getSpansExported()).isEqualTo(2);
        assertThat(collector.spans).hasSize(2);
        assertThat(collector.spans)
                .allSatisfy(
                        span ->
                                assertThat(
                                                span.getResource()
                                                        .getAttributes()
                                                        .get(
                                                                io.opentelemetry.api.common
                                                                        .AttributeKey.stringKey(
                                                                        "service.name")))
                                        .isEqualTo("test-job"));

        exporter.shutdown();
        assertThat(collector.shutDown).isTrue();
    }

    @Test
    @DisplayName("A malformed record yields a MALFORMED_RECORD diagnostic naming the file")
    void testMalformedRecordDiagnostic(@TempDir Path tempDir) throws Exception {
        Path log = tempDir.resolve("traces-job-task-0.log");
        Files.write(
                log,
                List.of(
                        "{\"timestamp\": not-valid",
                        "{\"schemaVersion\":1,\"attributes\":{},\"timestamp\":\"2026-01-15T10:30:00Z\",\"inputRunId\":\"run-1\","
                                + "\"executionId\":\"act-1\",\"entityType\":\"action\","
                                + "\"entityName\":\"review\","
                                + "\"status\":\"started\"}"));

        CollectingSpanExporter collector = new CollectingSpanExporter();
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder()
                        .setServiceName("test-job")
                        .setSpanExporter(collector)
                        .build();

        TraceLogOTelExporter.ExportSummary summary = exporter.exportFiles(List.of(log));

        assertThat(summary.getDiagnostics())
                .anySatisfy(
                        d -> {
                            assertThat(d.getCode()).isEqualTo(ConverterDiagnostic.MALFORMED_RECORD);
                            assertThat(d.getFilePath()).isEqualTo(log.toString());
                        });
        exporter.shutdown();
    }

    @Test
    @DisplayName("A file that is not JSON from its first byte does not stop the other files")
    void testUnparseableFileDoesNotStopOtherFiles(@TempDir Path tempDir) throws Exception {
        Path broken = tempDir.resolve("traces-job-task-0.log");
        Files.write(broken, List.of("not-valid"));
        Path valid = tempDir.resolve("traces-job-task-1.log");
        String action =
                "{\"schemaVersion\":1,\"attributes\":{},\"inputRunId\":\"run-1\","
                        + "\"executionId\":\"act-1\",\"entityType\":\"action\","
                        + "\"entityName\":\"review\",";
        Files.write(
                valid,
                List.of(
                        action + "\"timestamp\":\"2026-01-15T10:30:00Z\",\"status\":\"started\"}",
                        action + "\"timestamp\":\"2026-01-15T10:30:01Z\",\"status\":\"success\"}"));

        CollectingSpanExporter collector = new CollectingSpanExporter();
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder().setSpanExporter(collector).build();
        TraceLogOTelExporter.ExportSummary summary = exporter.exportFiles(List.of(broken, valid));

        assertThat(summary.getRecordsRead()).isEqualTo(2);
        assertThat(collector.spans).hasSize(2);
        assertThat(summary.getDiagnostics())
                .singleElement()
                .satisfies(
                        d -> {
                            assertThat(d.getCode()).isEqualTo(ConverterDiagnostic.MALFORMED_RECORD);
                            assertThat(d.getFilePath()).isEqualTo(broken.toString());
                        });
        exporter.shutdown();
    }

    @Test
    @DisplayName("A directory argument is expanded to its traces-*.log and *.trace-log.log files")
    void testDirectoryDiscovery(@TempDir Path tempDir) throws Exception {
        Files.write(
                tempDir.resolve("traces-job-task-0.log"),
                List.of(
                        "{\"schemaVersion\":1,\"attributes\":{},\"timestamp\":\"2026-01-15T10:30:00Z\",\"inputRunId\":\"run-1\","
                                + "\"executionId\":\"act-1\",\"entityType\":\"action\","
                                + "\"entityName\":\"review\","
                                + "\"status\":\"started\"}"));
        Files.write(
                tempDir.resolve("job-task-1.trace-log.log"),
                List.of(
                        "{\"schemaVersion\":1,\"attributes\":{},\"timestamp\":\"2026-01-15T10:30:01Z\",\"inputRunId\":\"run-2\","
                                + "\"executionId\":\"act-2\",\"entityType\":\"action\","
                                + "\"entityName\":\"review\","
                                + "\"status\":\"started\"}"));
        // Not matching the File trace logger naming contract: ignored during discovery.
        Files.write(tempDir.resolve("other.txt"), List.of("not a log"));

        CollectingSpanExporter collector = new CollectingSpanExporter();
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder()
                        .setServiceName("test-job")
                        .setSpanExporter(collector)
                        .build();

        TraceLogOTelExporter.ExportSummary summary = exporter.exportFiles(List.of(tempDir));

        assertThat(summary.getRecordsRead()).isEqualTo(2);
        // Two runs, each with a root span and one (incomplete) action span.
        assertThat(summary.getSpansExported()).isEqualTo(4);
        exporter.shutdown();
    }

    /** Two runs, each with a finished action: four spans. */
    private static Path twoRunLog(Path tempDir) throws Exception {
        Path log = tempDir.resolve("traces-job-task-0.log");
        List<String> lines = new ArrayList<>();
        for (String run : List.of("run-1", "run-2")) {
            for (String event : List.of("started", "finished")) {
                lines.add(
                        "{\"schemaVersion\":1,\"attributes\":{},\"timestamp\":\"2026-01-15T10:30:0"
                                + (event.equals("started") ? "0" : "1")
                                + "Z\",\"inputRunId\":\""
                                + run
                                + "\",\"executionId\":\"act-"
                                + run
                                + "\",\"entityType\":\"action\",\"entityName\":\"review\","
                                + "\"status\":\""
                                + (event.equals("started") ? "started" : "success")
                                + "\"}");
            }
        }
        Files.write(log, lines);
        return log;
    }

    @Test
    @DisplayName("Spans are exported in batches of at most the configured size")
    void testExportsInBoundedBatches(@TempDir Path tempDir) throws Exception {
        CollectingSpanExporter collector = new CollectingSpanExporter();
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder()
                        .setSpanExporter(collector)
                        .setMaxExportBatchSize(3)
                        .build();

        TraceLogOTelExporter.ExportSummary summary =
                exporter.exportFiles(List.of(twoRunLog(tempDir)));

        assertThat(summary.getSpansExported()).isEqualTo(4);
        assertThat(collector.batchSizes).containsExactly(3, 1);
        exporter.shutdown();
    }

    @Test
    @DisplayName("A failed batch reports how many spans the earlier batches delivered")
    void testFailedBatchReportsPartialProgress(@TempDir Path tempDir) throws Exception {
        CollectingSpanExporter collector = new CollectingSpanExporter();
        collector.failingCall = 1;
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder()
                        .setSpanExporter(collector)
                        .setMaxExportBatchSize(3)
                        .build();

        assertThatThrownBy(() -> exporter.exportFiles(List.of(twoRunLog(tempDir))))
                .isInstanceOfSatisfying(
                        TraceLogOTelExporter.ExportFailedException.class,
                        e -> {
                            assertThat(e.getSpansExported()).isEqualTo(3);
                            assertThat(e.getSpansTotal()).isEqualTo(4);
                        });
        assertThat(collector.spans).hasSize(3);
        exporter.shutdown();
    }

    @Test
    @DisplayName("Options are declared Experimental since 1.0.0 with their defaults and rules")
    void testDeclaredOptions() {
        Experimental marker = TraceLogOTelExporterOptions.class.getAnnotation(Experimental.class);
        assertThat(marker).isNotNull();
        assertThat(marker.since()).isEqualTo(ApiVersions.V1_0_0);
        assertThat(marker.inProgress()).isFalse();

        assertThat(PROTOCOL.getKey()).isEqualTo("protocol");
        assertThat(PROTOCOL.getDefaultValue()).isEqualTo("grpc");
        assertThat(((AllowedValues<String>) PROTOCOL.getConstraint()).getValues())
                .containsExactly("grpc", "http/protobuf");
        assertThat(ENDPOINT.getKey()).isEqualTo("endpoint");
        assertThat(ENDPOINT.getDefaultValue()).isNull();
        assertThat(SERVICE_NAME.getKey()).isEqualTo("service-name");
        assertThat(SERVICE_NAME.getDefaultValue()).isEqualTo("flink-agents");
        assertThat(BATCH_SIZE.getKey()).isEqualTo("batch-size");
        assertThat(BATCH_SIZE.getDefaultValue()).isEqualTo(512);
        NumericRange<Integer> batchRange = (NumericRange<Integer>) BATCH_SIZE.getConstraint();
        assertThat(batchRange.getMinimum()).isEqualTo(1);
        assertThat(batchRange.isMinimumInclusive()).isTrue();
        assertThat(batchRange.getMaximum()).isNull();
        assertThat(BUSINESS_KEY_AS_CONVERSATION_ID.getKey())
                .isEqualTo("business-key-as-conversation-id");
        assertThat(BUSINESS_KEY_AS_CONVERSATION_ID.getDefaultValue()).isFalse();
        for (ConfigOption<?> option :
                List.of(
                        PROTOCOL,
                        ENDPOINT,
                        SERVICE_NAME,
                        BATCH_SIZE,
                        BUSINESS_KEY_AS_CONVERSATION_ID)) {
            assertThat(option.isRequired()).as(option.getKey()).isFalse();
            assertThat(option.getDescription()).as(option.getKey()).isNotBlank();
        }
    }

    @Test
    @DisplayName("Unset options use the declared defaults in the exported spans and batches")
    void testDefaultsReachExportedSpans(@TempDir Path tempDir) throws Exception {
        CollectingSpanExporter collector = new CollectingSpanExporter();
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder().setSpanExporter(collector).build();

        // 257 runs of a root span and an action span: 514 spans, two beyond one default batch.
        exporter.exportFiles(List.of(keyedRunsLog(tempDir, 257)));

        assertThat(collector.batchSizes).containsExactly(512, 2);
        assertThat(collector.spans)
                .allSatisfy(
                        span -> {
                            assertThat(span.getResource().getAttributes().get(SERVICE_NAME_KEY))
                                    .isEqualTo("flink-agents");
                            assertThat(span.getAttributes().get(CONVERSATION_ID_KEY)).isNull();
                        });
        exporter.shutdown();
    }

    @Test
    @DisplayName("Builder and command-line values reach the exported spans and batches")
    void testExplicitValuesReachExportedSpans(@TempDir Path tempDir) throws Exception {
        Path log = keyedRunsLog(tempDir, 2);
        TraceLogOTelExporter.Builder fromBuilder =
                TraceLogOTelExporter.builder()
                        .setServiceName("checkout-agents")
                        .setMaxExportBatchSize(3)
                        .setBusinessKeyAsConversationId(true);
        List<Path> files = new ArrayList<>();
        TraceLogOTelExporter.Builder fromCommandLine =
                TraceLogOTelExporter.parseArguments(
                        new String[] {
                            "--service-name",
                            "checkout-agents",
                            "--batch-size",
                            "3",
                            "--business-key-as-conversation-id",
                            log.toString()
                        },
                        files);
        assertThat(files).containsExactly(log);

        for (TraceLogOTelExporter.Builder builder : List.of(fromBuilder, fromCommandLine)) {
            CollectingSpanExporter collector = new CollectingSpanExporter();
            TraceLogOTelExporter exporter = builder.setSpanExporter(collector).build();

            exporter.exportFiles(List.of(log));

            assertThat(collector.batchSizes).containsExactly(3, 1);
            assertThat(collector.spans)
                    .allSatisfy(
                            span ->
                                    assertThat(
                                                    span.getResource()
                                                            .getAttributes()
                                                            .get(SERVICE_NAME_KEY))
                                            .isEqualTo("checkout-agents"));
            assertThat(collector.spans)
                    .anySatisfy(
                            span ->
                                    assertThat(span.getAttributes().get(CONVERSATION_ID_KEY))
                                            .isEqualTo("order-1"));
            exporter.shutdown();
        }
    }

    @Test
    @DisplayName(
            "Protocol and endpoint reach the OTLP exporter; an unset endpoint uses its default")
    void testProtocolAndEndpointReachOtlpExporter() {
        assertOtlpExporter(
                TraceLogOTelExporter.builder(),
                OtlpGrpcSpanExporter.class,
                "http://localhost:4317");
        assertOtlpExporter(
                TraceLogOTelExporter.builder().setProtocol("http/protobuf"),
                OtlpHttpSpanExporter.class,
                "http://localhost:4318/v1/traces");
        assertOtlpExporter(
                TraceLogOTelExporter.builder()
                        .setProtocol("grpc")
                        .setEndpoint("http://collector:14317"),
                OtlpGrpcSpanExporter.class,
                "http://collector:14317");
        assertOtlpExporter(
                TraceLogOTelExporter.builder()
                        .setProtocol("http/protobuf")
                        .setEndpoint("https://collector:14318/v1/traces"),
                OtlpHttpSpanExporter.class,
                "https://collector:14318/v1/traces");
        // An explicit null endpoint is the same as leaving it unset.
        assertOtlpExporter(
                TraceLogOTelExporter.builder().setEndpoint(null),
                OtlpGrpcSpanExporter.class,
                "http://localhost:4317");
        // On the command line, the last value of a repeated flag wins.
        assertOtlpExporter(
                TraceLogOTelExporter.parseArguments(
                        new String[] {
                            "--protocol",
                            "grpc",
                            "--endpoint",
                            "http://collector:14318/v1/traces",
                            "--protocol",
                            "http/protobuf",
                            "trace.log"
                        },
                        new ArrayList<>()),
                OtlpHttpSpanExporter.class,
                "http://collector:14318/v1/traces");
    }

    @Test
    @DisplayName("A custom span exporter takes precedence; protocol and endpoint are not used")
    void testCustomSpanExporterTakesPrecedence(@TempDir Path tempDir) throws Exception {
        CollectingSpanExporter collector = new CollectingSpanExporter();
        // The endpoint passes the non-blank check when set; only the OTLP SDK would reject it,
        // and no OTLP exporter is created when a custom one is supplied.
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder()
                        .setProtocol("http/protobuf")
                        .setEndpoint("not-a-url")
                        .setSpanExporter(collector)
                        .build();

        assertThat(exporter.spanExporter).isSameAs(collector);
        TraceLogOTelExporter.ExportSummary summary =
                exporter.exportFiles(List.of(twoRunLog(tempDir)));
        assertThat(summary.getSpansExported()).isEqualTo(4);
        assertThat(collector.spans).hasSize(4);
        exporter.shutdown();
    }

    @Test
    @DisplayName("Builder rejects invalid values, naming the option and constraint")
    void testBuilderRejectsInvalidValues() {
        assertThatThrownBy(() -> TraceLogOTelExporter.builder().setProtocol("carrier-pigeon"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("protocol: expected one of [grpc, http/protobuf]");
        // Matching is exact: no undocumented alias or other letter case.
        assertThatThrownBy(() -> TraceLogOTelExporter.builder().setProtocol("http"))
                .hasMessage("protocol: expected one of [grpc, http/protobuf]");
        assertThatThrownBy(() -> TraceLogOTelExporter.builder().setProtocol("GRPC"))
                .hasMessage("protocol: expected one of [grpc, http/protobuf]");
        assertThatThrownBy(() -> TraceLogOTelExporter.builder().setProtocol(null))
                .hasMessage("protocol: explicit null is not allowed");
        assertThatThrownBy(() -> TraceLogOTelExporter.builder().setServiceName(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("service-name: explicit null is not allowed");
        assertThatThrownBy(() -> TraceLogOTelExporter.builder().setServiceName(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("service-name: expected a non-blank value");
        assertThatThrownBy(() -> TraceLogOTelExporter.builder().setMaxExportBatchSize(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("batch-size: value is below minimum 1");
        assertThatThrownBy(() -> TraceLogOTelExporter.builder().setEndpoint(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("endpoint: expected a non-blank value");
        // The OTLP SDK validates the URL when the exporter is built.
        assertThatThrownBy(
                        () -> TraceLogOTelExporter.builder().setEndpoint("localhost:4317").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("endpoint: expected an http or https URL");
    }

    @Test
    @DisplayName("Command line rejects unknown flags, missing or invalid values, and no input")
    void testCommandLineRejectsInvalidArguments() {
        assertThatThrownBy(() -> parse("--endpiont", "http://collector:4317", "trace.log"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown option --endpiont.");
        assertThatThrownBy(() -> parse("trace.log", "--protocol"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Missing value for --protocol.");
        // A flag in a value position is not taken as the value.
        assertThatThrownBy(() -> parse("--endpoint", "--protocol", "grpc", "trace.log"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Missing value for --endpoint.");
        assertThatThrownBy(
                        () ->
                                parse(
                                        "--service-name",
                                        "--business-key-as-conversation-id",
                                        "trace.log"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Missing value for --service-name.");
        assertThatThrownBy(() -> parse("--batch-size", "many", "trace.log"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("batch-size: expected an integer");
        assertThatThrownBy(() -> parse("--batch-size", "-1", "trace.log"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("batch-size: value is below minimum 1");
        assertThatThrownBy(() -> parse("--protocol", "http", "trace.log"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("protocol: expected one of [grpc, http/protobuf]");
        assertThatThrownBy(() -> parse("--service-name", "svc"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No Trace Log file or directory given.");
    }

    private static TraceLogOTelExporter.Builder parse(String... args) {
        return TraceLogOTelExporter.parseArguments(args, new ArrayList<>());
    }

    private static void assertOtlpExporter(
            TraceLogOTelExporter.Builder builder,
            Class<? extends SpanExporter> expectedType,
            String expectedEndpoint) {
        TraceLogOTelExporter exporter = builder.build();
        try {
            assertThat(exporter.spanExporter).isInstanceOf(expectedType);
            assertThat(exporter.spanExporter.toString())
                    .contains("endpoint=" + expectedEndpoint + ",");
        } finally {
            exporter.shutdown();
        }
    }

    /** One run per index, each with a single action execution and the business key order-N. */
    private static Path keyedRunsLog(Path tempDir, int runs) throws Exception {
        Path log = tempDir.resolve("traces-keyed-task-0.log");
        List<String> lines = new ArrayList<>();
        for (int i = 1; i <= runs; i++) {
            for (String status : List.of("started", "success")) {
                lines.add(
                        "{\"schemaVersion\":1,\"attributes\":{},\"timestamp\":\"2026-01-15T10:30:0"
                                + (status.equals("started") ? "0" : "1")
                                + "Z\",\"inputRunId\":\"run-"
                                + i
                                + "\",\"businessKey\":\"order-"
                                + i
                                + "\",\"executionId\":\"act-"
                                + i
                                + "\",\"entityType\":\"action\",\"entityName\":\"review\","
                                + "\"status\":\""
                                + status
                                + "\"}");
            }
        }
        Files.write(log, lines);
        return log;
    }

    @Test
    @DisplayName("Records written by the Trace Log serializer export as one parented trace")
    void testReadsSerializedTraceRecords(@TempDir Path tempDir) throws Exception {
        TraceContext run =
                TraceContext.forAgentRun(
                        "run-1", "order-1001", "ReActAgent", "attempt-1", Map.of());
        TraceContext action = TraceContext.forAction(run, "review", "input");
        TraceContext llm =
                action.childExecution("llm-1", "llm", "chatModel", Map.of("model", "qwen-max"));
        TraceContext llmDone =
                action.childExecution(
                        "llm-1",
                        "llm",
                        "chatModel",
                        Map.of(
                                "model",
                                "qwen-max",
                                "usage",
                                Map.of("promptTokens", 120, "completionTokens", 45)));
        ObjectMapper mapper = new ObjectMapper();
        List<String> lines = new ArrayList<>();
        for (TraceRecord record :
                List.of(
                        TraceRecords.started(run, "2026-01-15T10:30:00Z"),
                        TraceRecords.started(action, "2026-01-15T10:30:01Z"),
                        TraceRecords.started(llm, "2026-01-15T10:30:02Z"),
                        TraceRecords.succeeded(llmDone, "2026-01-15T10:30:03Z", 1000.0),
                        TraceRecords.succeeded(action, "2026-01-15T10:30:04Z", 3000.0),
                        TraceRecords.succeeded(run, "2026-01-15T10:30:05Z", 5000.0))) {
            lines.add(mapper.writeValueAsString(record));
        }
        Path log = tempDir.resolve("traces-job-task-0.log");
        Files.write(log, lines);

        CollectingSpanExporter collector = new CollectingSpanExporter();
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder().setSpanExporter(collector).build();
        TraceLogOTelExporter.ExportSummary summary = exporter.exportFiles(List.of(log));

        assertThat(summary.getDiagnostics()).isEmpty();
        assertThat(collector.spans).hasSize(3);
        SpanData actionSpan = spanNamed(collector.spans, "action review");
        SpanData chatSpan = spanNamed(collector.spans, "chat qwen-max");
        assertThat(chatSpan.getParentSpanId()).isEqualTo(actionSpan.getSpanId());
        assertThat(chatSpan.getAttributes().get(AgentTraceSpans.GEN_AI_USAGE_INPUT_TOKENS))
                .isEqualTo(120L);
        assertThat(chatSpan.getAttributes().get(AgentTraceSpans.GEN_AI_USAGE_OUTPUT_TOKENS))
                .isEqualTo(45L);
        exporter.shutdown();
    }

    @Test
    @DisplayName("A record without schemaVersion is malformed; reading continues with the next")
    void testMissingSchemaVersionIsMalformed(@TempDir Path tempDir) throws Exception {
        Path log = tempDir.resolve("traces-job-task-0.log");
        String started =
                "\"attributes\":{},\"timestamp\":\"2026-01-15T10:30:00Z\","
                        + "\"inputRunId\":\"run-1\",\"executionId\":\"act-1\","
                        + "\"entityType\":\"action\",\"entityName\":\"review\","
                        + "\"status\":\"started\"}";
        Files.write(log, List.of("{" + started, "{\"schemaVersion\":1," + started));

        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder()
                        .setSpanExporter(new CollectingSpanExporter())
                        .build();
        TraceLogOTelExporter.ExportSummary summary = exporter.exportFiles(List.of(log));

        assertThat(summary.getRecordsRead()).isEqualTo(1);
        assertThat(summary.getDiagnostics())
                .anySatisfy(
                        d ->
                                assertThat(d.getCode())
                                        .isEqualTo(ConverterDiagnostic.MALFORMED_RECORD));
        exporter.shutdown();
    }

    @Test
    @DisplayName("Fields the File and SLF4J trace loggers add around a record are ignored")
    void testLoggerFieldsAreIgnored(@TempDir Path tempDir) throws Exception {
        Path log = tempDir.resolve("traces-job-task-0.log");
        Files.write(
                log,
                List.of(
                        "{\"schemaVersion\":1,\"level\":\"STANDARD\",\"jobId\":\"j\","
                                + "\"taskName\":\"t\",\"subtaskId\":0,\"attributes\":{},"
                                + "\"timestamp\":\"2026-01-15T10:30:00Z\",\"inputRunId\":\"run-1\","
                                + "\"executionId\":\"act-1\",\"entityType\":\"action\","
                                + "\"entityName\":\"review\",\"status\":\"started\"}"));

        CollectingSpanExporter collector = new CollectingSpanExporter();
        TraceLogOTelExporter exporter =
                TraceLogOTelExporter.builder().setSpanExporter(collector).build();
        TraceLogOTelExporter.ExportSummary summary = exporter.exportFiles(List.of(log));

        assertThat(summary.getRecordsRead()).isEqualTo(1);
        assertThat(collector.spans).hasSize(2);
        exporter.shutdown();
    }

    private static SpanData spanNamed(List<SpanData> spans, String name) {
        return spans.stream()
                .filter(s -> s.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no span named '" + name + "'"));
    }
}
