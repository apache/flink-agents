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
package org.apache.flink.agents.integrations.observability.otel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporterBuilder;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporterBuilder;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.apache.flink.agents.api.configuration.AllowedValues;
import org.apache.flink.agents.api.configuration.ConfigOption;
import org.apache.flink.agents.api.configuration.ConfigurationValueConverter;
import org.apache.flink.agents.api.trace.TraceRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.apache.flink.agents.integrations.observability.otel.TraceLogOTelExporterOptions.BATCH_SIZE;
import static org.apache.flink.agents.integrations.observability.otel.TraceLogOTelExporterOptions.BUSINESS_KEY_AS_CONVERSATION_ID;
import static org.apache.flink.agents.integrations.observability.otel.TraceLogOTelExporterOptions.ENDPOINT;
import static org.apache.flink.agents.integrations.observability.otel.TraceLogOTelExporterOptions.PROTOCOL;
import static org.apache.flink.agents.integrations.observability.otel.TraceLogOTelExporterOptions.PROTOCOL_HTTP_PROTOBUF;
import static org.apache.flink.agents.integrations.observability.otel.TraceLogOTelExporterOptions.SERVICE_NAME;

/**
 * Exports Trace Logs as OpenTelemetry GenAI traces.
 *
 * <p>This is the out-of-band exporter agreed in the Agent Trace design discussions: it reads the
 * Trace Log written by the File or SLF4J trace logger, assembles spans per {@link AgentTraceSpans},
 * and pushes them to any OTLP endpoint. The Trace Log must keep execution records ({@code
 * trace-log.targets} other than the default {@code EVENT_ONLY}). Running out of band means zero
 * impact on the Flink job, and it works retroactively on logs from already finished runs. Because
 * span/trace ids are derived deterministically from the framework ids, exporting the same log twice
 * is idempotent on the backend.
 *
 * <p>Input files are streams of JSON objects — the JSONL written by the File trace logger, and also
 * a pretty-printed variant (the parser consumes concatenated JSON objects regardless of line
 * breaks).
 *
 * <p>Example usage:
 *
 * <pre>{@code
 * TraceLogOTelExporter exporter =
 *     TraceLogOTelExporter.builder()
 *             .setEndpoint("http://localhost:4317")
 *             .setProtocol("grpc")
 *             .setServiceName("my-agent-job")
 *             .build();
 * exporter.exportFiles(List.of(Path.of("/tmp/flink-agents/traces-<jobId>-<task>-0.log")));
 * exporter.shutdown();
 * }</pre>
 */
