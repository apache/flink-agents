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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.common.InstrumentationScopeInfo;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import org.apache.flink.agenticstreams.api.trace.ExecutionReporter;
import org.apache.flink.agenticstreams.api.trace.LLMExecutionMetadataKeys;
import org.apache.flink.agenticstreams.api.trace.ModelRouterExecutionMetadataKeys;
import org.apache.flink.agenticstreams.api.trace.ToolExecutionMetadataKeys;
import org.apache.flink.agenticstreams.api.trace.TraceContext;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Assembles OpenTelemetry spans from Trace Log records, following the mapping agreed in the Agent
 * Trace design discussions:
 *
 * <ul>
 *   <li>one input run = one Trace, with one {@code invoke_agent} root per observed attempt. A run
 *       without root records gets a single synthetic root spanning its observed executions;
 *   <li>each execution ({@code action} / {@code llm} / {@code model_router} / {@code parser} /
 *       {@code tool}) = one span, parented via {@code parentExecutionId}, or the run root when
 *       there is none or the parent has no records;
 *   <li>Event records are not spans; they are skipped;
 *   <li>span and trace ids are derived deterministically from the framework ids, so re-exports are
 *       idempotent (see {@link OTelIds}).
 * </ul>
 *
 * <p>Attributes follow the OpenTelemetry GenAI semantic conventions (development stability; the
 * targeted convention set is documented per attribute below). The framework-native ids are always
 * attached under {@code flink_agents.*} so backends can correlate spans with the raw Trace Log
 * regardless of semantic-convention evolution.
 */
public final class AgentTraceSpans {

    // OpenTelemetry GenAI semantic convention attributes (development stability). Keys are pinned
    // as literals on purpose: the gen_ai conventions are still evolving, and pinning makes the
    // exported schema explicit and stable per flink-agents release.
    static final AttributeKey<String> GEN_AI_OPERATION_NAME =
            AttributeKey.stringKey("gen_ai.operation.name");
    static final AttributeKey<String> GEN_AI_AGENT_NAME =
            AttributeKey.stringKey("gen_ai.agent.name");
    static final AttributeKey<String> GEN_AI_TOOL_NAME = AttributeKey.stringKey("gen_ai.tool.name");
    static final AttributeKey<String> GEN_AI_TOOL_CALL_ID =
            AttributeKey.stringKey("gen_ai.tool.call.id");
    static final AttributeKey<String> GEN_AI_TOOL_TYPE = AttributeKey.stringKey("gen_ai.tool.type");
    static final AttributeKey<String> GEN_AI_REQUEST_MODEL =
            AttributeKey.stringKey("gen_ai.request.model");
    static final AttributeKey<String> GEN_AI_CONVERSATION_ID =
            AttributeKey.stringKey("gen_ai.conversation.id");
    static final AttributeKey<Long> GEN_AI_USAGE_INPUT_TOKENS =
            AttributeKey.longKey("gen_ai.usage.input_tokens");
    static final AttributeKey<Long> GEN_AI_USAGE_OUTPUT_TOKENS =
            AttributeKey.longKey("gen_ai.usage.output_tokens");
    static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");

    // Framework-native correlation attributes.
    static final AttributeKey<String> FA_INPUT_RUN_ID =
            AttributeKey.stringKey("flink_agents.input_run_id");
    static final AttributeKey<String> FA_EXECUTION_ID =
            AttributeKey.stringKey("flink_agents.execution_id");
    static final AttributeKey<String> FA_PARENT_EXECUTION_ID =
            AttributeKey.stringKey("flink_agents.parent_execution_id");
    static final AttributeKey<String> FA_ENTITY_TYPE =
            AttributeKey.stringKey("flink_agents.entity_type");
    static final AttributeKey<String> FA_ENTITY_NAME =
            AttributeKey.stringKey("flink_agents.entity_name");
    static final AttributeKey<String> FA_EXECUTION_STATUS =
            AttributeKey.stringKey("flink_agents.execution.status");
    static final AttributeKey<Boolean> FA_EXECUTION_INCOMPLETE =
            AttributeKey.booleanKey("flink_agents.execution.incomplete");
    static final AttributeKey<String> FA_TOOL_TYPE =
            AttributeKey.stringKey("flink_agents.tool.type");
    static final AttributeKey<String> FA_MODEL_ROUTER_DECISION_SOURCE =
            AttributeKey.stringKey("flink_agents.model_router.decision_source");
    static final AttributeKey<String> FA_MODEL_ROUTER_SELECTED_MODEL =
            AttributeKey.stringKey("flink_agents.model_router.selected_model");
    static final AttributeKey<String> FA_BUSINESS_KEY =
            AttributeKey.stringKey("flink_agents.business_key");

