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

package org.apache.flink.agenticstreams.runtime.python.context;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.flink.agenticstreams.api.Event;
import org.apache.flink.agenticstreams.api.context.TimerMode;
import org.apache.flink.agenticstreams.api.trace.TraceRecord;
import org.apache.flink.agenticstreams.api.trace.TraceRecords;
import org.apache.flink.agenticstreams.plan.AgentPlan;
import org.apache.flink.agenticstreams.runtime.ResourceCache;
import org.apache.flink.agenticstreams.runtime.context.RunnerContextImpl;
import org.apache.flink.agenticstreams.runtime.metrics.FlinkAgentsMetricGroupImpl;
import org.apache.flink.agenticstreams.runtime.tracelog.ExecutionTime;
import org.apache.flink.api.common.typeutils.TypeSerializer;

import javax.annotation.concurrent.NotThreadSafe;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** A specialized {@link RunnerContext} that is specifically used when executing Python actions. */
@NotThreadSafe
public class PythonRunnerContextImpl extends RunnerContextImpl {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final TypeReference<LinkedHashMap<String, Object>> METADATA_TYPE =
            new TypeReference<>() {};

    /**
     * Reference to the Python awaitable object in the interpreter. This is set when a Python action
     * yields an awaitable and is used by PythonGeneratorActionTask to resume execution.
     */
    private String pythonAwaitableRef;

    public PythonRunnerContextImpl(
            FlinkAgentsMetricGroupImpl agentMetricGroup,
            Runnable mailboxThreadChecker,
            AgentPlan agentPlan,
            ResourceCache resourceCache,
            String jobIdentifier,
            TypeSerializer<Event> eventSerializer,
            boolean usesBatchStateBackend) {
        super(
                agentMetricGroup,
                mailboxThreadChecker,
                agentPlan,
                resourceCache,
                jobIdentifier,
                eventSerializer,
                usesBatchStateBackend);
    }

    /**
     * Sends an event from Python to Java.
     *
     * <p>All Python events are serialized as JSON. The event is deserialized into a Java {@link
     * Event} and dispatched normally.
     *
     * @param eventJson JSON string with at least a {@code "type"} field
     * @throws IOException if JSON parsing fails
     */
    public void sendEventJson(String eventJson) throws IOException {
        Event event = Event.fromJson(eventJson);
        sendEvent(event);
    }

    public void registerTimerJson(String timerId, long delayMillis, String eventJson, String mode)
            throws IOException {
        registerTimer(
                timerId,
                Duration.ofMillis(delayMillis),
                Event.fromJson(eventJson),
                TimerMode.valueOf(mode));
    }

    public void registerTimerAtJson(
            String timerId, long deadlineMillis, String eventJson, String mode) throws IOException {
        registerTimerAt(
                timerId,
                Instant.ofEpochMilli(deadlineMillis),
                Event.fromJson(eventJson),
                TimerMode.valueOf(mode));
    }

    public void registerEventTimeTimerJson(String timerId, long timestampMillis, String eventJson)
            throws IOException {
        registerEventTimeTimer(
                timerId, Instant.ofEpochMilli(timestampMillis), Event.fromJson(eventJson));
    }

    public void reportExecutionCreatedJson(
            String executionId, String entityType, String entityName, String entityMetadataJson)
            throws Exception {
        reportExecutionCreated(
                executionId, entityType, entityName, parseEntityMetadata(entityMetadataJson));
    }

    public void reportExecutionStartedJson(
            String executionId, String entityType, String entityName, String entityMetadataJson)
            throws Exception {
        reportExecutionStarted(
                executionId, entityType, entityName, parseEntityMetadata(entityMetadataJson));
    }

    public void reportExecutionStartedAtJson(
            String executionId,
            String entityType,
            String entityName,
            String entityMetadataJson,
            String timestamp)
            throws Exception {
        reportExecutionStartedAt(
                executionId,
                entityType,
                entityName,
                parseEntityMetadata(entityMetadataJson),
                timestamp);
    }

    public void reportExecutionSucceededJson(
            String executionId, String entityType, String entityName, String entityMetadataJson)
            throws Exception {
        reportExecutionSucceeded(
                executionId, entityType, entityName, parseEntityMetadata(entityMetadataJson));
    }

    public void reportExecutionSucceededAtJson(
            String executionId,
            String entityType,
            String entityName,
            String entityMetadataJson,
            String timestamp)
            throws Exception {
        reportExecutionSucceededAt(
                executionId,
                entityType,
                entityName,
                parseEntityMetadata(entityMetadataJson),
                timestamp);
    }

    public void reportExecutionFailedJson(
            String executionId,
            String entityType,
            String entityName,
            String entityMetadataJson,
            String errorType,
            String errorMessage,
            String problemCategory)
            throws Exception {
        reportChildExecution(
                executionId,
                entityType,
                entityName,
                parseEntityMetadata(entityMetadataJson),
                ExecutionTime.now(),
                TraceRecord.Statuses.FAILED,
                problemCategory,
                TraceRecords.errorAttributes(errorType, errorMessage));
    }

    public void reportExecutionFailedAtJson(
            String executionId,
            String entityType,
            String entityName,
            String entityMetadataJson,
            String errorType,
            String errorMessage,
            String problemCategory,
            String timestamp)
            throws Exception {
        reportChildExecution(
                executionId,
                entityType,
                entityName,
                parseEntityMetadata(entityMetadataJson),
                ExecutionTime.at(timestamp),
                TraceRecord.Statuses.FAILED,
                problemCategory,
                TraceRecords.errorAttributes(errorType, errorMessage));
    }

    /** Called by the Python resource cache before initializing a resource on a worker. */
    public boolean canInitializeResources() {
        return resourceCache.canInitializeResources();
    }

    public void checkMailboxThread() {
        // this method will be invoked by PythonActionExecutor's python interpreter.
        this.mailboxThreadChecker.run();
    }

    public String getPythonAwaitableRef() {
        return pythonAwaitableRef;
    }

    public void setPythonAwaitableRef(String pythonAwaitableRef) {
        this.pythonAwaitableRef = pythonAwaitableRef;
    }

    private static Map<String, Object> parseEntityMetadata(String entityMetadataJson)
            throws IOException {
        if (entityMetadataJson == null || entityMetadataJson.isEmpty()) {
            return Map.of();
        }
        return OBJECT_MAPPER.readValue(entityMetadataJson, METADATA_TYPE);
    }
}