public class TraceLogOTelExporter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TraceLogOTelExporter.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Per-file cap on malformed-record diagnostics, guarding against a stuck parser. */
    private static final int MAX_MALFORMED_PER_FILE = 1000;

    /** Command-line flags, without the leading {@code --}, mapped to their declarations. */
    private static final Map<String, ConfigOption<?>> CLI_OPTIONS =
            Stream.of(ENDPOINT, PROTOCOL, SERVICE_NAME, BATCH_SIZE, BUSINESS_KEY_AS_CONVERSATION_ID)
                    .collect(Collectors.toMap(ConfigOption::getKey, option -> option));

    /** How long each OTLP request may take before the export is reported as failed. */
    private static final long BATCH_EXPORT_TIMEOUT_SECONDS = 30;

    private final AgentTraceSpans assembler;
    final SpanExporter spanExporter;
    private final int maxExportBatchSize;

    TraceLogOTelExporter(
            AgentTraceSpans assembler, SpanExporter spanExporter, int maxExportBatchSize) {
        this.assembler = assembler;
        this.spanExporter = spanExporter;
        this.maxExportBatchSize = maxExportBatchSize;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Reads the given Trace Log files and exports the assembled spans.
     *
     * <p>A directory argument is expanded to the {@code traces-*.log} and {@code *.trace-log.log}
     * files it contains (the File trace logger naming contract, matching {@code trace_tree.py}); a
     * file argument is consumed as-is regardless of its name, so records collected from any Trace
     * Log sink work once they are on disk. Completeness of a multi-subtask file set is the caller's
     * responsibility under the batch contract; the summary reports what was read.
     */
    public ExportSummary exportFiles(List<Path> files) throws IOException {
        List<TraceRecord> records = new ArrayList<>();
        List<ConverterDiagnostic> diagnostics = new ArrayList<>();
        for (Path file : expandDirectories(files)) {
            try (InputStream in = Files.newInputStream(file)) {
                MappingIterator<TraceRecord> it;
                try {
                    it = MAPPER.readerFor(TraceRecord.class).readValues(in);
                } catch (JsonProcessingException e) {
                    // The stream is broken from its first token: skip this file, keep the others.
                    diagnostics.add(malformed(e, file));
                    continue;
                }
                readRecords(it, file, records, diagnostics);
            }
        }
        return export(records, diagnostics);
    }

    private static void readRecords(
            MappingIterator<TraceRecord> it,
            Path file,
            List<TraceRecord> records,
            List<ConverterDiagnostic> diagnostics)
            throws IOException {
        try (it) {
            int malformedInFile = 0;
            boolean fileAborted = false;
            while (!fileAborted) {
                try {
                    if (!it.hasNext()) {
                        break;
                    }
                    records.add(it.next());
                } catch (RuntimeException e) {
                    // A malformed record must not abort the whole export. Value-level errors
                    // allow the iterator to continue; a structurally broken stream (or a
                    // parser that stops making progress) aborts just this file, with the
                    // diagnostic naming it either way.
                    diagnostics.add(malformed(e, file));
                    malformedInFile++;
                    fileAborted = malformedInFile >= MAX_MALFORMED_PER_FILE || !canContinue(it);
                }
            }
        }
    }

    private static ConverterDiagnostic malformed(Exception e, Path file) {
        return new ConverterDiagnostic(
                ConverterDiagnostic.MALFORMED_RECORD,
                null,
                "Could not decode a Trace Log record: " + e.getMessage(),
                file.toString());
    }

    private static boolean canContinue(MappingIterator<TraceRecord> it) {
        try {
            // Probe the iterator: a value-level bind error leaves it usable, a structurally
            // broken stream makes hasNext() itself throw.
            it.hasNext();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static List<Path> expandDirectories(List<Path> paths) throws IOException {
        List<Path> expanded = new ArrayList<>();
        for (Path path : paths) {
            if (Files.isDirectory(path)) {
                TreeSet<Path> discovered = new TreeSet<>();
                for (String glob : new String[] {"traces-*.log", "*.trace-log.log"}) {
                    try (DirectoryStream<Path> stream = Files.newDirectoryStream(path, glob)) {
                        stream.forEach(discovered::add);
                    }
                }
                expanded.addAll(discovered);
            } else {
                expanded.add(path);
            }
        }
        return expanded;
    }

    /** Assembles and exports spans from already-parsed records. */
    public ExportSummary exportRecords(List<TraceRecord> records) {
        return export(records, new ArrayList<>());
    }

    private ExportSummary export(List<TraceRecord> records, List<ConverterDiagnostic> diagnostics) {
        List<SpanData> spans = assembler.assemble(records, diagnostics);
        for (ConverterDiagnostic diagnostic : diagnostics) {
            LOG.warn("{}", diagnostic);
        }
        // Each OTLP exporter marshals a whole collection into one request, and receivers cap the
        // request size (4 MiB by default for gRPC), so the spans go out in bounded batches.
        int exported = 0;
        while (exported < spans.size()) {
            List<SpanData> batch =
                    spans.subList(exported, Math.min(exported + maxExportBatchSize, spans.size()));
            CompletableResultCode result = spanExporter.export(batch);
            result.join(BATCH_EXPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!result.isSuccess()) {
                throw new ExportFailedException(exported, spans.size());
            }
            exported += batch.size();
        }
        return new ExportSummary(records.size(), exported, diagnostics);
    }

    @Override
    public void close() {
        shutdown();
    }

    /** Flushes and shuts down the underlying OTLP exporter. */
    public void shutdown() {
        spanExporter.flush().join(10, TimeUnit.SECONDS);
        spanExporter.shutdown().join(10, TimeUnit.SECONDS);
    }

    /**
     * Thrown when an OTLP request fails or times out. Earlier batches have already been delivered;
     * re-running the export is safe because span and trace ids are deterministic.
     */
    public static final class ExportFailedException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private final int spansExported;
        private final int spansTotal;

        ExportFailedException(int spansExported, int spansTotal) {
            super(
                    "OTLP export did not complete successfully: exported "
                            + spansExported
                            + " of "
                            + spansTotal
                            + " spans before a batch failed.");
            this.spansExported = spansExported;
            this.spansTotal = spansTotal;
        }

        /** Spans delivered by the batches that completed before the failure. */
        public int getSpansExported() {
            return spansExported;
        }

        public int getSpansTotal() {
            return spansTotal;
        }
    }

    /** Counters and diagnostics describing one export invocation. */
    public static final class ExportSummary {
        private final int recordsRead;
        private final int spansExported;
        private final List<ConverterDiagnostic> diagnostics;

        ExportSummary(int recordsRead, int spansExported, List<ConverterDiagnostic> diagnostics) {
            this.recordsRead = recordsRead;
            this.spansExported = spansExported;
            this.diagnostics = Collections.unmodifiableList(new ArrayList<>(diagnostics));
        }

        public int getRecordsRead() {
            return recordsRead;
        }

        public int getSpansExported() {
            return spansExported;
        }

        /** Machine-readable diagnostics, per the {@code trace_tree.py} warning model. */
        public List<ConverterDiagnostic> getDiagnostics() {
            return diagnostics;
        }

        @Override
        public String toString() {
            return "read "
                    + recordsRead
                    + " records, exported "
                    + spansExported
                    + " spans, "
                    + diagnostics.size()
                    + " diagnostics";
        }
    }

    /**
     * Builder for {@link TraceLogOTelExporter}. Each setter checks its value against the
     * corresponding {@link TraceLogOTelExporterOptions} declaration; unset options use the declared
     * defaults.
     */
    public static final class Builder {
        private final Map<ConfigOption<?>, Object> values = new HashMap<>();
        private SpanExporter spanExporter;

        /**
         * OTLP endpoint, e.g. {@code http://localhost:4317} (grpc) or {@code
         * http://localhost:4318/v1/traces} (http/protobuf); see {@link
         * TraceLogOTelExporterOptions#ENDPOINT}.
         */
        public Builder setEndpoint(String endpoint) {
            return set(ENDPOINT, endpoint);
        }

        /** OTLP transport protocol: {@code grpc} (default) or {@code http/protobuf}. */
        public Builder setProtocol(String protocol) {
            return set(PROTOCOL, protocol);
        }

        /** Value of the {@code service.name} resource attribute; defaults to "flink-agents". */
        public Builder setServiceName(String serviceName) {
            return set(SERVICE_NAME, serviceName);
        }

        /** Maximum spans per OTLP request; defaults to 512. */
        public Builder setMaxExportBatchSize(int maxExportBatchSize) {
            return set(BATCH_SIZE, maxExportBatchSize);
        }

        /**
         * Whether to also report {@code businessKey} as {@code gen_ai.conversation.id}, for
         * pipelines keyed by conversation. Off by default; the key is always exported as {@code
         * flink_agents.business_key}.
         */
        public Builder setBusinessKeyAsConversationId(boolean businessKeyAsConversationId) {
            return set(BUSINESS_KEY_AS_CONVERSATION_ID, businessKeyAsConversationId);
        }

        /**
         * Overrides the underlying exporter, in which case the protocol and endpoint are not used;
         * intended for tests.
         */
        public Builder setSpanExporter(SpanExporter spanExporter) {
            this.spanExporter = spanExporter;
            return this;
        }

        <T> Builder set(ConfigOption<T> option, T value) {
            values.put(option, validate(option, value));
            return this;
        }

        <T> T get(ConfigOption<T> option) {
            return values.containsKey(option)
                    ? option.getType().cast(values.get(option))
                    : option.getDefaultValue();
        }

        public TraceLogOTelExporter build() {
            SpanExporter exporter = spanExporter;
            if (exporter == null) {
                exporter = createSpanExporter(get(PROTOCOL), get(ENDPOINT));
            }
            return new TraceLogOTelExporter(
                    new AgentTraceSpans(get(SERVICE_NAME), get(BUSINESS_KEY_AS_CONVERSATION_ID)),
                    exporter,
                    get(BATCH_SIZE));
        }
    }

    private static <T> T validate(ConfigOption<T> option, T value) {
        if (value == null) {
            if (option.getDefaultValue() != null) {
                throw new IllegalArgumentException(
                        option.getKey() + ": explicit null is not allowed");
            }
            return null;
        }
        if (value instanceof String && ((String) value).trim().isEmpty()) {
            throw new IllegalArgumentException(option.getKey() + ": expected a non-blank value");
        }
        try {
            return option.validate(value);
        } catch (IllegalArgumentException e) {
            String allowed =
                    option.getConstraint() instanceof AllowedValues
                            ? " " + ((AllowedValues<?>) option.getConstraint()).getValues()
                            : "";
            throw new IllegalArgumentException(
                    e.getMessage() + allowed + ", got '" + value + "'", e);
        }
    }

    /** Creates the OTLP exporter; an unset endpoint keeps the SDK default for the protocol. */
    static SpanExporter createSpanExporter(String protocol, String endpoint) {
        try {
            if (PROTOCOL_HTTP_PROTOBUF.equals(protocol)) {
                OtlpHttpSpanExporterBuilder builder = OtlpHttpSpanExporter.builder();
                if (endpoint != null) {
                    builder.setEndpoint(endpoint);
                }
                return builder.build();
            }
            OtlpGrpcSpanExporterBuilder builder = OtlpGrpcSpanExporter.builder();
            if (endpoint != null) {
                builder.setEndpoint(endpoint);
            }
            return builder.build();
        } catch (IllegalArgumentException e) {
            // The SDK rejects endpoints that are not http or https URLs.
            throw new IllegalArgumentException(ENDPOINT.getKey() + ": " + e.getMessage(), e);
        }
    }

    /**
     * Command-line entry point.
     *
     * <p>Usage: {@code TraceLogOTelExporter [--endpoint URL] [--protocol grpc|http/protobuf]
     * [--service-name NAME] [--batch-size N] [--business-key-as-conversation-id]
     * traceLogFileOrDir...}. Each flag is the key of a {@link TraceLogOTelExporterOptions}
     * declaration; a repeated flag's last value wins.
     */
    public static void main(String[] args) throws IOException {
        List<Path> files = new ArrayList<>();
        TraceLogOTelExporter exporter;
        try {
            exporter = parseArguments(args, files).build();
        } catch (IllegalArgumentException e) {
            exitWithUsage(e.getMessage());
            return;
        }
        try (exporter) {
            ExportSummary summary = exporter.exportFiles(files);
            System.out.println(summary);
            for (ConverterDiagnostic diagnostic : summary.getDiagnostics()) {
                System.err.println(diagnostic);
            }
        }
    }

    /**
     * Parses command-line arguments into a builder and the Trace Log paths to read.
     *
     * @throws IllegalArgumentException for an unknown flag, a missing or invalid flag value, or no
     *     paths
     */
    static Builder parseArguments(String[] args, List<Path> files) {
        Builder builder = builder();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                files.add(Path.of(arg));
                continue;
            }
            ConfigOption<?> option = CLI_OPTIONS.get(arg.substring(2));
            if (option == null) {
                throw new IllegalArgumentException("Unknown option " + arg + ".");
            }
            if (option == BUSINESS_KEY_AS_CONVERSATION_ID) {
                builder.set(BUSINESS_KEY_AS_CONVERSATION_ID, true);
                continue;
            }
            if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                throw new IllegalArgumentException("Missing value for " + arg + ".");
            }
            setFromText(builder, option, args[++i]);
        }
        if (files.isEmpty()) {
            throw new IllegalArgumentException("No Trace Log file or directory given.");
        }
        return builder;
    }

    private static <T> void setFromText(Builder builder, ConfigOption<T> option, String text) {
        Object value;
        try {
            value = ConfigurationValueConverter.convert(text, option.getType(), (raw, type) -> raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    option.getKey()
                            + ": expected "
                            + option.getType().getSimpleName()
                            + ", got '"
                            + text
                            + "'",
                    e);
        }
        builder.set(option, option.getType().cast(value));
    }

    private static void exitWithUsage(String problem) {
        System.err.println(problem);
        System.err.println(
                "Usage: TraceLogOTelExporter [--endpoint URL] [--protocol grpc|http/protobuf]"
                        + " [--service-name NAME] [--batch-size N]"
                        + " [--business-key-as-conversation-id] traceLogFileOrDir...");
        System.exit(2);
    }
}