    static final String INSTRUMENTATION_SCOPE_NAME = "org.apache.flink.agents.otel";

    private final Resource resource;
    private final InstrumentationScopeInfo scope;
    private final boolean businessKeyAsConversationId;

    public AgentTraceSpans(String serviceName) {
        this(serviceName, false);
    }

    /**
     * Creates an assembler.
     *
     * @param serviceName the {@code service.name} resource attribute
     * @param businessKeyAsConversationId whether to also report {@code businessKey} as {@code
     *     gen_ai.conversation.id}. The business key is the keyed-stream key, which is a
     *     conversation only in chat-style pipelines, so this is off by default; the key is always
     *     attached as {@code flink_agents.business_key}.
     */
    public AgentTraceSpans(String serviceName, boolean businessKeyAsConversationId) {
        this.businessKeyAsConversationId = businessKeyAsConversationId;
        this.resource =
                Resource.getDefault().toBuilder()
                        .put(AttributeKey.stringKey("service.name"), serviceName)
                        .build();
        this.scope = InstrumentationScopeInfo.create(INSTRUMENTATION_SCOPE_NAME);
    }

    /** Assembles spans from Trace Log records; ordering of the input records does not matter. */
    public List<SpanData> assemble(List<TraceRecord> records) {
        return assemble(records, new ArrayList<>());
    }

    /**
     * Assembles spans and appends machine-readable {@link ConverterDiagnostic}s (incomplete
     * executions, terminal records without a start, parents without records, records with an
     * unparseable timestamp) to the given collector.
     */
    public List<SpanData> assemble(
            List<TraceRecord> records, List<ConverterDiagnostic> diagnostics) {
        Map<String, RunAccumulator> runs = new LinkedHashMap<>();

        for (TraceRecord record : records) {
            TraceContext context = record.getContext();
            // Event records and execution records without a run or a status are not spans.
            if (TraceContext.EVENT_ENTITY_TYPE.equals(context.getEntityType())
                    || context.getExecutionId() == null
                    || context.getInputRunId() == null
                    || !isKnownStatus(record.getStatus())) {
                continue;
            }
            if (!isValidTimestamp(record.getTimestamp())) {
                // Skip just this record, as for an undecodable one, rather than failing the run.
                diagnostics.add(
                        new ConverterDiagnostic(
                                ConverterDiagnostic.MALFORMED_RECORD,
                                context.getExecutionId(),
                                "Invalid timestamp '"
                                        + record.getTimestamp()
                                        + "'; the record was skipped.",
                                null));
                continue;
            }
            runs.computeIfAbsent(context.getInputRunId(), id -> new RunAccumulator())
                    .accept(record);
        }

        List<SpanData> spans = new ArrayList<>();
        for (Map.Entry<String, RunAccumulator> entry : runs.entrySet()) {
            RunAccumulator run = entry.getValue();
            List<SpanData> runSpans = new ArrayList<>(run.executions.size());
            for (ExecutionSpanBuilder execution : run.executions.values()) {
                runSpans.add(buildExecutionSpan(execution, run, diagnostics));
            }
            if (run.attemptCount == 0 || run.needsSyntheticRoot) {
                spans.add(buildRunRootSpan(entry.getKey(), run));
            }
            spans.addAll(runSpans);
        }
        return spans;
    }

    private SpanData buildRunRootSpan(String inputRunId, RunAccumulator run) {
        AttributesBuilder attributes = Attributes.builder();
        attributes.put(GEN_AI_OPERATION_NAME, "invoke_agent");
        attributes.put(FA_INPUT_RUN_ID, inputRunId);
        if (run.agentName != null) {
            attributes.put(GEN_AI_AGENT_NAME, run.agentName);
        }
        putBusinessKey(attributes, run.businessKey);
        String name = run.agentName != null ? "invoke_agent " + run.agentName : "invoke_agent";
        return new AgentTraceSpanData(
                name,
                SpanKind.INTERNAL,
                spanContext(inputRunId, OTelIds.runRootSpanId(inputRunId)),
                SpanContext.getInvalid(),
                StatusData.unset(),
                run.minEpochNanos,
                run.maxEpochNanos,
                attributes.build(),
                resource,
                scope);
    }

    private SpanData buildExecutionSpan(
            ExecutionSpanBuilder execution,
            RunAccumulator run,
            List<ConverterDiagnostic> diagnostics) {
        TraceContext any = execution.anyRecord().getContext();
        String inputRunId = any.getInputRunId();
        String entityType = any.getEntityType();
        String entityName = any.getEntityName();

        AttributesBuilder attributes = Attributes.builder();
        attributes.put(FA_INPUT_RUN_ID, inputRunId);
        attributes.put(FA_EXECUTION_ID, any.getExecutionId());
        attributes.put(FA_ENTITY_TYPE, entityType);
        attributes.put(FA_ENTITY_NAME, entityName);
        putBusinessKey(attributes, any.getBusinessKey());

        String name;
        SpanKind kind;
        Map<String, Object> metadata = any.getEntityMetadata();
        boolean root = ExecutionReporter.EntityTypes.AGENT_RUN.equals(entityType);
        if (root) {
            String agentName = execution.agentName();
            name = "invoke_agent";
            kind = SpanKind.INTERNAL;
            attributes.put(GEN_AI_OPERATION_NAME, "invoke_agent");
            if (agentName != null && !agentName.isEmpty()) {
                attributes.put(GEN_AI_AGENT_NAME, agentName);
                name += " " + agentName;
            }
        } else if (ExecutionReporter.EntityTypes.LLM.equals(entityType)) {
            // The entity name is the chat model resource; the requested model id travels in
            // entityMetadata. gen_ai.provider.name stays unset: the record does not carry it.
            String model = stringValue(metadata, LLMExecutionMetadataKeys.MODEL);
            name = model != null ? "chat " + model : "chat";
            kind = SpanKind.CLIENT;
            attributes.put(GEN_AI_OPERATION_NAME, "chat");
            if (model != null) {
                attributes.put(GEN_AI_REQUEST_MODEL, model);
            }
        } else if (ExecutionReporter.EntityTypes.TOOL.equals(entityType)) {
            name = "execute_tool " + entityName;
            // INTERNAL, as the GenAI conventions specify for execute_tool: the span measures
            // the framework running the tool, whatever transport the tool itself uses.
            kind = SpanKind.INTERNAL;
            attributes.put(GEN_AI_OPERATION_NAME, "execute_tool");
            attributes.put(GEN_AI_TOOL_NAME, entityName);
            String agentName = execution.agentName();
            if (agentName != null) {
                attributes.put(GEN_AI_AGENT_NAME, agentName);
            }
            // The call id the model's tool-call request carries.
            String callId = stringValue(metadata, ToolExecutionMetadataKeys.TOOL_CALL_ID);
            if (callId != null) {
                attributes.put(GEN_AI_TOOL_CALL_ID, callId);
            }
            String toolType = stringValue(metadata, ToolExecutionMetadataKeys.TOOL_TYPE);
            if (toolType != null) {
                attributes.put(FA_TOOL_TYPE, toolType);
                String conventionType = conventionToolType(toolType);
                if (conventionType != null) {
                    attributes.put(GEN_AI_TOOL_TYPE, conventionType);
                }
            }
        } else if (ExecutionReporter.EntityTypes.SUBAGENT.equals(entityType)) {
            // A sub-agent delegation the model requested as a tool call. Records don't
            // distinguish in-process agents from remote async jobs, so this keeps the
            // fallback's INTERNAL kind until they carry locality.
            name = "invoke_agent " + entityName;
            kind = SpanKind.INTERNAL;
            attributes.put(GEN_AI_OPERATION_NAME, "invoke_agent");
            attributes.put(GEN_AI_AGENT_NAME, entityName);
            String callId = stringValue(metadata, ToolExecutionMetadataKeys.TOOL_CALL_ID);
            if (callId != null) {
                attributes.put(GEN_AI_TOOL_CALL_ID, callId);
            }
        } else if (ExecutionReporter.EntityTypes.MODEL_ROUTER.equals(entityType)) {
            name = "route " + entityName;
            kind = SpanKind.INTERNAL;
            attributes.put(GEN_AI_OPERATION_NAME, "route");
            Map<String, Object> terminalMetadata =
                    execution.terminal != null
                            ? execution.terminal.getContext().getEntityMetadata()
                            : Collections.emptyMap();
            String decisionSource =
                    stringValue(terminalMetadata, ModelRouterExecutionMetadataKeys.DECISION_SOURCE);
            if (decisionSource == null) {
                decisionSource =
                        stringValue(metadata, ModelRouterExecutionMetadataKeys.DECISION_SOURCE);
            }
            if (decisionSource != null) {
                attributes.put(FA_MODEL_ROUTER_DECISION_SOURCE, decisionSource);
            }
            String selectedModel =
                    stringValue(terminalMetadata, ModelRouterExecutionMetadataKeys.SELECTED_MODEL);
            if (selectedModel == null) {
                selectedModel =
                        stringValue(metadata, ModelRouterExecutionMetadataKeys.SELECTED_MODEL);
            }
            if (selectedModel != null) {
                attributes.put(FA_MODEL_ROUTER_SELECTED_MODEL, selectedModel);
            }
        } else if (ExecutionReporter.EntityTypes.ACTION.equals(entityType)) {
            name = "action " + entityName;
            kind = SpanKind.INTERNAL;
        } else if (ExecutionReporter.EntityTypes.PARSER.equals(entityType)) {
            name = "parse " + entityName;
            kind = SpanKind.INTERNAL;
            // A low-cardinality custom value: the GenAI conventions permit custom operation
            // names when no well-known value applies (parser has none).
            attributes.put(GEN_AI_OPERATION_NAME, "parse");
        } else {
            name = entityType + " " + entityName;
            kind = SpanKind.INTERNAL;
        }

        StatusData status = StatusData.unset();
        TraceRecord terminal = execution.terminal;
        if (terminal != null) {
            if (TraceRecord.Statuses.FAILED.equals(terminal.getStatus())) {
                String errorMessage = attributeString(terminal, "errorMessage");
                status =
                        StatusData.create(
                                StatusCode.ERROR, errorMessage != null ? errorMessage : "");
                String errorType = attributeString(terminal, "errorType");
                if (errorType == null) {
                    errorType = terminal.getProblemCategory();
                }
                if (errorType != null) {
                    attributes.put(ERROR_TYPE, errorType);
                }
            } else if (root && TraceRecord.Statuses.SUCCESS.equals(terminal.getStatus())) {
                status = StatusData.ok();
            }
            attributes.put(FA_EXECUTION_STATUS, terminal.getStatus());
            // Usage travels on the success record's metadata, which can differ from the start
            // record's metadata for the same execution.
            putUsageIfPresent(
                    attributes,
                    terminal.getContext().getEntityMetadata().get(LLMExecutionMetadataKeys.USAGE));
        }
        long startNanos;
        long endNanos;
        if (terminal == null) {
            // A start with no terminal: crash, a best-effort write that dropped the terminal
            // record, or recovery discarding the transient pairing — indistinguishable here, so
            // the span keeps status UNSET and carries an explicit marker instead of ERROR.
            startNanos = epochNanos(execution.start().getTimestamp());
            endNanos = startNanos;
            markIncomplete(
                    attributes,
                    diagnostics,
                    any.getExecutionId(),
                    ConverterDiagnostic.INCOMPLETE_EXECUTION,
                    "Execution has a start record but no terminal record; exported as a"
                            + " zero-duration span with status UNSET.");
        } else {
            endNanos = epochNanos(terminal.getTimestamp());
            startNanos = resolveStartNanos(execution, endNanos, attributes, diagnostics);
            run.minEpochNanos = Math.min(run.minEpochNanos, startNanos);
        }

        String parentId = any.getParentExecutionId();
        SpanContext parent;
        if (root) {
            parent = SpanContext.getInvalid();
        } else if (parentId != null && run.executions.containsKey(parentId)) {
            parent = spanContext(inputRunId, OTelIds.spanId(parentId));
        } else {
            parent =
                    spanContext(
                            inputRunId, run.fallbackRootSpanId(inputRunId, entityType, parentId));
            if (parentId != null) {
                // The parent has no records, e.g. Trace Log targets that keep tool calls but not
                // Actions; attach to the run root rather than to a span that never arrives.
                attributes.put(FA_PARENT_EXECUTION_ID, parentId);
                diagnostics.add(
                        new ConverterDiagnostic(
                                ConverterDiagnostic.MISSING_PARENT,
                                any.getExecutionId(),
                                "Parent execution "
                                        + parentId
                                        + " has no records; the span was attached to the run"
                                        + " root.",
                                null));
            }
        }

        return new AgentTraceSpanData(
                name,
                kind,
                spanContext(inputRunId, OTelIds.spanId(any.getExecutionId())),
                parent,
                status,
                startNanos,
                Math.max(endNanos, startNanos),
                attributes.build(),
                resource,
                scope);
    }

    /**
     * Maps the framework tool type onto the GenAI well-known {@code gen_ai.tool.type} values: a
     * function the agent runs itself is {@code function}; remote functions and MCP tools call out
     * to external systems, which is {@code extension}. Model built-in tools have no well-known
     * counterpart and keep only the raw {@code flink_agents.tool.type}.
     */
    private static String conventionToolType(String toolType) {
        switch (toolType) {
            case "function":
                return "function";
            case "remote_function":
            case "mcp":
                return "extension";
            default:
                return null;
        }
    }

    private void putBusinessKey(AttributesBuilder attributes, String businessKey) {
        if (businessKey == null) {
            return;
        }
        attributes.put(FA_BUSINESS_KEY, businessKey);
        if (businessKeyAsConversationId) {
            attributes.put(GEN_AI_CONVERSATION_ID, businessKey);
        }
    }

    private static String stringValue(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null ? null : String.valueOf(value);
    }

    /**
     * A string attribute of the record. At {@code STANDARD} level the Trace Log replaces a long
     * string with {@code {"truncatedString": "<prefix>...", "omittedChars": N}}; the prefix is
     * kept.
     */
    private static String attributeString(TraceRecord record, String name) {
        Object value = record.getAttributes().get(name);
        if (value instanceof Map) {
            value = ((Map<?, ?>) value).get("truncatedString");
        }
        return value instanceof String ? (String) value : null;
    }

    private static void putUsageIfPresent(AttributesBuilder attributes, Object usage) {
        Map<?, ?> tokens = usage instanceof Map ? (Map<?, ?>) usage : Collections.emptyMap();
        Object prompt = tokens.get("promptTokens");
        if (prompt instanceof Number) {
            attributes.put(GEN_AI_USAGE_INPUT_TOKENS, ((Number) prompt).longValue());
        }
        Object completion = tokens.get("completionTokens");
        if (completion instanceof Number) {
            attributes.put(GEN_AI_USAGE_OUTPUT_TOKENS, ((Number) completion).longValue());
        }
    }

    private static boolean isKnownStatus(String status) {
        return TraceRecord.Statuses.CREATED.equals(status)
                || TraceRecord.Statuses.STARTED.equals(status)
                || TraceRecord.Statuses.SUCCESS.equals(status)
                || TraceRecord.Statuses.FAILED.equals(status)
                || TraceRecord.Statuses.REUSED.equals(status);
    }

    private static SpanContext spanContext(String inputRunId, String spanIdHex) {
        return SpanContext.create(
                OTelIds.traceId(inputRunId),
                spanIdHex,
                TraceFlags.getSampled(),
                TraceState.getDefault());
    }

    private static boolean isValidTimestamp(String isoTimestamp) {
        try {
            Instant.parse(isoTimestamp);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /**
     * Resolves the start timestamp of a terminated execution, recording {@code MISSING_START} when
     * the {@code started} record is absent (except for {@code reused} and {@code created -> failed}
     * preparation failures without {@code durationMs}).
     */
    private static long resolveStartNanos(
            ExecutionSpanBuilder execution,
            long endNanos,
            AttributesBuilder attributes,
            List<ConverterDiagnostic> diagnostics) {
        if (execution.started != null) {
            return epochNanos(execution.started.getTimestamp());
        }
        TraceRecord terminal = execution.terminal;
        if (TraceRecord.Statuses.REUSED.equals(terminal.getStatus())) {
            return endNanos;
        }
        if (execution.created != null
                && TraceRecord.Statuses.FAILED.equals(terminal.getStatus())
                && terminal.getDurationMs() == null) {
            // Preparation failed before starting (created -> failed with no durationMs).
            return epochNanos(execution.created.getTimestamp());
        }

        Long estimated = estimatedStartNanos(endNanos, terminal.getDurationMs(), execution.created);
        markIncomplete(
                attributes,
                diagnostics,
                terminal.getContext().getExecutionId(),
                ConverterDiagnostic.MISSING_START,
                estimated != null
                        ? "Execution has a terminal record but no started record; start timestamp"
                                + " estimated from durationMs."
                        : "Execution has a terminal record but no started record; exported as a"
                                + " zero-duration span at the terminal timestamp.");
        return estimated != null ? estimated : endNanos;
    }

    private static Long estimatedStartNanos(long endNanos, Double durationMs, TraceRecord created) {
        if (durationMs == null) {
            return null;
        }
        long durationNanos = Math.round(durationMs * 1_000_000.0d);
        if (durationNanos > endNanos) {
            return null;
        }
        long estimated = endNanos - durationNanos;
        if (created == null) {
            return estimated;
        }
        long createdNanos = epochNanos(created.getTimestamp());
        return createdNanos <= endNanos ? Math.max(createdNanos, estimated) : estimated;
    }

    private static void markIncomplete(
            AttributesBuilder attributes,
            List<ConverterDiagnostic> diagnostics,
            String executionId,
            String code,
            String message) {
        attributes.put(FA_EXECUTION_INCOMPLETE, true);
        diagnostics.add(new ConverterDiagnostic(code, executionId, message, null));
    }

    private static long epochNanos(String isoTimestamp) {
        Instant instant = Instant.parse(isoTimestamp);
        return TimeUnit.SECONDS.toNanos(instant.getEpochSecond()) + instant.getNano();
    }

    /**
     * Created/started/terminal records for one execution id. When the Trace Log repeats a record
     * (outputs are best-effort and may duplicate), the earliest one of each kind is kept, so the
     * result does not depend on record order.
     */
    private static final class ExecutionSpanBuilder {
        private TraceRecord created;
        private TraceRecord started;
        private TraceRecord terminal;

        void accept(TraceRecord record) {
            String status = record.getStatus();
            if (TraceRecord.Statuses.CREATED.equals(status)) {
                created = earlier(created, record);
            } else if (TraceRecord.Statuses.STARTED.equals(status)) {
                started = earlier(started, record);
            } else {
                // success / failed / reused all terminate the execution. A reused execution has
                // no started record: it becomes a point-in-time span with status "reused".
                terminal = earlier(terminal, record);
            }
        }

        private static TraceRecord earlier(TraceRecord current, TraceRecord candidate) {
            return current == null
                            || epochNanos(candidate.getTimestamp())
                                    < epochNanos(current.getTimestamp())
                    ? candidate
                    : current;
        }

        /**
         * The non-terminal start boundary record: {@code started} when present, else {@code
         * created}. A created record without a started one is a Tool that was queued but never
         * reported starting, including one whose preparation failed; the created record is never a
         * terminal.
         */
        TraceRecord start() {
            return started != null ? started : created;
        }

        TraceRecord anyRecord() {
            TraceRecord start = start();
            return start != null ? start : terminal;
        }

        /** The agent name from whichever of this execution's records carries one. */
        String agentName() {
            for (TraceRecord record : new TraceRecord[] {started, created, terminal}) {
                if (record != null && record.getContext().getAgentName() != null) {
                    return record.getContext().getAgentName();
                }
            }
            return null;
        }
    }

    /** Attempts and children share a trace and link directly via {@code parentExecutionId}. */
    private static final class RunAccumulator {
        private final Map<String, ExecutionSpanBuilder> executions = new LinkedHashMap<>();
        private int attemptCount;
        private String soleAttemptId;
        private boolean needsSyntheticRoot;
        private long minEpochNanos = Long.MAX_VALUE;
        private long maxEpochNanos = Long.MIN_VALUE;
        private String agentName;
        private String businessKey;

        void accept(TraceRecord record) {
            TraceContext context = record.getContext();
            String executionId = context.getExecutionId();
            boolean isNew = !executions.containsKey(executionId);
            executions
                    .computeIfAbsent(executionId, id -> new ExecutionSpanBuilder())
                    .accept(record);
            if (isNew && ExecutionReporter.EntityTypes.AGENT_RUN.equals(context.getEntityType())) {
                attemptCount++;
                soleAttemptId = attemptCount == 1 ? executionId : null;
            }
            long nanos = epochNanos(record.getTimestamp());
            minEpochNanos = Math.min(minEpochNanos, nanos);
            maxEpochNanos = Math.max(maxEpochNanos, nanos);
            if (agentName == null && context.getAgentName() != null) {
                agentName = context.getAgentName();
            }
            if (businessKey == null && context.getBusinessKey() != null) {
                businessKey = context.getBusinessKey();
            }
        }

        String fallbackRootSpanId(String inputRunId, String entityType, String parentId) {
            if ((!ExecutionReporter.EntityTypes.ACTION.equals(entityType) || parentId == null)
                    && soleAttemptId != null) {
                return OTelIds.spanId(soleAttemptId);
            }
            needsSyntheticRoot = true;
            return OTelIds.runRootSpanId(inputRunId);
        }
    }
}
